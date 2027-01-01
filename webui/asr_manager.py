"""Background manager for GPU lyric timing generation.

The HTTP server process (``webui/.venv``) does not have torch/transformers/
audio-separator installed.  This manager owns a persistent worker subprocess
launched with the user's global Python (``~/global/bin/python``, override with
``GHOSTIFY_ASR_PYTHON``) running ``webui/asr_pipeline.py --worker``.

Tasks are persisted in the SQLite ``asr_tasks`` table so a batch survives UI
reloads and server restarts.  Results are stored as JSON under
``<data_dir>/asr/results/<song_id>.json``.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

from asr_pipeline import SUPPORTED_LANGUAGES

WEBUI_DIR = Path(__file__).resolve().parent


class AsrError(Exception):
    def __init__(self, status: int, message: str, code: str = "ASR_ERROR") -> None:
        super().__init__(message)
        self.status = status
        self.message = message
        self.code = code


def _now_ms() -> int:
    return int(time.time() * 1000)


def _decode_params(raw: Any) -> Dict[str, Any]:
    if not raw:
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except Exception:  # noqa: BLE001
        return {}


def _normalize_language(value: Any) -> str:
    lang = str(value or "auto").strip().lower()
    if lang not in SUPPORTED_LANGUAGES:
        return "auto"
    return lang


def _normalize_models(value: Any) -> Optional[List[str]]:
    if value is None:
        return None
    raw = value if isinstance(value, (list, tuple)) else str(value).split(",")
    models: List[str] = []
    for item in raw:
        key = str(item or "").strip().lower()
        if key in ("nano", "full") and key not in models:
            models.append(key)
    return models or None


DEFAULT_IDLE_TIMEOUT_S = 60.0


def _idle_timeout_from_env() -> Optional[float]:
    """Seconds of inactivity before the GPU worker is unloaded/stopped.

    ``GHOSTIFY_ASR_IDLE_TIMEOUT`` overrides the default (60s).  A negative
    value disables automatic unloading (useful only for debugging; models
    would otherwise stay resident and hold VRAM/RAM forever).
    """
    raw = os.environ.get("GHOSTIFY_ASR_IDLE_TIMEOUT")
    if raw is None or not str(raw).strip():
        return DEFAULT_IDLE_TIMEOUT_S
    try:
        value = float(raw)
    except (TypeError, ValueError):
        return DEFAULT_IDLE_TIMEOUT_S
    if value < 0:
        return None
    return value


class AsrManager:
    def __init__(self, app: Any) -> None:
        self.app = app
        self.data_dir = Path(app.data_dir)
        self.root = self.data_dir / "asr"
        self.results_dir = self.root / "results"
        self.tmp_dir = self.root / "tmp"
        self.results_dir.mkdir(parents=True, exist_ok=True)
        self.tmp_dir.mkdir(parents=True, exist_ok=True)
        self.log_path = self.root / "worker.log"

        self._stop = threading.Event()
        self._paused = False
        self._proc: Optional[subprocess.Popen] = None
        self._log_handle = None
        self._state_lock = threading.RLock()
        self._idle_timeout_s = _idle_timeout_from_env()
        self._last_activity = time.monotonic()
        self._worker_loaded = False
        self._unload_requested = False
        self._last_unloaded_at: Optional[int] = None
        self._last_unload_reason: Optional[str] = None
        self._reset_event = threading.Event()
        self._busy = False
        self._busy_cond = threading.Condition()

        # Clean stale temp stems from a previous crashed run and resume any task
        # that was running when the server stopped.
        try:
            for child in self.tmp_dir.iterdir():
                if child.is_dir():
                    shutil.rmtree(child, ignore_errors=True)
                else:
                    child.unlink(missing_ok=True)
        except OSError:
            pass
        self.app.db.execute(
            "UPDATE asr_tasks SET status = 'pending', stage = '', progress = 0, "
            "message = NULL, started_at = NULL, updated_at = ? WHERE status = 'running'",
            (_now_ms(),),
        )

        self._thread = threading.Thread(
            target=self._loop,
            name="ghostify-asr-manager",
            daemon=True,
        )
        self._thread.start()

    # -- worker process ---------------------------------------------------

    def _resolve_python(self) -> str:
        env_python = os.environ.get("GHOSTIFY_ASR_PYTHON")
        if env_python:
            return env_python
        global_python = Path.home() / "global" / "bin" / "python"
        if global_python.is_file():
            return str(global_python)
        return sys.executable

    def _open_log(self):
        try:
            if self.log_path.exists() and self.log_path.stat().st_size > 8 * 1024 * 1024:
                backup = self.log_path.with_suffix(".log.1")
                try:
                    if backup.exists():
                        backup.unlink()
                    self.log_path.rename(backup)
                except OSError:
                    pass
        except OSError:
            pass
        return open(self.log_path, "ab", buffering=0)

    def _ensure_worker(self) -> subprocess.Popen:
        with self._state_lock:
            if self._proc is not None and self._proc.poll() is None:
                return self._proc
            self._close_worker_handles()
            self._log_handle = self._open_log()
            python = self._resolve_python()
            script = WEBUI_DIR / "asr_pipeline.py"
            cmd = [
                python,
                str(script),
                "--worker",
                "--tmp-dir",
                str(self.tmp_dir),
            ]
            env = os.environ.copy()
            env["PYTHONUNBUFFERED"] = "1"
            local_bin = Path.home() / ".local" / "bin"
            if local_bin.is_dir():
                env["PATH"] = str(local_bin) + os.pathsep + env.get("PATH", "")
            self._proc = subprocess.Popen(
                cmd,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=self._log_handle,
                text=True,
                bufsize=1,
                cwd=str(WEBUI_DIR.parent),
                env=env,
            )
            return self._proc

    def _close_worker_handles(self) -> None:
        proc = self._proc
        self._proc = None
        self._worker_loaded = False
        if proc is not None:
            for stream in (proc.stdin, proc.stdout):
                try:
                    if stream is not None:
                        stream.close()
                except Exception:  # noqa: BLE001
                    pass
            try:
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.wait(timeout=4)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=2)
            except Exception:  # noqa: BLE001
                pass
        handle = self._log_handle
        self._log_handle = None
        if handle is not None:
            try:
                handle.close()
            except Exception:  # noqa: BLE001
                pass

    def _restart_worker(self) -> None:
        with self._state_lock:
            old = self._proc
            self._proc = None
            self._worker_loaded = False
            if old is not None:
                for stream in (old.stdin, old.stdout):
                    try:
                        if stream is not None:
                            stream.close()
                    except Exception:  # noqa: BLE001
                        pass
                try:
                    if old.poll() is None:
                        old.kill()
                        old.wait(timeout=2)
                except Exception:  # noqa: BLE001
                    pass
            # Keep/reuse the log handle, just spawn a new process next time.
            self._log_handle = self._log_handle or self._open_log()

    def _shutdown_idle_worker(self, reason: str) -> bool:
        """Gracefully stop the worker so models + CUDA context + RAM are freed.

        The worker receives a ``shutdown`` control message, runs
        ``GpuPipeline.unload()`` (releasing models, clearing CUDA cache and
        collecting garbage), then exits.  Process exit additionally returns
        all library/thread memory and the GPU context to the OS.
        """
        with self._state_lock:
            proc = self._proc
            self._proc = None
            self._worker_loaded = False
        if proc is None:
            return False
        was_alive = proc.poll() is None
        if was_alive:
            try:
                if proc.stdin is not None:
                    proc.stdin.write(json.dumps({"type": "shutdown"}) + "\n")
                    proc.stdin.flush()
                    proc.stdin.close()
            except Exception:  # noqa: BLE001
                pass
            try:
                proc.wait(timeout=12)
            except subprocess.TimeoutExpired:
                try:
                    proc.terminate()
                    proc.wait(timeout=4)
                except Exception:  # noqa: BLE001
                    try:
                        proc.kill()
                        proc.wait(timeout=2)
                    except Exception:  # noqa: BLE001
                        pass
        for stream in (proc.stdin, proc.stdout):
            try:
                if stream is not None and not stream.closed:
                    stream.close()
            except Exception:  # noqa: BLE001
                pass
        with self._state_lock:
            handle = self._log_handle
            self._log_handle = None
        if handle is not None:
            try:
                handle.close()
            except Exception:  # noqa: BLE001
                pass
        self._last_unloaded_at = _now_ms()
        self._last_unload_reason = reason
        self._last_activity = time.monotonic()
        try:
            with open(self.log_path, "a", encoding="utf-8") as log:
                log.write(
                    f"[ghostify-asr] worker stopped ({reason}); GPU models unloaded\n"
                )
        except OSError:
            pass
        return was_alive

    def _maybe_unload_idle_worker(self) -> None:
        timeout = self._idle_timeout_s
        if timeout is None:
            return
        with self._state_lock:
            proc = self._proc
            alive = bool(proc is not None and proc.poll() is None)
        if not alive:
            return
        if not self._paused:
            # Between tasks of an active batch the worker is not idle; keep
            # models warm for the next queued song and avoid reload churn.
            try:
                pending = self.app.db.fetchone(
                    "SELECT 1 AS x FROM asr_tasks WHERE status = 'pending' LIMIT 1"
                )
            except Exception:  # noqa: BLE001
                pending = None
            if pending:
                return
        idle_for = time.monotonic() - self._last_activity
        if idle_for >= max(0.0, float(timeout)):
            self._shutdown_idle_worker("idle_timeout")

    def request_worker_unload(self) -> Dict[str, Any]:
        """Ask the worker to unload models; stops it now if idle, else after task."""
        with self._state_lock:
            proc = self._proc
            alive = bool(proc is not None and proc.poll() is None)
            if alive:
                self._unload_requested = True
        return self.status()

    # -- queue ------------------------------------------------------------

    def _song_file(self, song: Dict[str, Any]) -> Optional[Path]:
        raw = str(song.get("file_path") or "").strip()
        if not raw:
            return None
        path = Path(raw)
        return path if path.is_file() else None

    def _update_row(self, song_id: str, **fields: Any) -> None:
        if not fields:
            return
        fields["updated_at"] = _now_ms()
        cols = ", ".join(f"{key} = ?" for key in fields)
        params = list(fields.values()) + [song_id]
        self.app.db.execute(f"UPDATE asr_tasks SET {cols} WHERE song_id = ?", params)

    def enqueue_song(
        self,
        song_id: str,
        language: str = "auto",
        force: bool = True,
        reference_provider: str = "auto",
        models: Any = None,
    ) -> Dict[str, Any]:
        song = self.app.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise AsrError(404, "Song not found.", "NOT_FOUND")
        if self._song_file(song) is None:
            raise AsrError(409, "Audio file is not available on disk.", "FILE_MISSING")
        language = _normalize_language(language)
        params = {
            "language": language,
            "reference_provider": reference_provider or "auto",
            "force": bool(force),
        }
        normalized_models = _normalize_models(models)
        if normalized_models:
            params["models"] = normalized_models
        existing = self.app.db.fetchone(
            "SELECT * FROM asr_tasks WHERE song_id = ?", (song_id,)
        )
        now = _now_ms()
        if existing and existing.get("status") == "running":
            return self._task_payload(existing)
        if existing and existing.get("status") in ("pending", "running"):
            return self._task_payload(existing)
        if existing and existing.get("status") == "done" and not force:
            return self._task_payload(existing)
        if existing:
            self.app.db.execute(
                "UPDATE asr_tasks SET status = 'pending', stage = 'queued', progress = 0, "
                "message = 'Queued', params = ?, result_path = NULL, reference_source = NULL, "
                "error = NULL, started_at = NULL, finished_at = NULL, updated_at = ? "
                "WHERE song_id = ?",
                (json.dumps(params), now, song_id),
            )
        else:
            self.app.db.execute(
                "INSERT INTO asr_tasks(song_id, status, stage, progress, message, params, "
                "result_path, reference_source, error, created_at, updated_at, started_at, finished_at) "
                "VALUES(?, 'pending', 'queued', 0, 'Queued', ?, NULL, NULL, NULL, ?, ?, NULL, NULL)",
                (song_id, json.dumps(params), now, now),
            )
        row = self.app.db.fetchone("SELECT * FROM asr_tasks WHERE song_id = ?", (song_id,))
        return self._task_payload(row) if row else {"song_id": song_id, "status": "pending"}

    def enqueue_all(
        self,
        language: str = "auto",
        force: bool = False,
        retry_errors: bool = True,
    ) -> Dict[str, Any]:
        language = _normalize_language(language)
        songs = self.app.db.fetchall(
            "SELECT id, file_path FROM songs WHERE status = 'DOWNLOADED' AND file_path IS NOT NULL "
            "AND TRIM(file_path) != '' ORDER BY playlist_id, position, id"
        )
        existing_rows = self.app.db.fetchall("SELECT song_id, status FROM asr_tasks")
        existing = {row["song_id"]: row["status"] for row in existing_rows}
        to_enqueue: List[str] = []
        skipped_done = 0
        skipped_active = 0
        missing_files = 0
        for song in songs:
            path = self._song_file(song)
            if path is None:
                missing_files += 1
                continue
            status = existing.get(song["id"])
            if status == "running":
                skipped_active += 1
                continue
            if status == "pending":
                skipped_active += 1
                continue
            if status == "done" and not force:
                skipped_done += 1
                continue
            if status == "error" and not retry_errors and not force:
                continue
            to_enqueue.append(song["id"])

        now = _now_ms()
        params_json = json.dumps(
            {
                "language": language,
                "reference_provider": "auto",
                "force": True,
                "batch": True,
            }
        )
        if to_enqueue:
            with self.app.db.tx() as con:
                for song_id in to_enqueue:
                    con.execute(
                        "INSERT INTO asr_tasks(song_id, status, stage, progress, message, params, "
                        "result_path, reference_source, error, created_at, updated_at, started_at, finished_at) "
                        "VALUES(?, 'pending', 'queued', 0, 'Queued', ?, NULL, NULL, NULL, ?, ?, NULL, NULL) "
                        "ON CONFLICT(song_id) DO UPDATE SET status = 'pending', stage = 'queued', "
                        "progress = 0, message = 'Queued', params = excluded.params, result_path = NULL, "
                        "reference_source = NULL, error = NULL, started_at = NULL, finished_at = NULL, "
                        "updated_at = excluded.updated_at",
                        (song_id, params_json, now, now),
                    )
        return {
            "enqueued": len(to_enqueue),
            "skipped_done": skipped_done,
            "skipped_active": skipped_active,
            "missing_files": missing_files,
            "total_downloaded": len(songs),
        }

    def clear_pending(self) -> Dict[str, Any]:
        count = self.app.db.execute("DELETE FROM asr_tasks WHERE status = 'pending'")
        return {"cleared": count}

    def pause(self) -> Dict[str, Any]:
        self._paused = True
        return self.status()

    def resume(self) -> Dict[str, Any]:
        self._paused = False
        return self.status()

    # -- serialization ----------------------------------------------------

    def _task_payload(self, row: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
        if row is None:
            return None
        payload = dict(row)
        payload["params"] = _decode_params(payload.get("params"))
        payload["progress"] = int(payload.get("progress") or 0)
        return payload

    def get_task(self, song_id: str) -> Optional[Dict[str, Any]]:
        row = self.app.db.fetchone("SELECT * FROM asr_tasks WHERE song_id = ?", (song_id,))
        return self._task_payload(row)

    def get_song_generation(self, song_id: str) -> Dict[str, Any]:
        song = self.app.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise AsrError(404, "Song not found.", "NOT_FOUND")
        task = self.get_task(song_id)
        result = None
        result_error = None
        result_path = None
        if task and task.get("result_path"):
            result_path = task.get("result_path")
        else:
            fallback = self.results_dir / f"{song_id}.json"
            if fallback.is_file() and (not task or task.get("status") == "done"):
                result_path = str(fallback)
        if result_path and Path(result_path).is_file():
            try:
                result = json.loads(Path(result_path).read_text(encoding="utf-8"))
            except Exception as exc:  # noqa: BLE001
                result_error = f"Could not read result JSON: {exc}"
        return {
            "song_id": song_id,
            "song": {
                "id": song.get("id"),
                "title": song.get("title") or "",
                "artists": song.get("artists") or "",
                "album": song.get("album") or "",
                "duration_ms": int(song.get("duration_ms") or 0),
                "lyrics": song.get("lyrics"),
                "lyrics_source": song.get("lyrics_source"),
                "lyrics_edited": bool(song.get("lyrics_edited")),
                "lyrics_offset_ms": int(song.get("lyrics_offset_ms") or 0),
            },
            "task": task,
            "result": result,
            "result_error": result_error,
        }

    def list_results(self) -> List[Dict[str, Any]]:
        rows = self.app.db.fetchall(
            "SELECT t.song_id, t.updated_at, t.finished_at, t.reference_source, "
            "s.title, s.artists, s.lyrics_source, s.lyrics_edited "
            "FROM asr_tasks t JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'done' ORDER BY COALESCE(t.finished_at, t.updated_at) DESC LIMIT 10000"
        )
        return rows

    def status(self) -> Dict[str, Any]:
        rows = self.app.db.fetchall(
            "SELECT status, COUNT(*) AS count FROM asr_tasks GROUP BY status"
        )
        counts = {"pending": 0, "running": 0, "done": 0, "error": 0}
        for row in rows:
            status = str(row.get("status") or "")
            if status in counts:
                counts[status] = int(row.get("count") or 0)
        counts["total"] = sum(counts.values())

        active_row = self.app.db.fetchone(
            "SELECT t.*, s.title, s.artists FROM asr_tasks t "
            "LEFT JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'running' ORDER BY t.started_at DESC LIMIT 1"
        )
        active = None
        if active_row:
            active = {
                "song_id": active_row.get("song_id"),
                "title": active_row.get("title") or "",
                "artists": active_row.get("artists") or "",
                "stage": active_row.get("stage") or "",
                "progress": int(active_row.get("progress") or 0),
                "message": active_row.get("message") or "",
                "started_at": active_row.get("started_at"),
                "reference_source": active_row.get("reference_source"),
            }
        next_row = self.app.db.fetchone(
            "SELECT t.song_id, s.title, s.artists FROM asr_tasks t "
            "LEFT JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'pending' ORDER BY t.created_at ASC, t.rowid ASC LIMIT 1"
        )
        next_task = None
        if next_row:
            next_task = {
                "song_id": next_row.get("song_id"),
                "title": next_row.get("title") or "",
                "artists": next_row.get("artists") or "",
            }
        with self._state_lock:
            proc = self._proc
            worker_alive = bool(proc is not None and proc.poll() is None)
            worker_loaded = bool(worker_alive and self._worker_loaded)
            unload_requested = bool(self._unload_requested)
            last_unloaded_at = self._last_unloaded_at
            last_unload_reason = self._last_unload_reason
        idle_for = max(0.0, time.monotonic() - self._last_activity) if worker_alive else 0.0
        return {
            "paused": bool(self._paused),
            "worker_running": worker_alive,
            "worker_pid": proc.pid if worker_alive and proc is not None else None,
            "worker_loaded": worker_loaded,
            "models_loaded": worker_loaded,
            "worker_idle_s": round(idle_for, 3) if worker_alive else None,
            "idle_timeout_s": self._idle_timeout_s,
            "unload_requested": unload_requested,
            "last_unloaded_at": last_unloaded_at,
            "last_unload_reason": last_unload_reason,
            "python": self._resolve_python(),
            "counts": counts,
            "active": active,
            "next": next_task,
            "updated_at": _now_ms(),
        }

    # -- reference resolution --------------------------------------------

    def _resolve_reference(
        self, song: Dict[str, Any], provider: str = "auto"
    ) -> tuple[Optional[str], Optional[str]]:
        title = str(song.get("title") or "").strip()
        artists = str(song.get("artists") or "").strip()
        album = str(song.get("album") or "").strip()
        duration_ms = int(song.get("duration_ms") or 0)
        reference_text: Optional[str] = None
        reference_source: Optional[str] = None
        if title:
            try:
                resolved = self.app._lyrics_resolver.fetch(
                    title,
                    artists,
                    album=album,
                    duration_ms=duration_ms,
                    provider=provider or "auto",
                )
            except Exception:  # noqa: BLE001 - network failure falls back to DB lyrics
                resolved = None
            if resolved:
                text, source = resolved
                if text and str(text).strip():
                    reference_text = str(text).strip()
                    reference_source = source
        stored = str(song.get("lyrics") or "").strip()
        stored_source = str(song.get("lyrics_source") or "stored")
        # If the user manually edited the stored lyrics (and they weren't just
        # a previous ASR generation), treat them as the reference layout.
        if (
            stored
            and bool(song.get("lyrics_edited"))
            and stored_source != "asr"
        ):
            return stored, stored_source
        if not reference_text and stored:
            reference_text = stored
            reference_source = stored_source
        return reference_text, reference_source

    # -- worker loop ------------------------------------------------------

    def _claim_next(self) -> Optional[Dict[str, Any]]:
        with self.app.db.tx() as con:
            row = con.execute(
                "SELECT * FROM asr_tasks WHERE status = 'pending' "
                "ORDER BY created_at ASC, rowid ASC LIMIT 1"
            ).fetchone()
            if row is None:
                return None
            task = dict(row)
            now = _now_ms()
            con.execute(
                "UPDATE asr_tasks SET status = 'running', stage = 'starting', progress = 1, "
                "message = 'Preparing…', started_at = ?, updated_at = ? WHERE song_id = ?",
                (now, now, task["song_id"]),
            )
            task["status"] = "running"
            task["started_at"] = now
            task["stage"] = "starting"
            task["progress"] = 1
            task["message"] = "Preparing…"
            return task

    def _mark_error(self, song_id: str, message: str) -> None:
        now = _now_ms()
        self.app.db.execute(
            "UPDATE asr_tasks SET status = 'error', stage = 'error', message = ?, error = ?, "
            "finished_at = ?, updated_at = ? WHERE song_id = ?",
            (message[:1000], message[:4000], now, now, song_id),
        )

    def _process_claimed(self, row: Dict[str, Any]) -> None:
        song_id = str(row.get("song_id"))
        if self._reset_event.is_set():
            return
        song = self.app.db.get_song(song_id, include_lyrics=True)
        if song is None:
            self._mark_error(song_id, "Song was deleted before generation started.")
            return
        audio_path = self._song_file(song)
        if audio_path is None:
            self._mark_error(song_id, "Audio file is not available on disk.")
            return
        params = _decode_params(row.get("params"))
        language = _normalize_language(params.get("language"))
        provider = str(params.get("reference_provider") or "auto")

        self._update_row(
            song_id,
            stage="reference",
            progress=3,
            message="Resolving online reference lyrics…",
        )
        reference_text, reference_source = self._resolve_reference(song, provider)
        if reference_source:
            self._update_row(song_id, reference_source=reference_source)

        result_path = self.results_dir / f"{song_id}.json"
        task = {
            "song_id": song_id,
            "audio_path": str(audio_path),
            "title": song.get("title") or "",
            "artists": song.get("artists") or "",
            "duration_ms": int(song.get("duration_ms") or 0),
            "reference_text": reference_text,
            "reference_source": reference_source,
            "language": language,
            "result_path": str(result_path),
        }
        requested_models = _normalize_models(params.get("models"))
        if requested_models:
            task["models"] = requested_models

        try:
            proc = self._ensure_worker()
        except Exception as exc:  # noqa: BLE001
            self._mark_error(song_id, f"Could not start GPU worker: {exc}")
            return
        self._worker_loaded = True
        self._last_activity = time.monotonic()

        self._update_row(
            song_id,
            stage="starting",
            progress=5,
            message="Starting GPU worker…",
        )
        try:
            assert proc.stdin is not None and proc.stdout is not None
            proc.stdin.write(json.dumps(task, ensure_ascii=False) + "\n")
            proc.stdin.flush()
        except Exception as exc:  # noqa: BLE001
            self._restart_worker()
            self._mark_error(song_id, f"Could not send task to GPU worker: {exc}")
            return

        while not self._stop.is_set() and not self._reset_event.is_set():
            try:
                line = proc.stdout.readline()
            except Exception:  # noqa: BLE001
                if self._reset_event.is_set():
                    return
                if self._stop.is_set():
                    self._update_row(
                        song_id,
                        status="pending",
                        stage="queued",
                        progress=0,
                        message="Queued (server restart)",
                        started_at=None,
                    )
                    return
                self._restart_worker()
                self._mark_error(song_id, "GPU worker pipe failed unexpectedly.")
                return
            if line == "":
                if self._reset_event.is_set():
                    return
                if self._stop.is_set():
                    # Server stopping: leave task pending for restart.
                    self._update_row(
                        song_id,
                        status="pending",
                        stage="queued",
                        progress=0,
                        message="Queued (server restart)",
                        started_at=None,
                    )
                    return
                self._restart_worker()
                self._mark_error(
                    song_id,
                    "GPU worker exited unexpectedly. See asr/worker.log for details.",
                )
                return
            try:
                event = json.loads(line)
            except Exception:  # noqa: BLE001
                continue
            if not isinstance(event, dict):
                continue
            if self._reset_event.is_set():
                return
            event_type = event.get("type")
            event_song = str(event.get("song_id") or "")
            if event_type == "event":
                if event_song and event_song != song_id:
                    continue
                stage = str(event.get("stage") or "")
                progress = int(event.get("progress") or 0)
                message = str(event.get("message") or "")
                fields: Dict[str, Any] = {}
                if stage:
                    fields["stage"] = stage
                fields["progress"] = max(0, min(100, progress))
                if message:
                    fields["message"] = message
                if fields:
                    self._update_row(song_id, **fields)
                continue
            if event_type == "result":
                if event_song and event_song != song_id:
                    continue
                if not result_path.is_file():
                    self._mark_error(song_id, "GPU worker finished but result file is missing.")
                    return
                stats = event.get("stats") or {}
                mode = str(stats.get("mode") or "reference")
                lines_count = int(stats.get("matched_lines") or 0)
                matched = lines_count
                estimated = 0
                try:
                    result_obj = json.loads(result_path.read_text(encoding="utf-8"))
                    result_lines = result_obj.get("lines") or []
                    lines_count = len(result_lines)
                    estimated = sum(1 for line in result_lines if line.get("estimated"))
                    matched = lines_count - estimated
                    mode = str((result_obj.get("stats") or {}).get("mode") or mode)
                    model_results = result_obj.get("models") or {}
                except Exception:  # noqa: BLE001 - fall back to worker stats
                    result_obj = {}
                    model_results = {}
                if isinstance(model_results, dict) and model_results:
                    parts: List[str] = []
                    order = ["nano", "full"] + [
                        key for key in model_results if key not in ("nano", "full")
                    ]
                    for key in order:
                        model_data = model_results.get(key)
                        if not isinstance(model_data, dict):
                            continue
                        short = "nano" if key == "nano" else ("2.0" if key == "full" else key)
                        m_lines = model_data.get("lines") or []
                        m_mode = str((model_data.get("stats") or {}).get("mode") or "reference")
                        if m_mode == "reference":
                            m_est = sum(1 for line in m_lines if line.get("estimated"))
                            parts.append(
                                f"{short} {len(m_lines)} lines ({len(m_lines) - m_est} matched)"
                            )
                        else:
                            parts.append(f"{short} {len(m_lines)} ASR lines")
                    comparison = (result_obj.get("timings") or {}).get("comparison") or {}
                    ratio = comparison.get("transcribe_ratio")
                    if ratio:
                        parts.append(f"2.0 {float(ratio):.2f}× slower")
                    summary = "Done: " + " · ".join(parts)
                elif mode == "reference":
                    summary = f"Done: {lines_count} lines ({matched} matched, {estimated} estimated)"
                else:
                    summary = f"Done: {lines_count} ASR lines ({mode.replace('_', ' ')})"
                now = _now_ms()
                self.app.db.execute(
                    "UPDATE asr_tasks SET status = 'done', stage = 'done', progress = 100, "
                    "message = ?, result_path = ?, reference_source = ?, error = NULL, "
                    "finished_at = ?, updated_at = ? WHERE song_id = ?",
                    (
                        summary,
                        str(result_path),
                        event.get("reference_source") or reference_source,
                        now,
                        now,
                        song_id,
                    ),
                )
                return
            if event_type == "error":
                if event_song and event_song != song_id:
                    continue
                self._mark_error(song_id, str(event.get("error") or "Generation failed."))
                return
        # stop requested while reading
        if self._reset_event.is_set():
            return
        self._update_row(
            song_id,
            status="pending",
            stage="queued",
            progress=0,
            message="Queued (server restart)",
            started_at=None,
        )

    def _loop(self) -> None:
        while not self._stop.is_set():
            if self._unload_requested:
                self._unload_requested = False
                self._shutdown_idle_worker("manual")
            self._maybe_unload_idle_worker()
            if self._paused:
                self._stop.wait(0.35)
                continue
            row = None
            try:
                row = self._claim_next()
            except Exception:  # noqa: BLE001
                row = None
            if row is None:
                self._stop.wait(0.5)
                continue
            with self._busy_cond:
                self._busy = True
            try:
                self._process_claimed(row)
            except Exception as exc:  # noqa: BLE001
                if self._reset_event.is_set():
                    pass
                elif self._stop.is_set():
                    self._update_row(
                        str(row.get("song_id")),
                        status="pending",
                        stage="queued",
                        progress=0,
                        message="Queued (server restart)",
                        started_at=None,
                    )
                else:
                    self._mark_error(str(row.get("song_id")), f"Internal generation error: {exc}")
                    self._restart_worker()
            finally:
                self._last_activity = time.monotonic()
                with self._busy_cond:
                    self._busy = False
                    self._busy_cond.notify_all()

    def reset_all(self) -> Dict[str, Any]:
        """Stop the active GPU worker/task and delete all ASR tasks/cache/temp."""
        with self._state_lock:
            self._paused = True
            self._unload_requested = False
            self._reset_event.set()
            proc = self._proc
            self._proc = None
            self._worker_loaded = False
        if proc is not None and proc.poll() is None:
            try:
                proc.kill()
            except Exception:  # noqa: BLE001
                pass
            try:
                proc.wait(timeout=3)
            except Exception:  # noqa: BLE001
                pass
        with self._busy_cond:
            self._busy_cond.notify_all()
            self._busy_cond.wait_for(lambda: not self._busy, timeout=8.0)
        if proc is not None:
            for stream in (proc.stdin, proc.stdout):
                try:
                    if stream is not None and not stream.closed:
                        stream.close()
                except Exception:  # noqa: BLE001
                    pass
        with self._state_lock:
            handle = self._log_handle
            self._log_handle = None
        if handle is not None:
            try:
                handle.close()
            except Exception:  # noqa: BLE001
                pass
        deleted_tasks = 0
        try:
            deleted_tasks = self.app.db.execute("DELETE FROM asr_tasks")
        except Exception:  # noqa: BLE001
            deleted_tasks = 0
        removed_results = 0
        removed_tmp = 0
        for folder in (self.results_dir, self.tmp_dir):
            try:
                folder.mkdir(parents=True, exist_ok=True)
                for child in list(folder.iterdir()):
                    try:
                        if child.is_dir():
                            shutil.rmtree(child, ignore_errors=True)
                        else:
                            child.unlink(missing_ok=True)
                        if folder == self.results_dir:
                            removed_results += 1
                        else:
                            removed_tmp += 1
                    except OSError:
                        pass
            except OSError:
                pass
        self._reset_event.clear()
        self._paused = False
        self._last_activity = time.monotonic()
        return {
            "deleted_tasks": int(deleted_tasks),
            "removed_results": removed_results,
            "removed_tmp": removed_tmp,
        }

    def shutdown(self) -> None:
        self._stop.set()
        try:
            # Put an in-flight task back in the pending queue so the next server
            # start resumes it rather than leaving it stuck as running.
            self.app.db.execute(
                "UPDATE asr_tasks SET status = 'pending', stage = 'queued', progress = 0, "
                "message = 'Queued (server restart)', started_at = NULL, updated_at = ? "
                "WHERE status = 'running'",
                (_now_ms(),),
            )
        except Exception:  # noqa: BLE001
            pass
        with self._state_lock:
            self._unload_requested = False
            self._close_worker_handles()
        self._last_unload_reason = "server_shutdown"
