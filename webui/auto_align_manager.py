"""Background manager for automatic alignment dataset generation.

For each downloaded song:
  1. Fetch the original timed internet lyrics from LRCLIB (lrclib.net).
  2. Ensure Cohere 2.0 (full) ASR word timestamps exist, reusing an existing
     result with ``models.full`` when available.
  3. Align the original lyrics onto Cohere 2.0's generated timestamps and
     compute a success score.  The task's ``mode`` is ``rigid`` (one global
     delta t for every line) or ``nonrigid`` (per-line calculated first-word
     timestamps with neighbor estimation for unreliable lines).
  4. Auto-approve high-confidence songs (rigid saves original lyrics + delta t;
     nonrigid overwrites timings with the original text + calculated per-line
     timestamps), or leave low-confidence songs in the rejected / needs-review
     list.

Task state is persisted in SQLite (``auto_align_tasks``) so a long batch
survives UI reloads and server restarts.  Detailed alignment evidence is stored
as JSON under ``<data_dir>/auto_align/results/<song_id>.json``.
"""

from __future__ import annotations

import json
import os
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any, Dict, List, Optional

from asr_manager import AsrError
from asr_pipeline import format_lrc, parse_reference_lyrics
from auto_align import (
    AUTO_ALIGN_THRESHOLDS,
    NONRIGID_ALIGN_THRESHOLDS,
    normalize_align_mode,
    nonrigid_align_original_to_generated,
    rigid_align_original_to_generated,
)

WEBUI_DIR = Path(__file__).resolve().parent
FULL_MODEL_ID = "CohereLabs/cohere-transcribe-2.0"


class AutoAlignError(Exception):
    def __init__(self, status: int, message: str, code: str = "AUTO_ALIGN_ERROR") -> None:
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


def _row_mode(row: Optional[Dict[str, Any]]) -> str:
    if not row:
        return "rigid"
    try:
        return normalize_align_mode(_decode_params(row.get("params")).get("mode"))
    except ValueError:
        return "rigid"


def _safe_mode(value: Optional[str]) -> str:
    try:
        return normalize_align_mode(value)
    except ValueError as exc:
        raise AutoAlignError(400, str(exc), "BAD_MODE") from None


def _align_for_mode(
    mode: str,
    reference_text: str,
    generated_words: Any,
    reference_source: Optional[str] = None,
    duration_ms: int = 0,
) -> Dict[str, Any]:
    if mode == "nonrigid":
        return nonrigid_align_original_to_generated(
            reference_text,
            generated_words,
            reference_source=reference_source,
            duration_ms=duration_ms,
        )
    return rigid_align_original_to_generated(
        reference_text,
        generated_words,
        reference_source=reference_source,
        duration_ms=duration_ms,
    )


class AutoAlignManager:
    def __init__(self, app: Any) -> None:
        self.app = app
        self.data_dir = Path(app.data_dir)
        self.root = self.data_dir / "auto_align"
        self.results_dir = self.root / "results"
        self.results_dir.mkdir(parents=True, exist_ok=True)
        self._stop = threading.Event()
        self._paused = self._load_paused()
        self._state_lock = threading.RLock()
        self._reset_event = threading.Event()
        self._busy = False
        self._busy_cond = threading.Condition()

        # Anything left running from a previous process resumes as pending.
        try:
            self.app.db.execute(
                "UPDATE auto_align_tasks SET status = 'pending', stage = 'queued', "
                "progress = 0, message = 'Queued (server restart)', started_at = NULL, "
                "updated_at = ? WHERE status = 'running'",
                (_now_ms(),),
            )
        except Exception:  # noqa: BLE001
            pass

        self._thread = threading.Thread(
            target=self._loop,
            name="ghostify-auto-align",
            daemon=True,
        )
        self._thread.start()

    # -- helpers ----------------------------------------------------------

    def _load_paused(self) -> bool:
        """Restore the paused flag so a restart never auto-resumes a batch."""
        try:
            raw = self.app.db.get_setting_raw("auto_align_paused")
            if raw is None:
                return False
            return bool(json.loads(raw))
        except Exception:  # noqa: BLE001
            return False

    def _set_paused(self, paused: bool) -> None:
        self._paused = bool(paused)
        try:
            self.app.db.set_setting_raw("auto_align_paused", json.dumps(bool(paused)))
        except Exception:  # noqa: BLE001
            pass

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
        self.app.db.execute(f"UPDATE auto_align_tasks SET {cols} WHERE song_id = ?", params)

    def _task_payload(self, row: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
        if row is None:
            return None
        payload = dict(row)
        payload["params"] = _decode_params(payload.get("params"))
        if "asr_reused" in payload:
            payload["asr_reused"] = bool(payload.get("asr_reused"))
        return payload

    def _result_file(self, song_id: str) -> Path:
        return self.results_dir / f"{song_id}.json"

    def _write_result(self, song_id: str, payload: Dict[str, Any]) -> Path:
        self.results_dir.mkdir(parents=True, exist_ok=True)
        out_path = self._result_file(song_id)
        tmp_path = out_path.with_name(out_path.name + f".{uuid.uuid4().hex[:8]}.tmp")
        tmp_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        tmp_path.replace(out_path)
        return out_path

    def _reset_row_for_queue(
        self,
        song_id: str,
        force: bool,
        existing: Optional[Dict[str, Any]] = None,
        mode: str = "rigid",
    ) -> None:
        now = _now_ms()
        mode = _safe_mode(mode)
        params = json.dumps({"force": bool(force), "mode": mode})
        try:
            self._result_file(song_id).unlink(missing_ok=True)
        except OSError:
            pass
        if existing is None:
            existing = self.app.db.fetchone(
                "SELECT song_id FROM auto_align_tasks WHERE song_id = ?", (song_id,)
            )
        if existing:
            self.app.db.execute(
                "UPDATE auto_align_tasks SET status = 'pending', stage = 'queued', "
                "progress = 0, message = 'Queued', params = ?, reason = NULL, error = NULL, "
                "success_score = NULL, token_coverage = NULL, matched_line_ratio = NULL, "
                "timing_inlier_ratio = NULL, line_success_rate = NULL, delta_ms = NULL, "
                "reference_source = NULL, asr_reused = 0, result_path = NULL, "
                "created_at = ?, updated_at = ?, started_at = NULL, finished_at = NULL "
                "WHERE song_id = ?",
                (params, now, now, song_id),
            )
        else:
            self.app.db.execute(
                "INSERT INTO auto_align_tasks(song_id, status, stage, progress, message, params, "
                "result_path, reason, error, created_at, updated_at) "
                "VALUES(?, 'pending', 'queued', 0, 'Queued', ?, NULL, NULL, NULL, ?, ?)",
                (song_id, params, now, now),
            )

    # -- queue ------------------------------------------------------------

    def enqueue_song(
        self,
        song_id: str,
        force: bool = False,
        retry_rejected: bool = False,
        mode: str = "rigid",
    ) -> Dict[str, Any]:
        mode = _safe_mode(mode)
        song = self.app.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise AutoAlignError(404, "Song not found.", "NOT_FOUND")
        if self._song_file(song) is None:
            raise AutoAlignError(
                409, "Audio file is not available on disk.", "FILE_MISSING"
            )
        existing = self.app.db.fetchone(
            "SELECT * FROM auto_align_tasks WHERE song_id = ?", (song_id,)
        )
        if existing and existing.get("status") in ("pending", "running"):
            return self._task_payload(existing) or {"song_id": song_id, "status": "pending"}
        if existing and existing.get("status") == "approved" and not force:
            return self._task_payload(existing) or {"song_id": song_id, "status": "approved"}
        if (
            existing
            and existing.get("status") == "rejected"
            and not force
            and not retry_rejected
        ):
            return self._task_payload(existing) or {"song_id": song_id, "status": "rejected"}
        self._reset_row_for_queue(
            song_id, force=bool(force), existing=existing, mode=mode
        )
        row = self.app.db.fetchone(
            "SELECT * FROM auto_align_tasks WHERE song_id = ?", (song_id,)
        )
        return self._task_payload(row) or {"song_id": song_id, "status": "pending"}

    def _prefetch_missing_lyrics(self, songs: List[Dict[str, Any]]) -> Dict[str, int]:
        """Fetch + store LRCLIB lyrics for downloaded songs that lack them.

        The main ``Generate dataset`` action uses this so the auto-align queue
        only receives songs that are downloaded and have fetched lyrics.
        Already-stored lyrics are never overwritten; failed/not-found songs
        stay without lyrics and are excluded from the queue.
        """
        pending = [song for song in songs if not str(song.get("lyrics") or "").strip()]
        if not pending:
            return {"attempted": 0, "fetched": 0, "failed": 0}, set()

        def resolve_one(song: Dict[str, Any]) -> Optional[str]:
            title = str(song.get("title") or "").strip()
            if not title:
                return None
            artists = str(song.get("artists") or "").strip()
            album = str(song.get("album") or "").strip()
            try:
                duration_ms = int(song.get("duration_ms") or 0)
            except (TypeError, ValueError):
                duration_ms = 0
            try:
                resolved = self.app._lyrics_resolver.fetch(
                    title,
                    artists,
                    album=album,
                    duration_ms=duration_ms,
                    provider="auto",
                )
            except Exception:  # noqa: BLE001 - network/provider errors skip the song
                return None
            if not resolved:
                return None
            text = str(resolved[0] or "").strip()
            source = str(resolved[1] or "lrclib")
            if not text:
                return None
            try:
                self.app.db.update_song(
                    song["id"],
                    lyrics=text,
                    lyrics_source=source,
                    lyrics_edited=0,
                )
            except Exception:  # noqa: BLE001
                return None
            return str(song["id"])

        try:
            configured = int(os.environ.get("GHOSTIFY_AUTO_ALIGN_LYRICS_WORKERS", "8"))
        except (TypeError, ValueError):
            configured = 8
        workers = max(1, min(configured, len(pending)))
        fetched_ids = set()
        with ThreadPoolExecutor(max_workers=workers, thread_name_prefix="ghostify-lyrics") as pool:
            for song_id in pool.map(resolve_one, pending):
                if song_id:
                    fetched_ids.add(song_id)
        return {
            "attempted": len(pending),
            "fetched": len(fetched_ids),
            "failed": len(pending) - len(fetched_ids),
        }, fetched_ids

    def enqueue_all(
        self,
        only_with_lyrics: bool = False,
        force: bool = False,
        retry_rejected: bool = False,
        mode: str = "rigid",
        fetch_missing_lyrics: bool = False,
    ) -> Dict[str, Any]:
        mode = _safe_mode(mode)
        songs = self.app.db.fetchall(
            "SELECT id, file_path, lyrics, title, artists, album, duration_ms FROM songs "
            "WHERE status = 'DOWNLOADED' "
            "AND file_path IS NOT NULL AND TRIM(file_path) != '' "
            "ORDER BY playlist_id, position, id"
        )
        existing_rows = self.app.db.fetchall(
            "SELECT song_id, status FROM auto_align_tasks"
        )
        existing = {row["song_id"]: row for row in existing_rows}
        require_lyrics = bool(only_with_lyrics or fetch_missing_lyrics)
        selected: List[tuple[int, str]] = []
        fetch_candidates: List[tuple[int, Dict[str, Any]]] = []
        skipped_done = 0
        skipped_rejected = 0
        skipped_active = 0
        skipped_no_lyrics = 0
        missing_files = 0
        for idx, song in enumerate(songs):
            if self._song_file(song) is None:
                missing_files += 1
                continue
            row = existing.get(song["id"])
            status = row.get("status") if row else None
            if status in ("pending", "running"):
                skipped_active += 1
                continue
            if status == "approved" and not force:
                skipped_done += 1
                continue
            if status == "rejected" and not force and not retry_rejected:
                skipped_rejected += 1
                continue
            has_lyrics = bool(str(song.get("lyrics") or "").strip())
            if has_lyrics:
                selected.append((idx, song["id"]))
                continue
            if require_lyrics:
                if fetch_missing_lyrics:
                    fetch_candidates.append((idx, song))
                else:
                    skipped_no_lyrics += 1
                continue
            selected.append((idx, song["id"]))

        fetch_summary = {"attempted": 0, "fetched": 0, "failed": 0}
        if fetch_candidates:
            fetch_summary, fetched_now = self._prefetch_missing_lyrics(
                [song for _, song in fetch_candidates]
            )
            for idx, song in fetch_candidates:
                if song["id"] in fetched_now:
                    selected.append((idx, song["id"]))
                else:
                    skipped_no_lyrics += 1
        to_enqueue = [song_id for _, song_id in sorted(selected, key=lambda item: item[0])]

        if to_enqueue:
            with self.app.db.tx() as con:
                now = _now_ms()
                params = json.dumps({"force": bool(force), "mode": mode})
                for song_id in to_enqueue:
                    stale = self._result_file(song_id)
                    try:
                        stale.unlink(missing_ok=True)
                    except OSError:
                        pass
                    con.execute(
                        "INSERT INTO auto_align_tasks(song_id, status, stage, progress, message, params, "
                        "result_path, reason, error, created_at, updated_at) "
                        "VALUES(?, 'pending', 'queued', 0, 'Queued', ?, NULL, NULL, NULL, ?, ?) "
                        "ON CONFLICT(song_id) DO UPDATE SET status = 'pending', stage = 'queued', "
                        "progress = 0, message = 'Queued', params = excluded.params, reason = NULL, "
                        "error = NULL, success_score = NULL, token_coverage = NULL, "
                        "matched_line_ratio = NULL, timing_inlier_ratio = NULL, line_success_rate = NULL, "
                        "delta_ms = NULL, reference_source = NULL, asr_reused = 0, result_path = NULL, "
                        "created_at = excluded.created_at, updated_at = excluded.updated_at, "
                        "started_at = NULL, finished_at = NULL",
                        (song_id, params, now, now),
                    )
        return {
            "mode": mode,
            "enqueued": len(to_enqueue),
            "skipped_approved": skipped_done,
            "skipped_rejected": skipped_rejected,
            "skipped_active": skipped_active,
            "skipped_no_lyrics": skipped_no_lyrics,
            "missing_files": missing_files,
            "fetched_lyrics": int(fetch_summary.get("fetched") or 0),
            "lyrics_fetch_attempted": int(fetch_summary.get("attempted") or 0),
            "lyrics_fetch_failed": int(fetch_summary.get("failed") or 0),
            "total_downloaded": len(songs),
        }

    def enqueue_rejected(self, mode: Optional[str] = None) -> Dict[str, Any]:
        chosen_mode = _safe_mode(mode) if mode is not None else None
        rows = self.app.db.fetchall(
            "SELECT t.song_id, t.params, s.file_path FROM auto_align_tasks t "
            "JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'rejected' ORDER BY t.finished_at ASC, t.updated_at ASC"
        )
        count = 0
        missing = 0
        for row in rows:
            if self._song_file(row) is None:
                missing += 1
                continue
            existing = self.app.db.fetchone(
                "SELECT * FROM auto_align_tasks WHERE song_id = ?", (row["song_id"],)
            )
            row_mode = chosen_mode or _row_mode(row)
            self._reset_row_for_queue(
                row["song_id"], force=True, existing=existing, mode=row_mode
            )
            count += 1
        return {"enqueued": count, "missing_files": missing, "mode": chosen_mode}

    def clear_pending(self) -> Dict[str, Any]:
        count = self.app.db.execute(
            "DELETE FROM auto_align_tasks WHERE status = 'pending'"
        )
        return {"cleared": count}

    def pause(self) -> Dict[str, Any]:
        self._set_paused(True)
        return self.status()

    def resume(self) -> Dict[str, Any]:
        self._set_paused(False)
        return self.status()

    # -- status / inspection ---------------------------------------------

    def status(self) -> Dict[str, Any]:
        rows = self.app.db.fetchall(
            "SELECT status, COUNT(*) AS count FROM auto_align_tasks GROUP BY status"
        )
        counts = {"pending": 0, "running": 0, "approved": 0, "rejected": 0}
        for row in rows:
            key = str(row.get("status") or "")
            if key in counts:
                counts[key] = int(row.get("count") or 0)
        counts["total"] = sum(counts.values())

        downloaded_row = self.app.db.fetchone(
            "SELECT COUNT(*) AS count FROM songs WHERE status = 'DOWNLOADED' "
            "AND file_path IS NOT NULL AND TRIM(file_path) != ''"
        )
        downloaded = int(downloaded_row.get("count") or 0) if downloaded_row else 0
        unqueued = max(0, downloaded - counts["total"])

        active_row = self.app.db.fetchone(
            "SELECT t.*, s.title, s.artists FROM auto_align_tasks t "
            "LEFT JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'running' ORDER BY t.started_at DESC LIMIT 1"
        )
        mode_counts = {"rigid": 0, "nonrigid": 0}
        for mode_row in self.app.db.fetchall("SELECT params FROM auto_align_tasks"):
            mode_counts[_row_mode(mode_row)] = mode_counts.get(_row_mode(mode_row), 0) + 1
        active = None
        if active_row:
            started = active_row.get("started_at")
            active = {
                "song_id": active_row.get("song_id"),
                "title": active_row.get("title") or "",
                "artists": active_row.get("artists") or "",
                "stage": active_row.get("stage") or "",
                "progress": int(active_row.get("progress") or 0),
                "message": active_row.get("message") or "",
                "mode": _row_mode(active_row),
                "started_at": started,
                "elapsed_ms": max(0, _now_ms() - int(started)) if started else 0,
            }
        next_row = self.app.db.fetchone(
            "SELECT t.song_id, t.params, s.title, s.artists FROM auto_align_tasks t "
            "LEFT JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'pending' ORDER BY t.created_at ASC, t.rowid ASC LIMIT 1"
        )
        next_task = None
        if next_row:
            next_task = {
                "song_id": next_row.get("song_id"),
                "title": next_row.get("title") or "",
                "artists": next_row.get("artists") or "",
                "mode": _row_mode(next_row),
            }
        last_row = self.app.db.fetchone(
            "SELECT MAX(finished_at) AS last_finished_at FROM auto_align_tasks "
            "WHERE status IN ('approved', 'rejected')"
        )
        return {
            "paused": bool(self._paused),
            "counts": counts,
            "downloaded": downloaded,
            "unqueued": unqueued,
            "active": active,
            "next": next_task,
            "last_finished_at": last_row.get("last_finished_at") if last_row else None,
            "thresholds": dict(AUTO_ALIGN_THRESHOLDS),
            "nonrigid_thresholds": dict(NONRIGID_ALIGN_THRESHOLDS),
            "modes": mode_counts,
            "updated_at": _now_ms(),
        }

    def list_tasks(
        self,
        status: str = "all",
        limit: int = 60,
        offset: int = 0,
        query: str = "",
    ) -> Dict[str, Any]:
        status = str(status or "all").strip().lower()
        if status not in ("all", "current", "pending", "running", "approved", "rejected"):
            raise AutoAlignError(400, "Unknown auto-align status filter.", "BAD_REQUEST")
        try:
            limit = int(limit)
        except (TypeError, ValueError):
            limit = 60
        try:
            offset = int(offset)
        except (TypeError, ValueError):
            offset = 0
        limit = max(1, min(200, limit))
        offset = max(0, offset)

        where: List[str] = []
        params: List[Any] = []
        if status == "current":
            where.append("t.status IN ('pending', 'running')")
        elif status != "all":
            where.append("t.status = ?")
            params.append(status)
        needle = str(query or "").strip().lower()
        if needle:
            where.append(
                "(LOWER(COALESCE(s.title, '')) LIKE ? OR LOWER(COALESCE(s.artists, '')) LIKE ?)"
            )
            like = f"%{needle}%"
            params.extend([like, like])
        where_sql = ("WHERE " + " AND ".join(where)) if where else ""

        count_row = self.app.db.fetchone(
            "SELECT COUNT(*) AS count FROM auto_align_tasks t "
            "LEFT JOIN songs s ON s.id = t.song_id "
            f"{where_sql}",
            params,
        )
        total = int(count_row.get("count") or 0) if count_row else 0

        if status == "current":
            order_sql = (
                "ORDER BY CASE t.status WHEN 'running' THEN 0 ELSE 1 END, "
                "CASE WHEN t.status = 'pending' THEN t.created_at END ASC, "
                "COALESCE(t.finished_at, t.updated_at) DESC"
            )
        else:
            order_sql = (
                "ORDER BY CASE t.status WHEN 'running' THEN 0 "
                "WHEN 'pending' THEN 1 ELSE 2 END, "
                "COALESCE(t.finished_at, t.updated_at) DESC, t.rowid DESC"
            )

        rows = self.app.db.fetchall(
            "SELECT t.song_id, t.status, t.stage, t.progress, t.message, t.reason, "
            "t.error, t.success_score, t.token_coverage, t.matched_line_ratio, "
            "t.timing_inlier_ratio, t.line_success_rate, t.delta_ms, t.reference_source, "
            "t.asr_reused, t.result_path, t.created_at, t.updated_at, t.started_at, "
            "t.finished_at, t.params, "
            "s.title, s.artists, s.album, s.duration_ms, s.cover_url, s.file_path, "
            "s.lyrics_source, s.lyrics_edited, s.lyrics_offset_ms, s.status AS song_status "
            "FROM auto_align_tasks t LEFT JOIN songs s ON s.id = t.song_id "
            f"{where_sql} {order_sql} LIMIT ? OFFSET ?",
            params + [limit, offset],
        )
        tasks = [self._task_payload(row) for row in rows]
        return {
            "tasks": [task for task in tasks if task],
            "total": total,
            "limit": limit,
            "offset": offset,
            "status": status,
        }

    def get_task_detail(self, song_id: str) -> Dict[str, Any]:
        row = self.app.db.fetchone(
            "SELECT * FROM auto_align_tasks WHERE song_id = ?", (song_id,)
        )
        if row is None:
            raise AutoAlignError(404, "Auto-align task not found.", "NOT_FOUND")
        task = self._task_payload(row)
        song = self.app.db.get_song(song_id, include_lyrics=True)
        result = None
        result_error = None
        result_path = row.get("result_path")
        if result_path and Path(result_path).is_file():
            try:
                result = json.loads(Path(result_path).read_text(encoding="utf-8"))
            except Exception as exc:  # noqa: BLE001
                result_error = f"Could not read auto-align result JSON: {exc}"
        return {
            "song_id": song_id,
            "task": task,
            "song": {
                "id": song_id,
                "title": (song or {}).get("title") or "",
                "artists": (song or {}).get("artists") or "",
                "album": (song or {}).get("album") or "",
                "duration_ms": int((song or {}).get("duration_ms") or 0),
                "cover_url": (song or {}).get("cover_url"),
                "file_path": (song or {}).get("file_path"),
                "lyrics_source": (song or {}).get("lyrics_source"),
                "lyrics_edited": bool((song or {}).get("lyrics_edited")),
                "lyrics_offset_ms": int((song or {}).get("lyrics_offset_ms") or 0),
                "lyrics": (song or {}).get("lyrics"),
            }
            if song
            else None,
            "result": result,
            "result_error": result_error,
        }

    # -- reference resolution --------------------------------------------

    def _resolve_original_lyrics(
        self, song: Dict[str, Any]
    ) -> tuple[Optional[str], Optional[str]]:
        title = str(song.get("title") or "").strip()
        artists = str(song.get("artists") or "").strip()
        album = str(song.get("album") or "").strip()
        duration_ms = int(song.get("duration_ms") or 0)

        online_candidates: List[tuple[str, str]] = []
        plain_fallback: Optional[tuple[str, str]] = None

        def add_candidate(result: Optional[tuple[str, str]], source_hint: str = "") -> Optional[tuple[str, str]]:
            nonlocal plain_fallback
            if not result:
                return None
            text = str(result[0] or "").strip()
            source = str(result[1] or source_hint or "")
            if not text:
                return None
            parsed = parse_reference_lyrics(text)
            if parsed.get("timed") and parsed.get("lines"):
                return text, source
            if parsed.get("lines") and plain_fallback is None:
                plain_fallback = (text, source)
            return None

        if title:
            try:
                resolved = self.app._lyrics_resolver.fetch(
                    title, artists, album=album, duration_ms=duration_ms, provider="auto"
                )
            except Exception:  # noqa: BLE001 - network failure falls back
                resolved = None
            timed = add_candidate(resolved, "lrclib")
            if timed:
                return timed

        stored = str(song.get("lyrics") or "").strip()
        stored_source = str(song.get("lyrics_source") or "stored")
        if stored and stored_source not in ("asr", "auto-align"):
            parsed_stored = parse_reference_lyrics(stored)
            if parsed_stored.get("timed") and parsed_stored.get("lines"):
                return stored, stored_source
            if parsed_stored.get("lines") and plain_fallback is None:
                plain_fallback = (stored, stored_source)

        if plain_fallback is not None:
            return plain_fallback
        return None, None

    # -- result payload ---------------------------------------------------

    def _build_result_payload(
        self,
        song: Dict[str, Any],
        audio_path: Path,
        analysis: Dict[str, Any],
        reference_source: Optional[str],
        full_model: Optional[Dict[str, Any]] = None,
        reused: bool = False,
    ) -> Dict[str, Any]:
        now = _now_ms()
        duration_ms = int(song.get("duration_ms") or 0)
        words = list((full_model or {}).get("words") or [])
        generated = {
            "model": "full",
            "model_id": FULL_MODEL_ID,
            "label": "Cohere 2.0",
            "reused_existing": bool(reused),
            "words": words,
            "lines": analysis.get("generated_lines") or [],
            "lrc": analysis.get("generated_lrc") or "",
            "asr_timings": (full_model or {}).get("timings")
            or (full_model or {}).get("timing")
            or None,
        }
        mode = analysis.get("mode") or "rigid"
        return {
            "mode": mode,
            "alignment_mode": mode,
            "song_id": song.get("id"),
            "title": song.get("title") or "",
            "artists": song.get("artists") or "",
            "album": song.get("album") or "",
            "duration_ms": duration_ms,
            "audio_path": str(audio_path),
            "reference_source": reference_source,
            "generated_at": now,
            "analyzed_at": now,
            "approved": bool(analysis.get("approved")),
            "reason": analysis.get("reason"),
            "message": analysis.get("message"),
            "original_lyrics": analysis.get("original_lyrics") or "",
            "reference": analysis.get("reference") or {},
            "generated": generated,
            "delta_ms": analysis.get("delta_ms"),
            "success_score": analysis.get("success_score"),
            "metrics": analysis.get("metrics") or {},
            "checks": analysis.get("checks") or {},
            "thresholds": analysis.get("thresholds")
            or dict(
                NONRIGID_ALIGN_THRESHOLDS
                if mode == "nonrigid"
                else AUTO_ALIGN_THRESHOLDS
            ),
            "original_lines": analysis.get("original_lines") or [],
            "lines": analysis.get("lines") or [],
            "calculated_lrc": analysis.get("calculated_lrc"),
            "shifted_lrc": analysis.get("shifted_lrc"),
            "warnings": analysis.get("warnings") or [],
        }

    def _mark_rejected(
        self,
        song_id: str,
        reason: str,
        message: str,
        result_path: Optional[Path] = None,
        metrics: Optional[Dict[str, Any]] = None,
        delta_ms: Optional[int] = None,
        reference_source: Optional[str] = None,
        asr_reused: bool = False,
        error: Optional[str] = None,
    ) -> None:
        metrics = metrics or {}
        self._update_row(
            song_id,
            status="rejected",
            stage="done",
            progress=100,
            message=message[:1000],
            reason=reason,
            error=(error or message)[:4000],
            success_score=metrics.get("success_score"),
            token_coverage=metrics.get("token_coverage"),
            matched_line_ratio=metrics.get("matched_line_ratio"),
            timing_inlier_ratio=metrics.get("timing_inlier_ratio"),
            line_success_rate=metrics.get("line_success_rate"),
            delta_ms=delta_ms,
            reference_source=reference_source,
            asr_reused=1 if asr_reused else 0,
            result_path=str(result_path) if result_path else None,
            finished_at=_now_ms(),
        )

    def _load_full_model_result(
        self, song_id: str
    ) -> tuple[Optional[Dict[str, Any]], Optional[Path]]:
        result_path = self.app.asr.results_dir / f"{song_id}.json"
        if not result_path.is_file():
            return None, None
        try:
            data = json.loads(result_path.read_text(encoding="utf-8"))
        except Exception:  # noqa: BLE001
            return None, None
        if not isinstance(data, dict):
            return None, None
        full = (data.get("models") or {}).get("full") if isinstance(data.get("models"), dict) else None
        if not isinstance(full, dict) or not full.get("words"):
            return None, None
        return full, result_path

    # -- worker loop ------------------------------------------------------

    def _claim_next(self) -> Optional[Dict[str, Any]]:
        with self.app.db.tx() as con:
            row = con.execute(
                "SELECT * FROM auto_align_tasks WHERE status = 'pending' "
                "ORDER BY created_at ASC, rowid ASC LIMIT 1"
            ).fetchone()
            if row is None:
                return None
            task = dict(row)
            now = _now_ms()
            con.execute(
                "UPDATE auto_align_tasks SET status = 'running', stage = 'starting', "
                "progress = 1, message = 'Preparing…', started_at = ?, updated_at = ? "
                "WHERE song_id = ?",
                (now, now, task["song_id"]),
            )
            task.update(
                {
                    "status": "running",
                    "stage": "starting",
                    "progress": 1,
                    "message": "Preparing…",
                    "started_at": now,
                    "updated_at": now,
                }
            )
            return task

    def _process_claimed(self, row: Dict[str, Any]) -> None:
        song_id = str(row.get("song_id"))
        if self._reset_event.is_set():
            return
        mode = _row_mode(row)
        song = self.app.db.get_song(song_id, include_lyrics=True)
        if song is None:
            return
        audio_path = self._song_file(song)
        if audio_path is None:
            self._mark_rejected(
                song_id,
                "audio_missing",
                "Audio file is not available on disk.",
                error="Audio file is not available on disk.",
            )
            return

        # 1. Fetch the original internet lyrics (timed preferred; non-rigid
        # mode can also use plain internet lyrics because it calculates new
        # timestamps for every line).
        self._update_row(
            song_id,
            stage="reference",
            progress=2,
            message="Fetching original internet lyrics…",
        )
        reference_text, reference_source = self._resolve_original_lyrics(song)
        if self._reset_event.is_set():
            return
        if not reference_text:
            analysis = _align_for_mode(
                mode, "", [], reference_source=None
            )
            result_path = self._write_result(
                song_id,
                self._build_result_payload(song, audio_path, analysis, None),
            )
            self._mark_rejected(
                song_id,
                "no_online_lyrics",
                "No original internet lyrics were found for this song.",
                result_path=result_path,
                reference_source=None,
            )
            return

        parsed_reference = parse_reference_lyrics(reference_text)
        if not parsed_reference.get("lines"):
            analysis = _align_for_mode(
                mode, reference_text, [], reference_source=reference_source
            )
            result_path = self._write_result(
                song_id,
                self._build_result_payload(
                    song, audio_path, analysis, reference_source
                ),
            )
            self._mark_rejected(
                song_id,
                "empty_lyrics",
                analysis.get("message") or "Original lyrics contained no usable lines.",
                result_path=result_path,
                reference_source=reference_source,
            )
            return
        if mode == "rigid" and not parsed_reference.get("timed"):
            analysis = rigid_align_original_to_generated(
                reference_text, [], reference_source=reference_source
            )
            result_path = self._write_result(
                song_id,
                self._build_result_payload(
                    song, audio_path, analysis, reference_source
                ),
            )
            self._mark_rejected(
                song_id,
                "plain_lyrics",
                analysis.get("message")
                or "Original internet lyrics are plain text (no timestamps); a rigid Δt cannot be applied.",
                result_path=result_path,
                reference_source=reference_source,
            )
            return

        # 2. Ensure Cohere 2.0 (full) generated word timestamps exist.
        full_model, full_path = self._load_full_model_result(song_id)
        reused = full_model is not None
        if not reused:
            self._update_row(
                song_id,
                stage="queued_asr",
                progress=5,
                message="Queued Cohere 2.0 ASR generation…",
            )
            try:
                self.app.asr.enqueue_song(
                    song_id,
                    language="auto",
                    force=True,
                    reference_provider="auto",
                    models=["full"],
                )
            except AsrError as exc:
                analysis = _align_for_mode(
                    mode, reference_text, [], reference_source=reference_source
                )
                result_path = self._write_result(
                    song_id,
                    self._build_result_payload(
                        song, audio_path, analysis, reference_source
                    ),
                )
                self._mark_rejected(
                    song_id,
                    "asr_error",
                    f"Could not queue Cohere 2.0 ASR: {exc.message}",
                    result_path=result_path,
                    reference_source=reference_source,
                    error=exc.message,
                )
                return

            last_sig: Optional[tuple] = None
            while not self._stop.is_set() and not self._reset_event.is_set():
                asr_row = self.app.db.fetchone(
                    "SELECT * FROM asr_tasks WHERE song_id = ?", (song_id,)
                )
                if asr_row is None:
                    self._mark_rejected(
                        song_id,
                        "asr_error",
                        "Cohere 2.0 ASR task disappeared.",
                        reference_source=reference_source,
                    )
                    return
                status = str(asr_row.get("status") or "")
                if status in ("pending", "running"):
                    asr_progress = int(asr_row.get("progress") or 0)
                    mapped_progress = min(86, 5 + int(round(asr_progress * 0.81)))
                    stage = str(asr_row.get("stage") or ("queued_asr" if status == "pending" else "asr"))
                    base_msg = str(asr_row.get("message") or "")
                    if status == "pending":
                        message = "Cohere 2.0 ASR queued…"
                    else:
                        message = f"Cohere 2.0 ASR · {base_msg}" if base_msg else "Cohere 2.0 ASR running…"
                    sig = (status, stage, mapped_progress, message)
                    if sig != last_sig:
                        last_sig = sig
                        fields: Dict[str, Any] = {
                            "stage": stage,
                            "progress": mapped_progress,
                            "message": message,
                        }
                        if status == "pending":
                            fields["progress"] = 5
                        self._update_row(song_id, **fields)
                    self._reset_event.wait(0.5)
                    continue
                if status == "done":
                    break
                err = str(asr_row.get("error") or asr_row.get("message") or "ASR failed")
                self._mark_rejected(
                    song_id,
                    "asr_error",
                    f"Cohere 2.0 ASR failed: {err}",
                    reference_source=reference_source,
                    error=err,
                )
                return
            if self._stop.is_set() or self._reset_event.is_set():
                return

            full_model, full_path = self._load_full_model_result(song_id)
            if full_model is None:
                self._mark_rejected(
                    song_id,
                    "asr_error",
                    "Cohere 2.0 ASR finished but no full-model words were found.",
                    reference_source=reference_source,
                )
                return

        if self._reset_event.is_set():
            return
        # 3. Align original lyrics to generated timestamps.
        words = list((full_model or {}).get("words") or [])
        if mode == "nonrigid":
            self._update_row(
                song_id,
                stage="aligning",
                progress=92,
                message="Aligning original lyrics per line to Cohere 2.0 first-word timings…",
            )
        else:
            self._update_row(
                song_id,
                stage="aligning",
                progress=92,
                message="Rigidly aligning original lyrics with a single Δt…",
            )
        analysis = _align_for_mode(
            mode,
            reference_text,
            words,
            reference_source=reference_source,
            duration_ms=int(song.get("duration_ms") or 0),
        )
        result_payload = self._build_result_payload(
            song,
            audio_path,
            analysis,
            reference_source,
            full_model=full_model,
            reused=reused,
        )
        if self._reset_event.is_set():
            return
        result_path = self._write_result(song_id, result_payload)
        if self._reset_event.is_set():
            try:
                result_path.unlink(missing_ok=True)
            except OSError:
                pass
            return
        metrics = analysis.get("metrics") or {}
        delta_ms = analysis.get("delta_ms") if mode == "rigid" else None

        if analysis.get("approved"):
            if mode == "nonrigid":
                output_lrc = str(
                    analysis.get("calculated_lrc")
                    or analysis.get("shifted_lrc")
                    or ""
                )
            else:
                output_lrc = str(analysis.get("shifted_lrc") or "")
            self.app.db.update_song(
                song_id,
                lyrics=output_lrc,
                lyrics_source="auto-align",
                lyrics_edited=0,
                lyrics_offset_ms=0,
            )
            self._update_row(
                song_id,
                status="approved",
                stage="done",
                progress=100,
                message=str(analysis.get("message") or "Auto-approved")[:1000],
                reason=None,
                error=None,
                success_score=metrics.get("success_score"),
                token_coverage=metrics.get("token_coverage"),
                matched_line_ratio=metrics.get("matched_line_ratio"),
                timing_inlier_ratio=metrics.get("timing_inlier_ratio"),
                line_success_rate=metrics.get("line_success_rate"),
                delta_ms=delta_ms,
                reference_source=reference_source,
                asr_reused=1 if reused else 0,
                result_path=str(result_path),
                finished_at=_now_ms(),
            )
            return

        self._mark_rejected(
            song_id,
            str(analysis.get("reason") or "low_success"),
            str(analysis.get("message") or "Needs review"),
            result_path=result_path,
            metrics=metrics,
            delta_ms=delta_ms,
            reference_source=reference_source,
            asr_reused=reused,
        )

    def approve_task(
        self, song_id: str, delta_ms: Optional[int] = None
    ) -> Dict[str, Any]:
        row = self.app.db.fetchone(
            "SELECT * FROM auto_align_tasks WHERE song_id = ?", (song_id,)
        )
        if row is None:
            raise AutoAlignError(404, "Auto-align task not found.", "NOT_FOUND")
        result_path_raw = row.get("result_path")
        result_path = Path(result_path_raw) if result_path_raw else self._result_file(song_id)
        if not result_path.is_file():
            raise AutoAlignError(
                409, "No alignment result exists to approve.", "NO_RESULT"
            )
        try:
            result = json.loads(result_path.read_text(encoding="utf-8"))
        except Exception as exc:  # noqa: BLE001
            raise AutoAlignError(409, f"Could not read result: {exc}", "BAD_RESULT") from None

        mode = _row_mode(row)
        try:
            result_mode = normalize_align_mode(result.get("mode") or mode)
        except ValueError:
            result_mode = mode

        if result_mode == "nonrigid":
            return self._approve_nonrigid_task(
                song_id, row, result, result_path
            )

        original_text = str(result.get("original_lyrics") or "")
        parsed = parse_reference_lyrics(original_text)
        if not parsed.get("timed") or not parsed.get("lines"):
            raise AutoAlignError(
                409,
                "Original lyrics have no timestamps; cannot approve a rigid Δt.",
                "NO_TIMED_LYRICS",
            )
        if delta_ms is not None:
            try:
                chosen_delta = int(delta_ms)
            except (TypeError, ValueError):
                raise AutoAlignError(400, "Invalid delta_ms.", "BAD_REQUEST") from None
            chosen_delta = max(-3600000, min(3600000, chosen_delta))
        else:
            raw_delta = result.get("delta_ms")
            if raw_delta is None:
                raise AutoAlignError(
                    409, "No delta t is available for this song.", "NO_DELTA"
                )
            chosen_delta = int(raw_delta)

        shifted_lines: List[Dict[str, Any]] = []
        shifted_times: List[int] = []
        prev = -10
        for item in parsed.get("lines") or []:
            text = str(item.get("text") or "").strip()
            if not text:
                continue
            base = int(item.get("time_ms") or 0)
            candidate = int(round((base + chosen_delta) / 10.0)) * 10
            candidate = max(0, candidate)
            if candidate <= prev:
                candidate = prev + 10
            prev = candidate
            shifted_times.append(candidate)
            shifted_lines.append({"time_ms": candidate, "text": text})
        shifted_lrc = format_lrc(shifted_lines)
        result["approved"] = True
        result["reason"] = None
        result["approved_manually"] = True
        result["rejected_manually"] = False
        result["manual_delta_ms"] = chosen_delta
        result["delta_ms"] = chosen_delta
        result["shifted_lrc"] = shifted_lrc
        result["mode"] = "rigid"
        result["alignment_mode"] = "rigid"
        result["message"] = f"Manually approved · Δt {chosen_delta:+d} ms"
        if isinstance(result.get("lines"), list):
            for idx, line in enumerate(result["lines"]):
                if idx < len(shifted_times):
                    line["shifted_time_ms"] = shifted_times[idx]
                else:
                    line["shifted_time_ms"] = None
        result_path.write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
        self.app.db.update_song(
            song_id,
            lyrics=shifted_lrc,
            lyrics_source="auto-align",
            lyrics_edited=0,
            lyrics_offset_ms=0,
        )
        self._update_row(
            song_id,
            status="approved",
            stage="done",
            progress=100,
            message=result["message"][:1000],
            reason=None,
            error=None,
            delta_ms=chosen_delta,
            result_path=str(result_path),
            finished_at=_now_ms(),
        )
        return self.get_task_detail(song_id)

    def _approve_nonrigid_task(
        self,
        song_id: str,
        row: Dict[str, Any],
        result: Dict[str, Any],
        result_path: Path,
    ) -> Dict[str, Any]:
        """Apply the per-line calculated timings to the original lyric text."""
        calculated_lrc = str(
            result.get("calculated_lrc") or result.get("shifted_lrc") or ""
        ).strip()
        if not calculated_lrc:
            built_lines: List[Dict[str, Any]] = []
            for item in result.get("lines") or []:
                if not isinstance(item, dict):
                    continue
                text = str(item.get("text") or "").strip()
                if not text:
                    continue
                raw_time = item.get("calculated_time_ms")
                if raw_time is None:
                    raw_time = item.get("shifted_time_ms")
                if raw_time is None:
                    continue
                built_lines.append(
                    {"time_ms": int(raw_time), "text": text}
                )
            if built_lines:
                calculated_lrc = format_lrc(built_lines)
        if not calculated_lrc:
            raise AutoAlignError(
                409,
                "No calculated per-line timings exist for this song.",
                "NO_CALCULATED_LRC",
            )
        result["mode"] = "nonrigid"
        result["alignment_mode"] = "nonrigid"
        result["approved"] = True
        result["reason"] = None
        result["approved_manually"] = True
        result["rejected_manually"] = False
        result["manual_delta_ms"] = None
        result["delta_ms"] = None
        result["calculated_lrc"] = calculated_lrc
        result["shifted_lrc"] = calculated_lrc
        result["message"] = "Manually approved · per-line calculated timings"
        result_path.write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
        self.app.db.update_song(
            song_id,
            lyrics=calculated_lrc,
            lyrics_source="auto-align",
            lyrics_edited=0,
            lyrics_offset_ms=0,
        )
        self._update_row(
            song_id,
            status="approved",
            stage="done",
            progress=100,
            message=result["message"][:1000],
            reason=None,
            error=None,
            delta_ms=None,
            result_path=str(result_path),
            finished_at=_now_ms(),
        )
        return self.get_task_detail(song_id)

    def reject_task(
        self, song_id: str, reason: Optional[str] = None
    ) -> Dict[str, Any]:
        row = self.app.db.fetchone(
            "SELECT * FROM auto_align_tasks WHERE song_id = ?", (song_id,)
        )
        if row is None:
            raise AutoAlignError(404, "Auto-align task not found.", "NOT_FOUND")
        reason_code = str(reason or "manual_reject").strip() or "manual_reject"
        message = "Manually marked for review."
        self._update_row(
            song_id,
            status="rejected",
            stage="done",
            progress=100,
            message=message,
            reason=reason_code[:120],
            error=message,
            finished_at=_now_ms(),
        )
        result_path_raw = row.get("result_path")
        if result_path_raw and Path(result_path_raw).is_file():
            try:
                result = json.loads(Path(result_path_raw).read_text(encoding="utf-8"))
                if isinstance(result, dict):
                    result["approved"] = False
                    result["reason"] = reason_code[:120]
                    result["approved_manually"] = False
                    result["rejected_manually"] = True
                    result["message"] = message
                    Path(result_path_raw).write_text(
                        json.dumps(result, ensure_ascii=False), encoding="utf-8"
                    )
            except Exception:  # noqa: BLE001
                pass
        return self.get_task_detail(song_id)

    def prepare_reset(self) -> None:
        """Pause claiming and stop the in-flight auto-align task."""
        self._set_paused(True)
        self._reset_event.set()
        with self._busy_cond:
            self._busy_cond.notify_all()
            self._busy_cond.wait_for(lambda: not self._busy, timeout=8.0)

    def finish_reset(self) -> None:
        self._reset_event.clear()
        self._set_paused(False)
        self._last_activity = time.monotonic() if hasattr(self, "_last_activity") else 0.0

    def shutdown(self) -> None:
        self._stop.set()
        self._reset_event.set()
        try:
            self.app.db.execute(
                "UPDATE auto_align_tasks SET status = 'pending', stage = 'queued', "
                "progress = 0, message = 'Queued (server restart)', started_at = NULL, "
                "updated_at = ? WHERE status = 'running'",
                (_now_ms(),),
            )
        except Exception:  # noqa: BLE001
            pass

    def _loop(self) -> None:
        while not self._stop.is_set():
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
                song_id = str(row.get("song_id"))
                if self._reset_event.is_set():
                    pass
                elif self._stop.is_set():
                    self._update_row(
                        song_id,
                        status="pending",
                        stage="queued",
                        progress=0,
                        message="Queued (server restart)",
                        started_at=None,
                    )
                else:
                    self._mark_rejected(
                        song_id,
                        "internal_error",
                        f"Internal auto-align error: {exc}",
                        error=str(exc),
                    )
            finally:
                with self._busy_cond:
                    self._busy = False
                    self._busy_cond.notify_all()
