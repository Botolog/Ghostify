"""Background collector that tries to fetch LRCLIB lyrics for lyricless songs.

Scans songs whose ``lyrics`` is empty/NULL, then works through them with a few
worker threads.  All network calls still go through the process-wide LRCLIB
rate limiter (40 requests/minute total), so the workers wait in that queue.
The job is resumable by starting it again: songs that already have lyrics are
skipped and only lyricless ones are retried.
"""

from __future__ import annotations

import os
import threading
import time
from typing import Any, Dict, List, Optional


def _now_ms() -> int:
    return int(time.time() * 1000)


class LyricsCollector:
    def __init__(self, app: Any) -> None:
        self.app = app
        self._lock = threading.RLock()
        self._cond = threading.Condition(self._lock)
        self._running = False
        self._paused = False
        self._cancel = False
        self._downloaded_only = False
        self._rows: List[Dict[str, Any]] = []
        self._next_index = 0
        self._total = 0
        self._processed = 0
        self._found = 0
        self._not_found = 0
        self._errors = 0
        self._skipped = 0
        self._started_at: Optional[int] = None
        self._finished_at: Optional[int] = None
        self._last_title = ""
        self._active: Dict[int, int] = {}
        self._job_thread: Optional[threading.Thread] = None
        self._workers: List[threading.Thread] = []

    # -- public controls --------------------------------------------------

    def start(
        self,
        downloaded_only: bool = False,
    ) -> Dict[str, Any]:
        with self._cond:
            if self._running:
                return self._status_locked()
            self._cancel = False
            self._paused = False
            self._downloaded_only = bool(downloaded_only)
            where = "WHERE lyrics IS NULL OR TRIM(lyrics) = ''"
            if self._downloaded_only:
                where += (
                    " AND status = 'DOWNLOADED' AND file_path IS NOT NULL "
                    "AND TRIM(file_path) != ''"
                )
            try:
                rows = self.app.db.fetchall(
                    "SELECT id, title, artists, album, duration_ms FROM songs "
                    f"{where} ORDER BY playlist_id, position, id"
                )
            except Exception:  # noqa: BLE001
                rows = []
            self._rows = [dict(row) for row in rows]
            self._total = len(self._rows)
            self._next_index = 0
            self._processed = 0
            self._found = 0
            self._not_found = 0
            self._errors = 0
            self._skipped = 0
            self._last_title = ""
            self._active = {}
            self._started_at = _now_ms()
            self._finished_at = None
            if self._total == 0:
                self._running = False
                self._finished_at = _now_ms()
                self._cond.notify_all()
                return self._status_locked()
            self._running = True
            self._job_thread = threading.Thread(
                target=self._run_job,
                name="ghostify-lyrics-collector",
                daemon=True,
            )
            self._job_thread.start()
            return self._status_locked()

    def pause(self) -> Dict[str, Any]:
        with self._cond:
            if self._running:
                self._paused = True
                self._cond.notify_all()
            return self._status_locked()

    def resume(self) -> Dict[str, Any]:
        with self._cond:
            if self._running:
                self._paused = False
                self._cond.notify_all()
            return self._status_locked()

    def cancel(self) -> Dict[str, Any]:
        with self._cond:
            if self._running:
                self._cancel = True
                self._paused = False
                self._cond.notify_all()
            return self._status_locked()

    def status(self) -> Dict[str, Any]:
        with self._cond:
            return self._status_locked()

    def shutdown(self) -> None:
        with self._cond:
            self._cancel = True
            self._paused = False
            self._cond.notify_all()
        thread = self._job_thread
        if thread is not None and thread.is_alive():
            thread.join(timeout=1.0)

    # -- internals --------------------------------------------------------

    def _lyricless_count(self) -> Optional[int]:
        try:
            row = self.app.db.fetchone(
                "SELECT COUNT(*) AS count FROM songs "
                "WHERE lyrics IS NULL OR TRIM(lyrics) = ''"
            )
            return int(row.get("count") or 0) if row else None
        except Exception:  # noqa: BLE001
            return None

    def _status_locked(self) -> Dict[str, Any]:
        processed = int(self._processed)
        total = int(self._total)
        remaining = max(0, total - processed)
        percent = int(round((processed / total) * 100.0)) if total else (100 if self._finished_at else 0)
        active_titles: List[str] = []
        for idx in self._active.values():
            if 0 <= idx < len(self._rows):
                active_titles.append(str(self._rows[idx].get("title") or ""))
        return {
            "running": bool(self._running),
            "paused": bool(self._paused),
            "cancelled": bool(self._cancel),
            "downloaded_only": bool(self._downloaded_only),
            "total": total,
            "processed": processed,
            "found": int(self._found),
            "not_found": int(self._not_found),
            "errors": int(self._errors),
            "skipped": int(self._skipped),
            "remaining": remaining,
            "percent": max(0, min(100, percent)),
            "active_titles": active_titles,
            "last_title": self._last_title,
            "started_at": self._started_at,
            "finished_at": self._finished_at,
            "lyricless_songs": self._lyricless_count(),
            "updated_at": _now_ms(),
        }

    def _run_job(self) -> None:
        try:
            try:
                configured = int(os.environ.get("GHOSTIFY_LYRICS_COLLECT_WORKERS", "6"))
            except (TypeError, ValueError):
                configured = 6
            workers_count = max(1, min(configured, max(1, self._total)))
            workers = [
                threading.Thread(
                    target=self._worker,
                    args=(worker_id,),
                    name=f"ghostify-lyrics-collector-{worker_id + 1}",
                    daemon=True,
                )
                for worker_id in range(workers_count)
            ]
            with self._cond:
                self._workers = workers
            for worker in workers:
                worker.start()
            for worker in workers:
                worker.join()
        finally:
            with self._cond:
                self._running = False
                self._paused = False
                self._finished_at = _now_ms()
                self._workers = []
                self._active = {}
                self._cond.notify_all()

    def _worker(self, worker_id: int) -> None:
        while True:
            with self._cond:
                while self._paused and not self._cancel:
                    self._cond.wait(timeout=0.5)
                if self._cancel or self._next_index >= self._total:
                    return
                idx = self._next_index
                self._next_index += 1
                song = self._rows[idx]
                self._active[worker_id] = idx
            outcome = self._collect_one(song)
            title = str(song.get("title") or "")
            with self._cond:
                self._active.pop(worker_id, None)
                self._processed += 1
                if outcome == "found":
                    self._found += 1
                elif outcome == "not_found":
                    self._not_found += 1
                elif outcome == "skipped":
                    self._skipped += 1
                else:
                    self._errors += 1
                self._last_title = title
                self._cond.notify_all()

    def _collect_one(self, song: Dict[str, Any]) -> str:
        song_id = str(song.get("id") or "")
        if not song_id:
            return "skipped"
        # Skip if lyrics appeared while this job was running.
        try:
            current = self.app.db.fetchone(
                "SELECT lyrics FROM songs WHERE id = ?", (song_id,)
            )
        except Exception:  # noqa: BLE001
            return "error"
        if current is None:
            return "skipped"
        if str(current.get("lyrics") or "").strip():
            return "skipped"
        title = str(song.get("title") or "").strip()
        if not title:
            return "not_found"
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
        except Exception:  # noqa: BLE001 - network/provider error: count and continue
            return "error"
        if not resolved:
            return "not_found"
        text = str(resolved[0] or "").strip()
        source = str(resolved[1] or "lrclib")
        if not text:
            return "not_found"
        try:
            updated = self.app.db.execute(
                "UPDATE songs SET lyrics = ?, lyrics_source = ?, lyrics_edited = 0, "
                "lyrics_offset_ms = 0 "
                "WHERE id = ? AND (lyrics IS NULL OR TRIM(lyrics) = '')",
                (text, source[:40], song_id),
            )
        except Exception:  # noqa: BLE001
            return "error"
        return "found" if updated else "skipped"
