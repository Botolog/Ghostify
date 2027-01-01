#!/usr/bin/env python3
"""Ghostify web backend.

This module is a thin local-web adapter around the *existing* Android app
Python backend (``app/app/src/main/python/ghostify_dl.py``).  It imports
``ghostify_dl`` directly from the repository and reuses its metadata fetch,
track download, lyrics and diagnostics functions instead of reimplementing
them.

On top of that it adds what a desktop browser needs:
  * SQLite library storage (playlists / songs / lyrics / settings)
  * a small background download queue with progress reporting
  * playlist re-sync diffing (mirrors the Android ``SyncUseCase`` rules)
"""

from __future__ import annotations

import json
import os
import re
import shutil
import sqlite3
import sys
import threading
import time
import uuid
from collections import deque
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional
from urllib.parse import parse_qs, urlparse

# ---------------------------------------------------------------------------
# Wire up the existing app Python packages, exactly like the app test suite:
# vendored packages must win over site-packages, and ghostify_dl lives in
# app/app/src/main/python.
# ---------------------------------------------------------------------------

WEBUI_DIR = Path(__file__).resolve().parent
REPO_ROOT = WEBUI_DIR.parent
APP_DIR = REPO_ROOT / "app" / "app"

_VENDORED_DIRS = [
    APP_DIR / "python-spotdl",
    APP_DIR / "python-spotapi",
    APP_DIR / "python-spotipyfree",
    APP_DIR / "python-rapidfuzz",
]
for _dir in _VENDORED_DIRS:
    if _dir.is_dir():
        _s = str(_dir)
        if _s in sys.path:
            sys.path.remove(_s)
        sys.path.insert(0, _s)

_SRC_PYTHON_DIR = APP_DIR / "src" / "main" / "python"
if _SRC_PYTHON_DIR.is_dir():
    _s = str(_SRC_PYTHON_DIR)
    if _s in sys.path:
        sys.path.remove(_s)
    sys.path.insert(0, _s)

import ghostify_dl  # noqa: E402  (path setup must run first)
from lyrics import LyricsResolver  # noqa: E402
from rigid_aligner import RigidAligner, RigidAlignerError  # noqa: E402
from nonrigid_aligner import NonRigidAligner, NonRigidAlignerError  # noqa: E402
from asr_manager import AsrError, AsrManager  # noqa: E402
from auto_align_manager import AutoAlignError, AutoAlignManager  # noqa: E402
from lyrics_collector import LyricsCollector  # noqa: E402

# ---------------------------------------------------------------------------
# Error type used by the HTTP layer.
# ---------------------------------------------------------------------------


class APIError(Exception):
    """An error that maps cleanly to a JSON HTTP response."""

    def __init__(
        self,
        status: int,
        message: str,
        code: str = "ERROR",
        extra: Optional[Dict[str, Any]] = None,
    ) -> None:
        super().__init__(message)
        self.status = status
        self.message = message
        self.code = code
        self.extra = extra or {}

    def to_dict(self) -> Dict[str, Any]:
        payload = {"error": self.message, "code": self.code}
        payload.update(self.extra)
        return payload


def _now_ms() -> int:
    return int(time.time() * 1000)


def _new_id() -> str:
    return str(uuid.uuid4())


_DEFAULT_TEMPLATE = ghostify_dl.DEFAULT_TEMPLATE
_ALLOWED_BITRATES = tuple(int(b) for b in ghostify_dl.ALLOWED_BITRATES)
_MAX_CONCURRENCY = 8

_DEFAULT_SETTINGS: Dict[str, Any] = {
    "default_bitrate": "320",
    "concurrent_downloads": 3,
    "auto_download_on_add": False,
    "auto_fetch_lyrics": False,
    "hide_failed_songs": False,
    "loop_playlists": True,
    "yt_dlp_args": "",
}

_LYRICS_PROVIDERS = (
    "auto",
    "lrclib",
)


# ---------------------------------------------------------------------------
# SQLite library
# ---------------------------------------------------------------------------

_SCHEMA = """
CREATE TABLE IF NOT EXISTS playlists (
    id TEXT PRIMARY KEY,
    spotify_id TEXT NOT NULL,
    origin TEXT NOT NULL DEFAULT 'SPOTIFY',
    name TEXT NOT NULL DEFAULT '',
    owner TEXT NOT NULL DEFAULT '',
    cover_url TEXT,
    description TEXT,
    track_count INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL,
    last_synced_at INTEGER
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_playlists_origin_spotify
    ON playlists(origin, spotify_id);

CREATE TABLE IF NOT EXISTS songs (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    spotify_id TEXT NOT NULL,
    title TEXT NOT NULL DEFAULT '',
    artists TEXT NOT NULL DEFAULT '',
    album TEXT DEFAULT '',
    duration_ms INTEGER NOT NULL DEFAULT 0,
    cover_url TEXT,
    yt_id TEXT,
    file_path TEXT,
    lyrics TEXT,
    lyrics_source TEXT,
    lyrics_edited INTEGER NOT NULL DEFAULT 0,
    lyrics_offset_ms INTEGER NOT NULL DEFAULT 0,
    metadata_edited INTEGER NOT NULL DEFAULT 0,
    yt_url TEXT,
    yt_name TEXT,
    yt_channel TEXT,
    bitrate INTEGER,
    file_size INTEGER,
    downloaded_at INTEGER,
    error TEXT,
    status TEXT NOT NULL DEFAULT 'PENDING',
    position INTEGER NOT NULL DEFAULT 0,
    added_at INTEGER NOT NULL,
    UNIQUE(playlist_id, spotify_id)
);

CREATE INDEX IF NOT EXISTS idx_songs_playlist_position
    ON songs(playlist_id, position);
CREATE INDEX IF NOT EXISTS idx_songs_playlist_status
    ON songs(playlist_id, status);

CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS asr_tasks (
    song_id TEXT PRIMARY KEY REFERENCES songs(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'pending',
    stage TEXT NOT NULL DEFAULT '',
    progress INTEGER NOT NULL DEFAULT 0,
    message TEXT,
    params TEXT,
    result_path TEXT,
    reference_source TEXT,
    error TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_asr_tasks_status
    ON asr_tasks(status);

CREATE TABLE IF NOT EXISTS auto_align_tasks (
    song_id TEXT PRIMARY KEY REFERENCES songs(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'pending',
    stage TEXT NOT NULL DEFAULT '',
    progress INTEGER NOT NULL DEFAULT 0,
    message TEXT,
    params TEXT,
    reason TEXT,
    error TEXT,
    success_score REAL,
    token_coverage REAL,
    matched_line_ratio REAL,
    timing_inlier_ratio REAL,
    line_success_rate REAL,
    delta_ms INTEGER,
    reference_source TEXT,
    asr_reused INTEGER NOT NULL DEFAULT 0,
    result_path TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_auto_align_tasks_status
    ON auto_align_tasks(status);
"""

_SONG_META_COLUMNS = (
    "id, playlist_id, spotify_id, title, artists, album, duration_ms, "
    "cover_url, yt_id, file_path, lyrics_source, lyrics_edited, "
    "lyrics_offset_ms, metadata_edited, yt_url, yt_name, yt_channel, "
    "bitrate, file_size, downloaded_at, error, status, position, added_at, "
    "(lyrics IS NOT NULL AND TRIM(lyrics) != '') AS has_lyrics"
)

_SONG_UPDATE_FIELDS = {
    "title",
    "artists",
    "album",
    "duration_ms",
    "cover_url",
    "yt_id",
    "file_path",
    "lyrics",
    "lyrics_source",
    "lyrics_edited",
    "lyrics_offset_ms",
    "metadata_edited",
    "yt_url",
    "yt_name",
    "yt_channel",
    "bitrate",
    "file_size",
    "downloaded_at",
    "error",
    "status",
    "position",
}


class Database:
    """Small sqlite3 wrapper: one short-lived connection per operation."""

    def __init__(self, path: Path) -> None:
        self.path = str(path)
        self._init_schema()

    def _connect(self) -> sqlite3.Connection:
        con = sqlite3.connect(self.path, timeout=30)
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA foreign_keys = ON")
        return con

    def _init_schema(self) -> None:
        con = self._connect()
        try:
            con.executescript(_SCHEMA)
            con.commit()
        finally:
            con.close()

    @contextmanager
    def tx(self):
        con = self._connect()
        try:
            yield con
            con.commit()
        except Exception:
            con.rollback()
            raise
        finally:
            con.close()

    def fetchall(self, sql: str, params: Iterable[Any] = ()) -> List[Dict[str, Any]]:
        con = self._connect()
        try:
            return [dict(row) for row in con.execute(sql, tuple(params)).fetchall()]
        finally:
            con.close()

    def fetchone(self, sql: str, params: Iterable[Any] = ()) -> Optional[Dict[str, Any]]:
        con = self._connect()
        try:
            row = con.execute(sql, tuple(params)).fetchone()
            return dict(row) if row is not None else None
        finally:
            con.close()

    def execute(self, sql: str, params: Iterable[Any] = ()) -> int:
        con = self._connect()
        try:
            cur = con.execute(sql, tuple(params))
            con.commit()
            return cur.rowcount
        finally:
            con.close()

    # -- settings ---------------------------------------------------------

    def get_setting_raw(self, key: str) -> Optional[str]:
        row = self.fetchone("SELECT value FROM settings WHERE key = ?", (key,))
        return None if row is None else row["value"]

    def set_setting_raw(self, key: str, value: str) -> None:
        self.execute(
            "INSERT INTO settings(key, value) VALUES(?, ?) "
            "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            (key, value),
        )

    # -- playlists --------------------------------------------------------

    def list_playlists(self) -> List[Dict[str, Any]]:
        return self.fetchall(
            """
            SELECT p.*,
                (SELECT COUNT(*) FROM songs s WHERE s.playlist_id = p.id) AS song_count,
                (SELECT COUNT(*) FROM songs s
                    WHERE s.playlist_id = p.id AND s.status = 'DOWNLOADED') AS downloaded_count,
                (SELECT COUNT(*) FROM songs s
                    WHERE s.playlist_id = p.id AND s.status IN
                        ('PENDING', 'QUEUED', 'DOWNLOADING')) AS pending_count,
                (SELECT COUNT(*) FROM songs s
                    WHERE s.playlist_id = p.id AND s.status = 'FAILED') AS failed_count,
                (SELECT COALESCE(SUM(s.duration_ms), 0) FROM songs s
                    WHERE s.playlist_id = p.id) AS total_duration_ms,
                (SELECT COALESCE(SUM(s.file_size), 0) FROM songs s
                    WHERE s.playlist_id = p.id AND s.status = 'DOWNLOADED') AS total_file_size_bytes
            FROM playlists p
            ORDER BY p.created_at DESC
            """
        )

    def get_playlist(self, playlist_id: str) -> Optional[Dict[str, Any]]:
        return self.fetchone("SELECT * FROM playlists WHERE id = ?", (playlist_id,))

    def get_playlist_by_remote(self, origin: str, spotify_id: str) -> Optional[Dict[str, Any]]:
        return self.fetchone(
            "SELECT * FROM playlists WHERE origin = ? AND spotify_id = ?",
            (origin, spotify_id),
        )

    def create_playlist_with_tracks(
        self,
        origin: str,
        spotify_id: str,
        metadata: Dict[str, Any],
        tracks: List[Dict[str, Any]],
    ) -> str:
        playlist_id = _new_id()
        now = _now_ms()
        with self.tx() as con:
            con.execute(
                """
                INSERT INTO playlists
                    (id, spotify_id, origin, name, owner, cover_url, description,
                     track_count, created_at, last_synced_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    playlist_id,
                    spotify_id,
                    origin,
                    metadata.get("name") or "Untitled playlist",
                    metadata.get("owner") or "",
                    metadata.get("cover_url"),
                    metadata.get("description"),
                    len(tracks),
                    now,
                    now,
                ),
            )
            for position, track in enumerate(tracks):
                con.execute(
                    """
                    INSERT INTO songs
                        (id, playlist_id, spotify_id, title, artists, album,
                         duration_ms, cover_url, yt_id, status, position, added_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)
                    """,
                    (
                        _new_id(),
                        playlist_id,
                        track.get("spotify_id") or "",
                        track.get("title") or "",
                        track.get("artists") or "",
                        track.get("album") or "",
                        int(track.get("duration_ms") or 0),
                        track.get("cover_url"),
                        track.get("yt_id"),
                        position,
                        now,
                    ),
                )
        return playlist_id

    def update_playlist(self, playlist_id: str, **fields: Any) -> None:
        if not fields:
            return
        allowed = {"name", "owner", "cover_url", "description", "track_count", "last_synced_at"}
        sets = []
        vals: List[Any] = []
        for key, value in fields.items():
            if key in allowed:
                sets.append(f"{key} = ?")
                vals.append(value)
        if not sets:
            return
        vals.append(playlist_id)
        self.execute(f"UPDATE playlists SET {', '.join(sets)} WHERE id = ?", vals)

    def delete_playlist_row(self, playlist_id: str) -> None:
        self.execute("DELETE FROM playlists WHERE id = ?", (playlist_id,))

    # -- songs ------------------------------------------------------------

    def songs_for(self, playlist_id: str, include_lyrics: bool = False) -> List[Dict[str, Any]]:
        cols = "*" if include_lyrics else _SONG_META_COLUMNS
        return self.fetchall(
            f"SELECT {cols} FROM songs WHERE playlist_id = ? "
            "ORDER BY position ASC, added_at ASC",
            (playlist_id,),
        )

    def get_song(self, song_id: str, include_lyrics: bool = True) -> Optional[Dict[str, Any]]:
        cols = "*" if include_lyrics else _SONG_META_COLUMNS
        return self.fetchone(f"SELECT {cols} FROM songs WHERE id = ?", (song_id,))

    def get_song_by_remote(self, playlist_id: str, spotify_id: str) -> Optional[Dict[str, Any]]:
        return self.fetchone(
            "SELECT * FROM songs WHERE playlist_id = ? AND spotify_id = ?",
            (playlist_id, spotify_id),
        )

    def update_song(self, song_id: str, **fields: Any) -> int:
        sets = []
        vals: List[Any] = []
        for key, value in fields.items():
            if key in _SONG_UPDATE_FIELDS:
                sets.append(f"{key} = ?")
                vals.append(value)
        if not sets:
            return 0
        vals.append(song_id)
        return self.execute(f"UPDATE songs SET {', '.join(sets)} WHERE id = ?", vals)

    def insert_song(self, playlist_id: str, track: Dict[str, Any], position: int, added_at: int) -> str:
        song_id = _new_id()
        self.execute(
            """
            INSERT INTO songs
                (id, playlist_id, spotify_id, title, artists, album,
                 duration_ms, cover_url, yt_id, status, position, added_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)
            """,
            (
                song_id,
                playlist_id,
                track.get("spotify_id") or "",
                track.get("title") or "",
                track.get("artists") or "",
                track.get("album") or "",
                int(track.get("duration_ms") or 0),
                track.get("cover_url"),
                track.get("yt_id"),
                position,
                added_at,
            ),
        )
        return song_id

    def delete_song_row(self, song_id: str) -> None:
        self.execute("DELETE FROM songs WHERE id = ?", (song_id,))

    def update_positions(self, playlist_id: str, ordered_song_ids: List[str]) -> None:
        with self.tx() as con:
            for position, song_id in enumerate(ordered_song_ids):
                con.execute(
                    "UPDATE songs SET position = ? WHERE id = ? AND playlist_id = ?",
                    (position, song_id, playlist_id),
                )

    def recover_in_flight(self) -> List[Dict[str, Any]]:
        """Reset QUEUED/DOWNLOADING rows left over from a previous process."""
        rows = self.fetchall(
            "SELECT id, file_path FROM songs WHERE status IN ('QUEUED', 'DOWNLOADING')"
        )
        if rows:
            self.execute(
                "UPDATE songs SET status = 'PENDING', error = NULL "
                "WHERE status IN ('QUEUED', 'DOWNLOADING')"
            )
        return rows

    def reconcile_missing_files(self) -> int:
        """Reset DOWNLOADED rows whose file no longer exists to PENDING."""
        rows = self.fetchall(
            "SELECT id, file_path FROM songs WHERE status = 'DOWNLOADED' AND file_path IS NOT NULL"
        )
        changed = 0
        for row in rows:
            path = row.get("file_path")
            if path and not Path(path).is_file():
                self.update_song(row["id"], status="PENDING", file_path=None, error=None)
                changed += 1
        return changed


# ---------------------------------------------------------------------------
# Download queue
# ---------------------------------------------------------------------------


class DownloadManager:
    """Background download queue built on ghostify_dl.make_downloader/download."""

    def __init__(self, app: "GhostifyWebApp", concurrency: int) -> None:
        self.app = app
        self._concurrency = max(1, min(_MAX_CONCURRENCY, int(concurrency or 1)))
        self._lock = threading.RLock()
        self._cond = threading.Condition(self._lock)
        self._pending: deque[str] = deque()
        self._active: set[str] = set()
        self._tasks: Dict[str, Dict[str, Any]] = {}
        self._workers: List[threading.Thread] = []
        self._paused = False
        self._shutdown = False
        self._started = False

    # -- lifecycle --------------------------------------------------------

    def start(self) -> None:
        with self._cond:
            self._started = True
            self._ensure_workers_locked()
            self._cond.notify_all()

    def shutdown(self) -> None:
        with self._cond:
            self._shutdown = True
            self._cond.notify_all()

    def set_concurrency(self, concurrency: int) -> None:
        with self._cond:
            self._concurrency = max(1, min(_MAX_CONCURRENCY, int(concurrency or 1)))
            self._ensure_workers_locked()
            self._cond.notify_all()

    def _ensure_workers_locked(self) -> None:
        self._workers = [w for w in self._workers if w.is_alive()]
        while len(self._workers) < self._concurrency and not self._shutdown:
            worker = threading.Thread(
                target=self._worker_loop,
                name=f"ghostify-dl-{len(self._workers) + 1}",
                daemon=True,
            )
            worker.start()
            self._workers.append(worker)

    # -- task helpers -----------------------------------------------------

    def _task_copy(self, task: Dict[str, Any]) -> Dict[str, Any]:
        return dict(task)

    def get_task(self, song_id: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            task = self._tasks.get(song_id)
            return self._task_copy(task) if task else None

    def _update_task(self, song_id: str, **fields: Any) -> None:
        with self._lock:
            task = self._tasks.get(song_id)
            if task is not None:
                task.update(fields)

    def _finish_task(self, song_id: str, state: str, **fields: Any) -> None:
        with self._cond:
            task = self._tasks.get(song_id)
            if task is not None:
                task.update(state=state, finished_at=_now_ms(), **fields)
            self._active.discard(song_id)
            self._cond.notify_all()

    def snapshot(self) -> Dict[str, Any]:
        now = _now_ms()
        with self._lock:
            # Drop very old finished tasks to keep the payload small.
            stale = [
                sid
                for sid, task in self._tasks.items()
                if task.get("state") in ("done", "failed", "canceled")
                and task.get("finished_at")
                and now - int(task["finished_at"]) > 10 * 60 * 1000
            ]
            for sid in stale:
                self._tasks.pop(sid, None)
            tasks = [self._task_copy(t) for t in self._tasks.values()]
            return {
                "paused": self._paused,
                "concurrency": self._concurrency,
                "active_count": len(self._active),
                "pending_count": len(self._pending),
                "tasks": tasks,
            }

    def has_active_for_playlist(self, playlist_id: str) -> bool:
        with self._lock:
            for song_id in self._active:
                task = self._tasks.get(song_id)
                if task and task.get("playlist_id") == playlist_id:
                    return True
            return False

    def has_active_for_song(self, song_id: str) -> bool:
        with self._lock:
            return song_id in self._active

    def pause(self) -> None:
        with self._cond:
            self._paused = True
            self._cond.notify_all()

    def resume(self) -> None:
        with self._cond:
            self._paused = False
            self._ensure_workers_locked()
            self._cond.notify_all()

    def clear_queued(self) -> int:
        removed: List[str] = []
        with self._cond:
            remaining: deque[str] = deque()
            while self._pending:
                song_id = self._pending.popleft()
                if song_id in self._active:
                    continue
                removed.append(song_id)
                task = self._tasks.get(song_id)
                if task is not None and task.get("state") == "queued":
                    task["state"] = "canceled"
                    task["finished_at"] = _now_ms()
                    task["message"] = "Canceled"
            self._pending = remaining
            self._cond.notify_all()
        for song_id in removed:
            self.app.db.update_song(song_id, status="PENDING", error=None)
        return len(removed)

    def drop_queued_song(self, song_id: str) -> None:
        with self._cond:
            if song_id in self._pending:
                try:
                    self._pending.remove(song_id)
                except ValueError:
                    pass
            task = self._tasks.get(song_id)
            if task is not None and task.get("state") == "queued":
                task["state"] = "canceled"
                task["finished_at"] = _now_ms()
                task["message"] = "Removed"
            self._cond.notify_all()

    def enqueue_song(self, song_id: str) -> Optional[Dict[str, Any]]:
        with self._cond:
            existing = self._tasks.get(song_id)
            if existing and existing.get("state") in ("queued", "running"):
                return self._task_copy(existing)
            song = self.app.db.get_song(song_id, include_lyrics=False)
            if song is None:
                raise APIError(404, "Song not found.", "NOT_FOUND")
            if (
                song.get("status") == "DOWNLOADED"
                and song.get("file_path")
                and Path(song["file_path"]).is_file()
            ):
                return None
            self.app.db.update_song(song_id, status="QUEUED", error=None)
            task = {
                "song_id": song_id,
                "playlist_id": song["playlist_id"],
                "title": song["title"],
                "artists": song["artists"],
                "state": "queued",
                "percent": 0,
                "message": "Queued",
                "error": None,
                "started_at": None,
                "finished_at": None,
            }
            self._tasks[song_id] = task
            self._pending.append(song_id)
            self._ensure_workers_locked()
            self._cond.notify_all()
            return self._task_copy(task)

    # -- worker loop ------------------------------------------------------

    def _worker_loop(self) -> None:
        while True:
            with self._cond:
                while True:
                    if self._shutdown:
                        return
                    if (
                        not self._paused
                        and self._pending
                        and len(self._active) < self._concurrency
                    ):
                        song_id = self._pending.popleft()
                        task = self._tasks.get(song_id)
                        if task is None or task.get("state") != "queued":
                            continue
                        if song_id in self._active:
                            continue
                        self._active.add(song_id)
                        task["state"] = "running"
                        task["started_at"] = _now_ms()
                        task["percent"] = 0
                        task["message"] = "Preparing"
                        break
                    self._cond.wait(timeout=1.0)
            try:
                self._process_song(song_id)
            except BaseException as exc:  # noqa: BLE001 - a worker must survive
                message = str(exc) or type(exc).__name__
                try:
                    self.app.db.update_song(song_id, status="FAILED", error=message)
                except Exception:  # noqa: BLE001
                    pass
                self._finish_task(song_id, "failed", message="Failed", error=message)

    def _process_song(self, song_id: str) -> None:
        song = self.app.db.get_song(song_id, include_lyrics=True)
        if song is None:
            self._finish_task(song_id, "canceled", message="Removed")
            return
        playlist = self.app.db.get_playlist(song["playlist_id"])
        if playlist is None:
            self.app.db.update_song(song_id, status="FAILED", error="Playlist not found")
            self._finish_task(song_id, "failed", error="Playlist not found")
            return

        self.app.db.update_song(song_id, status="DOWNLOADING", error=None)
        self._update_task(song_id, state="running", percent=2, message="Preparing")

        settings = self.app.get_settings()
        bitrate = str(settings.get("default_bitrate") or "320")
        storage_dir = Path(settings["storage_dir"])
        output_dir = storage_dir / playlist["id"]
        output_dir.mkdir(parents=True, exist_ok=True)

        source_url, yt_id = self.app.song_source(song, playlist)
        meta = self.app.song_meta_payload(song)

        downloader = None
        try:
            downloader = ghostify_dl.make_downloader(
                str(output_dir),
                int(bitrate),
                _DEFAULT_TEMPLATE,
                self.app.ffmpeg_path,
                lyrics_providers=[],
                yt_dlp_args=(str(settings.get("yt_dlp_args") or "").strip() or None),
            )

            def on_start(_info: Any) -> None:
                self._update_task(song_id, percent=max(5, self._task_percent(song_id)), message="Resolving audio")

            def on_progress(percent: Any, message: Any = "") -> None:
                try:
                    pct = min(100, max(0, int(percent)))
                except (TypeError, ValueError):
                    pct = 0
                self._update_task(
                    song_id,
                    percent=pct,
                    message=str(message) if message else "Downloading",
                )

            def on_complete(result: Any) -> None:
                self._update_task(song_id, percent=100, message="Finalizing")

            result = ghostify_dl.download(
                downloader,
                source_url,
                on_start,
                on_complete,
                on_progress,
                yt_id,
                meta,
            )

            output_path = result.get("output_path")
            if not output_path or not Path(output_path).is_file():
                raise RuntimeError("Downloader returned no output file")
            if result.get("status") not in ("DOWNLOADED", "SKIPPED"):
                raise RuntimeError(result.get("error") or "Download failed")

            fields: Dict[str, Any] = {
                "status": "DOWNLOADED",
                "file_path": output_path,
                "error": None,
                "file_size": result.get("file_size"),
                "downloaded_at": _now_ms(),
            }
            raw_bitrate = result.get("bitrate")
            if raw_bitrate:
                try:
                    fields["bitrate"] = int(str(raw_bitrate).lower().rstrip("k"))
                except ValueError:
                    pass
            for key in ("yt_url", "yt_name", "yt_channel"):
                if result.get(key):
                    fields[key] = result[key]
            if result.get("yt_url") and not song.get("yt_id"):
                match = re.search(r"[?&]v=([A-Za-z0-9_-]{11})", str(result["yt_url"]))
                if match:
                    fields["yt_id"] = match.group(1)

            # LRCLIB is the only lyrics provider; download-time legacy lyric
            # providers are disabled and fetched lyrics are ignored.
            self.app.db.update_song(song_id, **fields)
            self._finish_task(song_id, "done", percent=100, message="Downloaded")
        except BaseException as exc:  # noqa: BLE001 - classify every failure
            message = str(exc) or type(exc).__name__
            self.app.db.update_song(song_id, status="FAILED", error=message)
            self._finish_task(song_id, "failed", message="Failed", error=message)
        finally:
            if downloader is not None:
                try:
                    ghostify_dl.shutdown(downloader)
                except Exception:  # noqa: BLE001
                    pass

    def _task_percent(self, song_id: str) -> int:
        with self._lock:
            task = self._tasks.get(song_id)
            try:
                return int(task.get("percent", 0)) if task else 0
            except (TypeError, ValueError):
                return 0


# ---------------------------------------------------------------------------
# Small helpers shared by the app adapter
# ---------------------------------------------------------------------------

_UNAVAILABLE_TITLES = frozenset(
    {
        "",
        "untitled",
        "[deleted video]",
        "deleted video",
        "[private video]",
        "private video",
        "unavailable video",
        "[unavailable video]",
    }
)


_LRC_TAG_FOR_RIGID = re.compile(r"\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]")


def _parse_lrc_entries_for_rigid(text: str) -> List[tuple[float, str]]:
    """Parse timed LRC into (start_seconds, text) entries for the rigid aligner."""
    entries: List[tuple[float, str]] = []
    for raw_line in str(text or "").splitlines():
        line = raw_line.strip()
        if not line:
            continue
        matches = list(_LRC_TAG_FOR_RIGID.finditer(line))
        if not matches:
            continue
        content = line[matches[-1].end():].strip()
        if not content:
            continue
        for match in matches:
            try:
                mins = int(match.group(1))
                secs = int(match.group(2))
                frac = match.group(3) or "0"
                if len(frac) == 1:
                    ms = int(frac) * 100
                elif len(frac) == 2:
                    ms = int(frac) * 10
                else:
                    ms = int(frac[:3])
            except (TypeError, ValueError):
                continue
            entries.append((mins * 60 + secs + ms / 1000.0, content))
    entries.sort(key=lambda item: item[0])
    return entries


def _track_is_unavailable(track: Dict[str, Any]) -> bool:
    title = str(track.get("title") or "").strip().casefold()
    artists = str(track.get("artists") or "").strip().casefold()
    try:
        duration = float(track.get("duration_ms") or 0)
    except (TypeError, ValueError):
        duration = 0.0
    return (
        duration <= 0
        and title in _UNAVAILABLE_TITLES
        and artists in ("", "unknown artist")
    )


def _split_artists(artists: Any) -> List[str]:
    if isinstance(artists, (list, tuple)):
        parts = [str(a).strip() for a in artists if str(a).strip()]
    else:
        parts = [p.strip() for p in str(artists or "").split(",") if p.strip()]
    return parts or ["Unknown Artist"]


def _as_bool(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return bool(value)


class GhostifyWebApp:
    """Application service behind the HTTP API."""

    def __init__(
        self,
        data_dir: Path,
        music_dir: Optional[Path] = None,
    ) -> None:
        self.data_dir = Path(data_dir).expanduser().resolve()
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.db = Database(self.data_dir / "ghostify.db")

        self._settings_lock = threading.RLock()
        for key, value in _DEFAULT_SETTINGS.items():
            if self.db.get_setting_raw(key) is None:
                self.db.set_setting_raw(key, json.dumps(value))

        if music_dir is not None:
            storage = Path(music_dir).expanduser().resolve()
        else:
            raw_storage = self.db.get_setting_raw("storage_dir")
            if raw_storage:
                try:
                    storage = Path(json.loads(raw_storage)).expanduser().resolve()
                except Exception:  # noqa: BLE001
                    storage = self.data_dir / "music"
            else:
                storage = self.data_dir / "music"
        storage.mkdir(parents=True, exist_ok=True)
        self.db.set_setting_raw("storage_dir", json.dumps(str(storage)))

        self.ffmpeg_path = shutil.which("ffmpeg") or "ffmpeg"
        js_runtime = os.environ.get("GHOSTIFY_JS_RUNTIME")
        if js_runtime:
            ghostify_dl.configure_js_runtime(js_runtime)

        self.db.recover_in_flight()
        self.db.reconcile_missing_files()

        self._preview_cache: Dict[str, Dict[str, Any]] = {}
        self._preview_lock = threading.Lock()
        self._lyrics_resolver = LyricsResolver()
        self._rigid_aligner = RigidAligner()
        self._nonrigid_aligner = NonRigidAligner()
        threading.Thread(
            target=self._rigid_aligner.warmup,
            name="ghostify-rigid-warmup",
            daemon=True,
        ).start()

        concurrency = int(self._get_setting("concurrent_downloads") or 1)
        self.queue = DownloadManager(self, concurrency)
        self.queue.start()
        self.asr = AsrManager(self)
        self.auto_align = AutoAlignManager(self)
        self.lyrics_collector = LyricsCollector(self)

    def shutdown(self) -> None:
        try:
            self.lyrics_collector.shutdown()
        finally:
            try:
                self.auto_align.shutdown()
            finally:
                try:
                    self.asr.shutdown()
                finally:
                    self.queue.shutdown()

    # -- settings ---------------------------------------------------------

    def _get_setting(self, key: str) -> Any:
        raw = self.db.get_setting_raw(key)
        if raw is None:
            return _DEFAULT_SETTINGS.get(key)
        try:
            return json.loads(raw)
        except Exception:  # noqa: BLE001
            return raw

    def _set_setting(self, key: str, value: Any) -> None:
        self.db.set_setting_raw(key, json.dumps(value))

    def _storage_dir(self) -> Path:
        raw = self.db.get_setting_raw("storage_dir")
        if raw:
            try:
                return Path(json.loads(raw)).expanduser().resolve()
            except Exception:  # noqa: BLE001
                pass
        path = (self.data_dir / "music").resolve()
        path.mkdir(parents=True, exist_ok=True)
        return path

    def get_settings(self) -> Dict[str, Any]:
        with self._settings_lock:
            settings = {key: self._get_setting(key) for key in _DEFAULT_SETTINGS}
            storage_dir = self._storage_dir()
            ffmpeg_found = bool(
                shutil.which(self.ffmpeg_path)
                or (Path(self.ffmpeg_path).is_file() if self.ffmpeg_path else False)
            )
            return {
                **settings,
                "storage_dir": str(storage_dir),
                "data_dir": str(self.data_dir),
                "ffmpeg": self.ffmpeg_path,
                "ffmpeg_available": ffmpeg_found,
                "allowed_bitrates": list(_ALLOWED_BITRATES),
                "max_concurrency": _MAX_CONCURRENCY,
            }

    def update_settings(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        if not isinstance(payload, dict):
            raise APIError(400, "Settings payload must be an object.", "BAD_REQUEST")
        with self._settings_lock:
            if "default_bitrate" in payload:
                value = payload["default_bitrate"]
                try:
                    normalized = ghostify_dl._normalize_bitrate(value)
                    bitrate = int(normalized.rstrip("k"))
                except Exception as exc:  # noqa: BLE001
                    raise APIError(400, f"Invalid bitrate: {exc}", "BAD_REQUEST") from None
                self._set_setting("default_bitrate", str(bitrate))

            if "concurrent_downloads" in payload:
                try:
                    count = int(payload["concurrent_downloads"])
                except (TypeError, ValueError):
                    raise APIError(400, "Concurrency must be a number.", "BAD_REQUEST") from None
                count = max(1, min(_MAX_CONCURRENCY, count))
                self._set_setting("concurrent_downloads", count)
                self.queue.set_concurrency(count)

            for key in (
                "auto_download_on_add",
                "auto_fetch_lyrics",
                "hide_failed_songs",
                "loop_playlists",
            ):
                if key in payload:
                    self._set_setting(key, _as_bool(payload[key]))

            if "yt_dlp_args" in payload:
                raw_args = str(payload["yt_dlp_args"] or "").strip().replace("\x00", "")
                self._set_setting("yt_dlp_args", raw_args[:2000])

            if "storage_dir" in payload:
                raw = str(payload["storage_dir"] or "").strip()
                if not raw:
                    raise APIError(400, "Storage directory cannot be empty.", "BAD_REQUEST")
                path = Path(raw).expanduser().resolve()
                try:
                    path.mkdir(parents=True, exist_ok=True)
                except OSError as exc:
                    raise APIError(400, f"Cannot use storage directory: {exc}", "BAD_REQUEST") from None
                if not path.is_dir():
                    raise APIError(400, "Storage path is not a directory.", "BAD_REQUEST")
                self._set_setting("storage_dir", str(path))
        return self.get_settings()

    # -- source helpers ---------------------------------------------------

    def song_source(self, song: Dict[str, Any], playlist: Dict[str, Any]) -> tuple[str, Optional[str]]:
        """Return (url, yt_id) matching Android's SongRecord.sourceUrl rules."""
        origin = (playlist.get("origin") or "SPOTIFY").upper()
        spotify_id = song.get("spotify_id") or ""
        yt_id = song.get("yt_id")
        if origin == "YOUTUBE":
            video_id = yt_id or spotify_id
            return f"https://www.youtube.com/watch?v={video_id}", video_id
        return f"spotify:track:{spotify_id}", yt_id or None

    def song_meta_payload(self, song: Dict[str, Any]) -> Dict[str, Any]:
        """Build the five-key metadata payload Android passes to Python."""
        return {
            "name": song.get("title") or "",
            "artists": _split_artists(song.get("artists")),
            "album": song.get("album") or "",
            "duration_sec": float(song.get("duration_ms") or 0) / 1000.0,
            "image_url": song.get("cover_url") or None,
        }

    def _detect_origin(self, value: str) -> str:
        text = (value or "").strip()
        if not text:
            raise APIError(400, "Paste a Spotify or YouTube playlist URL.", "BAD_REQUEST")
        if ghostify_dl._is_youtube_playlist_url(text):
            return "YOUTUBE"
        if "youtu" in text.lower() and "list=" in text:
            return "YOUTUBE"
        return "SPOTIFY"

    def _remote_playlist_id(self, origin: str, value: str) -> str:
        if origin == "YOUTUBE":
            parsed = parse_qs(urlparse(value).query)
            remote_id = (parsed.get("list") or [None])[0]
            if not remote_id:
                match = re.search(r"[?&]list=([A-Za-z0-9_-]+)", value)
                remote_id = match.group(1) if match else None
            if not remote_id and re.match(r"^[A-Za-z0-9_-]{6,}$", value.strip()):
                # Also accept a bare YouTube playlist id (used by re-sync).
                remote_id = value.strip()
            if not remote_id:
                raise APIError(400, "Invalid YouTube playlist URL.", "BAD_REQUEST")
            return remote_id
        try:
            return ghostify_dl._extract_playlist_id(value)
        except Exception as exc:  # noqa: BLE001
            raise APIError(400, "Invalid Spotify playlist URL or id.", "BAD_REQUEST") from exc

    def _ghostify_api_error(self, exc: BaseException) -> APIError:
        code = getattr(exc, "code", None) or "UNKNOWN"
        message = getattr(exc, "message", None) or str(exc)
        status_by_code = {
            "NO_NETWORK": 502,
            "RATE_LIMITED": 429,
            "PRIVATE": 403,
            "TIMEOUT": 504,
            "NOT_FOUND": 404,
            "UNKNOWN": 502,
        }
        return APIError(int(status_by_code.get(code, 502)), str(message), str(code))

    def fetch_remote_playlist(
        self,
        value: str,
        origin: Optional[str] = None,
    ) -> tuple[str, str, Dict[str, Any]]:
        origin = (origin or self._detect_origin(value)).upper()
        if origin not in ("SPOTIFY", "YOUTUBE"):
            raise APIError(400, "Unsupported playlist origin.", "BAD_REQUEST")
        remote_id = self._remote_playlist_id(origin, value)

        try:
            if origin == "YOUTUBE":
                url = value.strip()
                if "list=" not in url:
                    url = f"https://www.youtube.com/playlist?list={remote_id}"
                metadata = ghostify_dl.fetch_playlist_youtube(
                    url, {"timeout": 300.0}
                )
            else:
                metadata = ghostify_dl.fetch_playlist(
                    value.strip(),
                    {
                        "timeout": 300.0,
                        "resolve_yt": False,
                        "per_track_yt_timeout": 8.0,
                    },
                )
        except ghostify_dl.GhostifyError as exc:
            raise self._ghostify_api_error(exc) from exc
        except Exception as exc:  # noqa: BLE001
            raise APIError(502, f"Could not fetch playlist: {exc}", "FETCH_FAILED") from exc

        metadata = dict(metadata or {})
        tracks: List[Dict[str, Any]] = []
        seen: set = set()
        for raw_track in metadata.get("tracks") or []:
            if not isinstance(raw_track, dict):
                continue
            sid = str(raw_track.get("spotify_id") or "").strip()
            if not sid or sid in seen:
                continue
            if _track_is_unavailable(raw_track):
                continue
            seen.add(sid)
            tracks.append(
                {
                    "position": len(tracks),
                    "spotify_id": sid,
                    "title": str(raw_track.get("title") or "").strip(),
                    "artists": str(raw_track.get("artists") or "").strip(),
                    "album": str(raw_track.get("album") or "").strip(),
                    "duration_ms": int(raw_track.get("duration_ms") or 0),
                    "cover_url": raw_track.get("cover_url"),
                    "yt_id": raw_track.get("yt_id"),
                }
            )
        metadata["tracks"] = tracks
        metadata["track_count"] = len(tracks)
        metadata["origin"] = metadata.get("origin") or origin
        return origin, remote_id, metadata

    # -- add / preview ----------------------------------------------------

    def preview_playlist(self, value: str) -> Dict[str, Any]:
        origin, remote_id, metadata = self.fetch_remote_playlist(value)
        existing = self.db.get_playlist_by_remote(origin, remote_id)
        with self._preview_lock:
            self._preview_cache[value.strip()] = {
                "ts": time.monotonic(),
                "origin": origin,
                "remote_id": remote_id,
                "metadata": metadata,
            }
        return {
            "origin": origin,
            "spotify_id": remote_id,
            "metadata": metadata,
            "duplicate": existing is not None,
            "existing_playlist_id": existing["id"] if existing else None,
        }

    def add_playlist(self, value: str, auto_download: Optional[bool] = None) -> Dict[str, Any]:
        key = value.strip()
        cached = None
        with self._preview_lock:
            entry = self._preview_cache.get(key)
            if entry and time.monotonic() - entry["ts"] < 600:
                cached = entry
        if cached is not None:
            origin = cached["origin"]
            remote_id = cached["remote_id"]
            metadata = cached["metadata"]
        else:
            origin, remote_id, metadata = self.fetch_remote_playlist(key)

        existing = self.db.get_playlist_by_remote(origin, remote_id)
        if existing is not None:
            raise APIError(
                409,
                "This playlist is already saved.",
                "DUPLICATE",
                {"existing_playlist_id": existing["id"]},
            )

        try:
            playlist_id = self.db.create_playlist_with_tracks(
                origin, remote_id, metadata, metadata.get("tracks") or []
            )
        except sqlite3.IntegrityError:
            existing = self.db.get_playlist_by_remote(origin, remote_id)
            raise APIError(
                409,
                "This playlist is already saved.",
                "DUPLICATE",
                {"existing_playlist_id": existing["id"] if existing else None},
            ) from None

        if auto_download is None:
            auto_download = bool(self.get_settings().get("auto_download_on_add"))
        result = self.get_playlist_detail(playlist_id)
        if auto_download:
            result["queued"] = self.download_all(playlist_id, auto=True)
        return result

    # -- library read -----------------------------------------------------

    def list_playlists(self) -> List[Dict[str, Any]]:
        return self.db.list_playlists()

    def get_playlist_detail(self, playlist_id: str) -> Dict[str, Any]:
        playlist = self.db.get_playlist(playlist_id)
        if playlist is None:
            raise APIError(404, "Playlist not found.", "NOT_FOUND")
        songs = self.db.songs_for(playlist_id, include_lyrics=False)
        downloaded = 0
        pending = 0
        failed = 0
        total_duration = 0
        total_size = 0
        for song in songs:
            song["has_lyrics"] = bool(song.get("has_lyrics"))
            song["lyrics_edited"] = bool(song.get("lyrics_edited"))
            song["metadata_edited"] = bool(song.get("metadata_edited"))
            file_path = song.get("file_path")
            file_exists = bool(file_path) and Path(file_path).is_file()
            if song.get("status") == "DOWNLOADED" and not file_exists:
                self.db.update_song(song["id"], status="PENDING", file_path=None, error=None)
                song["status"] = "PENDING"
                song["file_path"] = None
            song["downloaded"] = song.get("status") == "DOWNLOADED" and file_exists
            task = self.queue.get_task(song["id"])
            if task and task.get("state") in ("queued", "running"):
                song["progress"] = {
                    "state": task["state"],
                    "percent": task.get("percent", 0),
                    "message": task.get("message") or "",
                }
            if song["downloaded"]:
                downloaded += 1
                total_size += int(song.get("file_size") or 0)
            elif song.get("status") == "FAILED":
                failed += 1
            elif song.get("status") in ("PENDING", "QUEUED", "DOWNLOADING"):
                pending += 1
            else:
                pending += 1
            total_duration += int(song.get("duration_ms") or 0)

        playlist = dict(playlist)
        playlist.update(
            {
                "song_count": len(songs),
                "downloaded_count": downloaded,
                "pending_count": pending,
                "failed_count": failed,
                "total_duration_ms": total_duration,
                "total_file_size_bytes": total_size,
                "songs": songs,
            }
        )
        return playlist

    def rename_playlist(self, playlist_id: str, name: str) -> Dict[str, Any]:
        playlist = self.db.get_playlist(playlist_id)
        if playlist is None:
            raise APIError(404, "Playlist not found.", "NOT_FOUND")
        clean = (name or "").strip()
        if not clean:
            raise APIError(400, "Playlist name cannot be empty.", "BAD_REQUEST")
        self.db.update_playlist(playlist_id, name=clean)
        return self.get_playlist_detail(playlist_id)

    # -- re-sync ----------------------------------------------------------

    def sync_playlist(self, playlist_id: str) -> Dict[str, Any]:
        playlist = self.db.get_playlist(playlist_id)
        if playlist is None:
            raise APIError(404, "Playlist not found.", "NOT_FOUND")
        origin = (playlist.get("origin") or "SPOTIFY").upper()
        _origin, _remote_id, remote_meta = self.fetch_remote_playlist(
            playlist["spotify_id"], origin
        )
        remote_tracks = remote_meta.get("tracks") or []
        remote_ids = {t["spotify_id"] for t in remote_tracks}
        now = _now_ms()

        added = 0
        updated = 0
        removed = 0
        requeued = 0
        queue_ids: List[str] = []
        delete_file_paths: List[str] = []
        deleted_song_ids: List[str] = []

        with self.db.tx() as con:
            rows = [
                dict(r)
                for r in con.execute(
                    "SELECT * FROM songs WHERE playlist_id = ? ORDER BY position ASC, added_at ASC",
                    (playlist_id,),
                ).fetchall()
            ]
            existing_by_remote = {row["spotify_id"]: row for row in rows}

            for track in remote_tracks:
                remote_sid = track["spotify_id"]
                position = int(track.get("position") or 0)
                existing = existing_by_remote.get(remote_sid)
                if existing is None:
                    song_id = _new_id()
                    con.execute(
                        """
                        INSERT INTO songs
                            (id, playlist_id, spotify_id, title, artists, album,
                             duration_ms, cover_url, yt_id, status, position, added_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)
                        """,
                        (
                            song_id,
                            playlist_id,
                            remote_sid,
                            track.get("title") or "",
                            track.get("artists") or "",
                            track.get("album") or "",
                            int(track.get("duration_ms") or 0),
                            track.get("cover_url"),
                            track.get("yt_id"),
                            position,
                            now,
                        ),
                    )
                    added += 1
                    queue_ids.append(song_id)
                    continue

                if existing.get("status") in ("QUEUED", "DOWNLOADING"):
                    # An in-flight download owns the row; never clobber it.
                    continue

                edited = bool(existing.get("metadata_edited"))
                title = existing["title"] if edited else (track.get("title") or existing["title"])
                artists = existing["artists"] if edited else (track.get("artists") or existing["artists"])
                album = existing["album"] if edited else (track.get("album") or existing.get("album") or "")
                duration_ms = int(track.get("duration_ms") or existing.get("duration_ms") or 0)
                cover_url = track.get("cover_url") or existing.get("cover_url")
                yt_id = track.get("yt_id") or existing.get("yt_id")

                file_path = existing.get("file_path")
                file_ok = bool(file_path) and Path(file_path).is_file()
                changes: Dict[str, Any] = {
                    "title": title,
                    "artists": artists,
                    "album": album,
                    "duration_ms": duration_ms,
                    "cover_url": cover_url,
                    "yt_id": yt_id,
                    "position": position,
                }
                if file_ok:
                    changes["status"] = existing["status"]
                    changes["file_path"] = file_path
                else:
                    changes["status"] = "PENDING"
                    changes["file_path"] = None
                    if existing.get("error") is not None or existing.get("status") != "PENDING" or file_path:
                        requeued += 1
                    queue_ids.append(existing["id"])

                changed_cols = {
                    k: v
                    for k, v in changes.items()
                    if existing.get(k) != v
                }
                if not file_ok and existing.get("error") is not None:
                    changed_cols["error"] = None
                if changed_cols:
                    sets = ", ".join(f"{col} = ?" for col in changed_cols)
                    con.execute(
                        f"UPDATE songs SET {sets} WHERE id = ?",
                        [*changed_cols.values(), existing["id"]],
                    )
                    updated += 1

            for existing in rows:
                if existing["spotify_id"] in remote_ids:
                    continue
                deleted_song_ids.append(existing["id"])
                removed += 1
                if existing.get("status") not in ("QUEUED", "DOWNLOADING") and existing.get("file_path"):
                    delete_file_paths.append(existing["file_path"])
                con.execute("DELETE FROM songs WHERE id = ?", (existing["id"],))

            con.execute(
                """
                UPDATE playlists
                SET name = ?, owner = ?, cover_url = ?, description = ?,
                    track_count = ?, last_synced_at = ?
                WHERE id = ?
                """,
                (
                    remote_meta.get("name") or playlist.get("name") or "Untitled playlist",
                    remote_meta.get("owner") or playlist.get("owner") or "",
                    remote_meta.get("cover_url") or playlist.get("cover_url"),
                    remote_meta.get("description") if remote_meta.get("description") is not None else playlist.get("description"),
                    len(remote_tracks),
                    now,
                    playlist_id,
                ),
            )

        for song_id in deleted_song_ids:
            self.queue.drop_queued_song(song_id)
        for path in delete_file_paths:
            self._delete_file(path)
        for song_id in queue_ids:
            try:
                self.queue.enqueue_song(song_id)
            except APIError:
                pass

        return {
            "playlist_id": playlist_id,
            "added": added,
            "updated": updated,
            "removed": removed,
            "requeued": requeued,
            "queued": len(queue_ids),
            "track_count": len(remote_tracks),
        }

    # -- downloads --------------------------------------------------------

    def download_all(self, playlist_id: str, auto: bool = False) -> int:
        playlist = self.db.get_playlist(playlist_id)
        if playlist is None:
            raise APIError(404, "Playlist not found.", "NOT_FOUND")
        songs = self.db.songs_for(playlist_id, include_lyrics=False)
        queued = 0
        for song in songs:
            file_path = song.get("file_path")
            file_ok = bool(file_path) and Path(file_path).is_file()
            if song.get("status") == "DOWNLOADED" and file_ok:
                continue
            if song.get("status") in ("QUEUED", "DOWNLOADING"):
                continue
            if song.get("status") == "DOWNLOADED" and not file_ok:
                self.db.update_song(song["id"], status="PENDING", file_path=None, error=None)
            task = self.queue.enqueue_song(song["id"])
            if task is not None:
                queued += 1
        return queued

    def download_song(self, song_id: str) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        file_path = song.get("file_path")
        if song.get("status") == "DOWNLOADED" and file_path and Path(file_path).is_file():
            raise APIError(409, "This track is already downloaded.", "ALREADY_DOWNLOADED")
        task = self.queue.enqueue_song(song_id)
        return task or {"song_id": song_id, "state": "queued"}

    # -- editing / deletion ----------------------------------------------

    def _delete_file(self, file_path: str) -> None:
        if not file_path:
            return
        for path in (Path(file_path), Path(file_path + ".spotdl")):
            try:
                if path.is_file():
                    path.unlink()
            except OSError:
                pass

    def delete_song(self, song_id: str) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        if self.queue.has_active_for_song(song_id):
            raise APIError(
                409,
                "This track is currently downloading. Wait for it to finish.",
                "DOWNLOADING",
            )
        self.queue.drop_queued_song(song_id)
        playlist_id = song["playlist_id"]
        self._delete_file(song.get("file_path") or "")
        self.db.delete_song_row(song_id)
        remaining = self.db.songs_for(playlist_id, include_lyrics=False)
        self.db.update_positions(playlist_id, [s["id"] for s in remaining])
        self.db.update_playlist(playlist_id, track_count=len(remaining))
        return {"ok": True}

    def delete_playlist(self, playlist_id: str) -> Dict[str, Any]:
        playlist = self.db.get_playlist(playlist_id)
        if playlist is None:
            raise APIError(404, "Playlist not found.", "NOT_FOUND")
        if self.queue.has_active_for_playlist(playlist_id):
            raise APIError(
                409,
                "A track from this playlist is still downloading. Wait for it to finish.",
                "DOWNLOADING",
            )
        songs = self.db.songs_for(playlist_id, include_lyrics=False)
        for song in songs:
            self.queue.drop_queued_song(song["id"])
            self._delete_file(song.get("file_path") or "")
        self.db.delete_playlist_row(playlist_id)
        playlist_dir = self._storage_dir() / playlist_id
        if playlist_dir.is_dir():
            shutil.rmtree(playlist_dir, ignore_errors=True)
        return {"ok": True}

    def update_song_metadata(
        self,
        song_id: str,
        title: Optional[str] = None,
        artists: Optional[str] = None,
        album: Optional[str] = None,
    ) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        fields: Dict[str, Any] = {}
        if title is not None:
            clean_title = str(title).strip()
            if not clean_title:
                raise APIError(400, "Title cannot be empty.", "BAD_REQUEST")
            fields["title"] = clean_title
        if artists is not None:
            clean_artists = str(artists).strip()
            if not clean_artists:
                raise APIError(400, "Artists cannot be empty.", "BAD_REQUEST")
            fields["artists"] = clean_artists
        if album is not None:
            fields["album"] = str(album).strip()
        if not fields:
            raise APIError(400, "No metadata fields to update.", "BAD_REQUEST")
        fields["metadata_edited"] = 1
        self.db.update_song(song_id, **fields)
        return self.get_song_detail(song_id)

    def move_song(self, song_id: str, to_index: int) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        playlist_id = song["playlist_id"]
        songs = self.db.songs_for(playlist_id, include_lyrics=False)
        ids = [s["id"] for s in songs]
        try:
            from_index = ids.index(song_id)
        except ValueError:
            raise APIError(404, "Song not found.", "NOT_FOUND") from None
        try:
            target = int(to_index)
        except (TypeError, ValueError):
            raise APIError(400, "Invalid target position.", "BAD_REQUEST") from None
        target = max(0, min(len(ids) - 1, target))
        if target == from_index:
            return {"ok": True}
        ids.pop(from_index)
        ids.insert(target, song_id)
        self.db.update_positions(playlist_id, ids)
        return {"ok": True}

    def sort_playlist(self, playlist_id: str, field: str, direction: str = "asc") -> Dict[str, Any]:
        playlist = self.db.get_playlist(playlist_id)
        if playlist is None:
            raise APIError(404, "Playlist not found.", "NOT_FOUND")
        songs = self.db.songs_for(playlist_id, include_lyrics=False)
        key_name = {
            "title": lambda s: (s.get("title") or "").casefold(),
            "artists": lambda s: (s.get("artists") or "").casefold(),
            "artist": lambda s: (s.get("artists") or "").casefold(),
            "album": lambda s: (s.get("album") or "").casefold(),
            "duration": lambda s: int(s.get("duration_ms") or 0),
            "duration_ms": lambda s: int(s.get("duration_ms") or 0),
            "added": lambda s: int(s.get("added_at") or 0),
            "position": lambda s: int(s.get("position") or 0),
        }.get((field or "").lower())
        if key_name is None:
            raise APIError(400, "Unknown sort field.", "BAD_REQUEST")
        reverse = (direction or "asc").lower() == "desc"
        ordered = sorted(songs, key=key_name, reverse=reverse)
        self.db.update_positions(playlist_id, [s["id"] for s in ordered])
        return self.get_playlist_detail(playlist_id)

    def rigid_align_song(self, song_id: str, lines: Any = None) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        audio_path = song.get("file_path")
        if not audio_path or not Path(audio_path).is_file():
            raise APIError(409, "Audio file is not available on disk.", "FILE_MISSING")

        entries: List[tuple[float, str]] = []
        if isinstance(lines, list) and lines:
            for item in lines:
                if not isinstance(item, dict):
                    continue
                try:
                    time_ms = float(item.get("time_ms"))
                except (TypeError, ValueError):
                    continue
                if time_ms != time_ms:  # NaN
                    continue
                text = str(item.get("text") or "")
                if not text.strip():
                    continue
                entries.append((time_ms / 1000.0, text))
        else:
            entries = _parse_lrc_entries_for_rigid(song.get("lyrics") or "")
        if not entries:
            raise APIError(400, "This song has no timed lyrics to align.", "NO_LYRICS")

        try:
            result = self._rigid_aligner.align(audio_path, entries)
        except RigidAlignerError as exc:
            raise APIError(503, f"Rigid aligner unavailable: {exc}", "RIGID_UNAVAILABLE") from exc
        except ValueError as exc:
            raise APIError(400, f"Rigid align failed: {exc}", "RIGID_FAILED") from exc
        except Exception as exc:  # noqa: BLE001
            raise APIError(500, f"Rigid align failed: {exc}", "RIGID_FAILED") from exc
        result["song_id"] = song_id
        return result

    def nonrigid_align_song(self, song_id: str, lines: Any = None) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        audio_path = song.get("file_path")
        if not audio_path or not Path(audio_path).is_file():
            raise APIError(409, "Audio file is not available on disk.", "FILE_MISSING")

        entries: List[tuple[float, str]] = []
        if isinstance(lines, list) and lines:
            for item in lines:
                if not isinstance(item, dict):
                    continue
                try:
                    time_ms = float(item.get("time_ms"))
                except (TypeError, ValueError):
                    continue
                if time_ms != time_ms:  # NaN
                    continue
                text = str(item.get("text") or "")
                if not text.strip():
                    continue
                entries.append((time_ms / 1000.0, text))
        else:
            entries = _parse_lrc_entries_for_rigid(song.get("lyrics") or "")
        if not entries:
            raise APIError(400, "This song has no timed lyrics to align.", "NO_LYRICS")

        try:
            result = self._nonrigid_aligner.align(audio_path, entries)
        except NonRigidAlignerError as exc:
            raise APIError(503, f"Non-rigid aligner unavailable: {exc}", "NONRIGID_UNAVAILABLE") from exc
        except ValueError as exc:
            raise APIError(400, f"Non-rigid align failed: {exc}", "NONRIGID_FAILED") from exc
        except Exception as exc:  # noqa: BLE001
            raise APIError(500, f"Non-rigid align failed: {exc}", "NONRIGID_FAILED") from exc
        result["song_id"] = song_id
        return result

    # -- GPU lyric generation (ASR + vocal separation) --------------------

    def _raise_asr(self, exc: AsrError) -> None:
        raise APIError(exc.status, exc.message, exc.code) from exc

    def generate_song_lyrics(
        self,
        song_id: str,
        language: str = "auto",
        force: bool = True,
        reference_provider: str = "auto",
    ) -> Dict[str, Any]:
        try:
            task = self.asr.enqueue_song(
                song_id,
                language=language,
                force=bool(force),
                reference_provider=reference_provider,
            )
        except AsrError as exc:
            self._raise_asr(exc)
        return {"task": task, "status": self.asr.status()}

    def generate_all_lyrics(
        self,
        language: str = "auto",
        force: bool = False,
        retry_errors: bool = True,
    ) -> Dict[str, Any]:
        summary = self.asr.enqueue_all(
            language=language,
            force=bool(force),
            retry_errors=bool(retry_errors),
        )
        summary["status"] = self.asr.status()
        return summary

    def get_asr_status(self) -> Dict[str, Any]:
        return self.asr.status()

    def pause_asr(self) -> Dict[str, Any]:
        return self.asr.pause()

    def resume_asr(self) -> Dict[str, Any]:
        return self.asr.resume()

    def clear_asr_pending(self) -> Dict[str, Any]:
        result = self.asr.clear_pending()
        result["status"] = self.asr.status()
        return result

    def unload_asr_worker(self) -> Dict[str, Any]:
        return self.asr.request_worker_unload()

    def get_song_generation(self, song_id: str) -> Dict[str, Any]:
        try:
            return self.asr.get_song_generation(song_id)
        except AsrError as exc:
            self._raise_asr(exc)

    def list_asr_results(self) -> Dict[str, Any]:
        return {"results": self.asr.list_results()}

    # -- background missing-lyrics collector ------------------------------

    def start_collect_missing_lyrics(self, downloaded_only: bool = False) -> Dict[str, Any]:
        return self.lyrics_collector.start(downloaded_only=bool(downloaded_only))

    def get_collect_missing_lyrics_status(self) -> Dict[str, Any]:
        return self.lyrics_collector.status()

    def pause_collect_missing_lyrics(self) -> Dict[str, Any]:
        return self.lyrics_collector.pause()

    def resume_collect_missing_lyrics(self) -> Dict[str, Any]:
        return self.lyrics_collector.resume()

    def cancel_collect_missing_lyrics(self) -> Dict[str, Any]:
        return self.lyrics_collector.cancel()

    def get_lrclib_backend_status(self) -> Dict[str, Any]:
        from lrclib_client import lrclib_backend_info
        return lrclib_backend_info()

    # -- auto alignment dataset generation --------------------------------

    def _raise_auto_align(self, exc: AutoAlignError) -> None:
        raise APIError(exc.status, exc.message, exc.code) from exc

    def enqueue_auto_align_song(
        self,
        song_id: str,
        force: bool = False,
        retry_rejected: bool = False,
        mode: str = "rigid",
    ) -> Dict[str, Any]:
        try:
            task = self.auto_align.enqueue_song(
                song_id,
                force=bool(force),
                retry_rejected=bool(retry_rejected),
                mode=mode,
            )
        except AutoAlignError as exc:
            self._raise_auto_align(exc)
        return {"task": task, "status": self.auto_align.status()}

    def enqueue_all_auto_align(
        self,
        only_with_lyrics: bool = True,
        force: bool = False,
        retry_rejected: bool = False,
        mode: str = "rigid",
        fetch_missing_lyrics: bool = False,
    ) -> Dict[str, Any]:
        try:
            summary = self.auto_align.enqueue_all(
                only_with_lyrics=bool(only_with_lyrics),
                force=bool(force),
                retry_rejected=bool(retry_rejected),
                mode=mode,
                fetch_missing_lyrics=bool(fetch_missing_lyrics),
            )
        except AutoAlignError as exc:
            self._raise_auto_align(exc)
        summary["status"] = self.auto_align.status()
        return summary

    def retry_rejected_auto_align(self, mode: Optional[str] = None) -> Dict[str, Any]:
        try:
            summary = self.auto_align.enqueue_rejected(mode=mode)
        except AutoAlignError as exc:
            self._raise_auto_align(exc)
        summary["status"] = self.auto_align.status()
        return summary

    def clear_auto_align_pending(self) -> Dict[str, Any]:
        result = self.auto_align.clear_pending()
        result["status"] = self.auto_align.status()
        return result

    def pause_auto_align(self) -> Dict[str, Any]:
        return self.auto_align.pause()

    def resume_auto_align(self) -> Dict[str, Any]:
        return self.auto_align.resume()

    def reset_auto_align_dataset(self) -> Dict[str, Any]:
        """Stop the pipeline and fully wipe the auto-align dataset + ASR cache."""
        try:
            self.lyrics_collector.cancel()
        except Exception:  # noqa: BLE001
            pass
        self.auto_align.prepare_reset()
        asr_summary: Dict[str, Any] = {}
        try:
            asr_summary = self.asr.reset_all()
        finally:
            deleted_tasks = 0
            try:
                deleted_tasks = self.db.execute("DELETE FROM auto_align_tasks")
            except Exception:  # noqa: BLE001
                deleted_tasks = 0
            removed_results = 0
            try:
                folder = self.auto_align.results_dir
                folder.mkdir(parents=True, exist_ok=True)
                for child in list(folder.iterdir()):
                    try:
                        if child.is_dir():
                            shutil.rmtree(child, ignore_errors=True)
                        else:
                            child.unlink(missing_ok=True)
                        removed_results += 1
                    except OSError:
                        pass
            except OSError:
                pass
            songs_reset = 0
            try:
                songs_reset = self.db.execute(
                    "UPDATE songs SET lyrics = NULL, lyrics_source = NULL, "
                    "lyrics_edited = 0, lyrics_offset_ms = 0 "
                    "WHERE lyrics_source = 'auto-align'"
                )
            except Exception:  # noqa: BLE001
                songs_reset = 0
            self.auto_align.finish_reset()
        summary = {
            "deleted_auto_align_tasks": int(deleted_tasks),
            "removed_auto_align_results": int(removed_results),
            "deleted_asr_tasks": int(asr_summary.get("deleted_tasks") or 0),
            "removed_asr_results": int(asr_summary.get("removed_results") or 0),
            "removed_asr_tmp": int(asr_summary.get("removed_tmp") or 0),
            "songs_lyrics_reset": int(songs_reset),
        }
        summary["status"] = self.auto_align.status()
        summary["asr_status"] = self.asr.status()
        return summary

    def get_auto_align_status(self) -> Dict[str, Any]:
        return self.auto_align.status()

    def list_auto_align_tasks(
        self, status: str = "all", limit: int = 60, offset: int = 0, query: str = ""
    ) -> Dict[str, Any]:
        try:
            return self.auto_align.list_tasks(
                status=status, limit=limit, offset=offset, query=query
            )
        except AutoAlignError as exc:
            self._raise_auto_align(exc)

    def get_auto_align_detail(self, song_id: str) -> Dict[str, Any]:
        try:
            return self.auto_align.get_task_detail(song_id)
        except AutoAlignError as exc:
            self._raise_auto_align(exc)

    def approve_auto_align_song(
        self, song_id: str, delta_ms: Optional[int] = None
    ) -> Dict[str, Any]:
        try:
            detail = self.auto_align.approve_task(song_id, delta_ms=delta_ms)
        except AutoAlignError as exc:
            self._raise_auto_align(exc)
        detail["status"] = self.auto_align.status()
        return detail

    def reject_auto_align_song(
        self, song_id: str, reason: Optional[str] = None
    ) -> Dict[str, Any]:
        try:
            detail = self.auto_align.reject_task(song_id, reason=reason)
        except AutoAlignError as exc:
            self._raise_auto_align(exc)
        detail["status"] = self.auto_align.status()
        return detail

    def export_auto_align_approved(self) -> List[Dict[str, Any]]:
        rows = self.db.fetchall(
            "SELECT t.song_id, t.reference_source, t.delta_ms, t.success_score, "
            "t.token_coverage, t.matched_line_ratio, t.timing_inlier_ratio, "
            "t.line_success_rate, t.finished_at, t.result_path, t.params, "
            "s.title, s.artists, s.album, s.duration_ms, s.file_path, "
            "s.lyrics AS saved_lyrics, s.lyrics_source AS saved_lyrics_source "
            "FROM auto_align_tasks t JOIN songs s ON s.id = t.song_id "
            "WHERE t.status = 'approved' ORDER BY COALESCE(t.finished_at, t.updated_at) ASC"
        )
        records: List[Dict[str, Any]] = []
        for row in rows:
            result: Dict[str, Any] = {}
            result_path = row.get("result_path")
            if result_path and Path(result_path).is_file():
                try:
                    loaded = json.loads(Path(result_path).read_text(encoding="utf-8"))
                    if isinstance(loaded, dict):
                        result = loaded
                except Exception:  # noqa: BLE001
                    result = {}
            mode_raw = result.get("mode") or result.get("alignment_mode")
            if not mode_raw:
                try:
                    params = json.loads(row.get("params") or "{}")
                    if isinstance(params, dict):
                        mode_raw = params.get("mode")
                except Exception:  # noqa: BLE001
                    mode_raw = None
            mode = str(mode_raw or "").strip().lower().replace("_", "-")
            if mode in ("non-rigid", "nonrigid", "per-line", "perline"):
                mode = "nonrigid"
            elif mode != "nonrigid":
                mode = "rigid"
            line_timings: List[Dict[str, Any]] = []
            for line in result.get("lines") or []:
                if not isinstance(line, dict):
                    continue
                line_time = line.get("calculated_time_ms")
                if line_time is None:
                    line_time = line.get("shifted_time_ms")
                if line_time is None:
                    line_time = line.get("asr_time_ms")
                line_source = line.get("source")
                if not line_source:
                    if mode == "nonrigid":
                        line_source = "matched" if line.get("reliable") else "estimated"
                    else:
                        line_source = "matched" if line.get("matched") else "unmatched"
                line_timings.append(
                    {
                        "line_index": line.get("line_index"),
                        "text": line.get("text") or "",
                        "time_ms": int(line_time) if line_time is not None else None,
                        "original_time_ms": line.get("time_ms"),
                        "source": line_source,
                        "reliable": bool(line.get("reliable"))
                        if mode == "nonrigid"
                        else None,
                        "estimated": bool(line.get("estimated"))
                        if mode == "nonrigid"
                        else None,
                        "matched_words": line.get("matched_words")
                        or line.get("words")
                        or [],
                    }
                )
            saved_lyrics = result.get("shifted_lrc") or row.get("saved_lyrics") or ""
            calculated_lrc = result.get("calculated_lrc")
            if not calculated_lrc and mode == "nonrigid":
                calculated_lrc = saved_lyrics
            records.append(
                {
                    "song_id": row.get("song_id"),
                    "title": row.get("title") or "",
                    "artists": row.get("artists") or "",
                    "album": row.get("album") or "",
                    "duration_ms": int(row.get("duration_ms") or 0),
                    "audio_path": row.get("file_path"),
                    "alignment_mode": mode,
                    "mode": mode,
                    "lyrics_source": row.get("reference_source"),
                    "original_lyrics": result.get("original_lyrics")
                    or result.get("reference", {}).get("text")
                    or "",
                    "calculated_lrc": calculated_lrc if mode == "nonrigid" else None,
                    "shifted_lrc": saved_lyrics,
                    "line_timings": line_timings,
                    "saved_lyrics_source": row.get("saved_lyrics_source"),
                    "delta_ms": None
                    if mode == "nonrigid"
                    else (
                        result.get("delta_ms")
                        if result.get("delta_ms") is not None
                        else row.get("delta_ms")
                    ),
                    "success_score": result.get("success_score")
                    if result.get("success_score") is not None
                    else row.get("success_score"),
                    "metrics": result.get("metrics")
                    or {
                        "token_coverage": row.get("token_coverage"),
                        "matched_line_ratio": row.get("matched_line_ratio"),
                        "timing_inlier_ratio": row.get("timing_inlier_ratio"),
                        "line_success_rate": row.get("line_success_rate"),
                    },
                    "approved_at": row.get("finished_at"),
                    "approved_manually": bool(result.get("approved_manually")),
                }
            )
        return records

    # -- single song ------------------------------------------------------

    def get_song_detail(self, song_id: str) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        song["has_lyrics"] = bool(song.get("lyrics"))
        song["lyrics_edited"] = bool(song.get("lyrics_edited"))
        song["metadata_edited"] = bool(song.get("metadata_edited"))
        file_path = song.get("file_path")
        song["downloaded"] = bool(
            song.get("status") == "DOWNLOADED" and file_path and Path(file_path).is_file()
        )
        playlist = self.db.get_playlist(song["playlist_id"])
        if playlist:
            song["playlist_name"] = playlist.get("name") or ""
            song["playlist_origin"] = playlist.get("origin") or "SPOTIFY"
            song["source_url"], song["_yt_id"] = self.song_source(song, playlist)
        task = self.queue.get_task(song_id)
        if task and task.get("state") in ("queued", "running"):
            song["progress"] = {
                "state": task["state"],
                "percent": task.get("percent", 0),
                "message": task.get("message") or "",
            }
        song.pop("_yt_id", None)
        return song

    # -- lyrics -----------------------------------------------------------

    def _lyrics_info(self, song_id: str, **extra: Any) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        payload = {
            "song_id": song_id,
            "lyrics": song.get("lyrics"),
            "lyrics_source": song.get("lyrics_source"),
            "lyrics_edited": bool(song.get("lyrics_edited")),
            "lyrics_offset_ms": int(song.get("lyrics_offset_ms") or 0),
            "has_lyrics": bool(song.get("lyrics")),
        }
        payload.update(extra)
        return payload

    def get_song_lyrics(self, song_id: str) -> Dict[str, Any]:
        return self._lyrics_info(song_id)

    def fetch_song_lyrics(self, song_id: str, provider: str = "auto") -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        provider = (provider or "auto").strip().lower()
        if provider not in _LYRICS_PROVIDERS:
            raise APIError(400, f"Unknown lyrics provider: {provider}", "BAD_REQUEST")
        try:
            resolved = self._lyrics_resolver.fetch(
                song.get("title") or "",
                song.get("artists") or "",
                album=song.get("album") or "",
                duration_ms=int(song.get("duration_ms") or 0),
                provider=provider,
            )
        except Exception as exc:  # noqa: BLE001 - provider/network errors
            raise APIError(502, f"Lyrics fetch failed: {exc}", "LYRICS_FAILED") from exc

        if resolved:
            lyrics, source = resolved
            if lyrics and str(lyrics).strip():
                self.db.update_song(
                    song_id,
                    lyrics=str(lyrics).strip(),
                    lyrics_source=source,
                    lyrics_edited=0,
                )
                return self._lyrics_info(song_id, found=True)

        return self._lyrics_info(song_id, found=False)

    def save_song_lyrics(
        self,
        song_id: str,
        lyrics: Optional[str],
        offset_ms: Optional[int] = None,
        edited: bool = True,
        source: Optional[str] = None,
    ) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=True)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        fields: Dict[str, Any] = {}
        if lyrics is not None:
            if not isinstance(lyrics, str):
                raise APIError(400, "Lyrics must be text.", "BAD_REQUEST")
            clean = lyrics.strip("\ufeff")
            fields["lyrics"] = clean if clean.strip() else None
            if edited:
                fields["lyrics_edited"] = 1
            if source is not None:
                source_clean = re.sub(r"[^a-zA-Z0-9_.:-]", "", str(source))[:40]
                fields["lyrics_source"] = source_clean or None
        if offset_ms is not None:
            try:
                value = int(offset_ms)
            except (TypeError, ValueError):
                raise APIError(400, "Invalid lyrics offset.", "BAD_REQUEST") from None
            fields["lyrics_offset_ms"] = max(-600000, min(600000, value))
        if not fields:
            raise APIError(400, "Nothing to save.", "BAD_REQUEST")
        self.db.update_song(song_id, **fields)
        return self._lyrics_info(song_id)

    def set_lyrics_offset(self, song_id: str, offset_ms: int) -> Dict[str, Any]:
        song = self.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        try:
            value = int(offset_ms)
        except (TypeError, ValueError):
            raise APIError(400, "Invalid lyrics offset.", "BAD_REQUEST") from None
        value = max(-600000, min(600000, value))
        self.db.update_song(song_id, lyrics_offset_ms=value)
        return self._lyrics_info(song_id)

    # -- local library search --------------------------------------------

    def search_library(self, query: str) -> Dict[str, Any]:
        needle = (query or "").strip()
        if not needle:
            return {"query": "", "playlists": [], "songs": []}
        lowered = needle.lower()
        playlists = [
            p
            for p in self.db.list_playlists()
            if lowered in (p.get("name") or "").lower()
            or lowered in (p.get("owner") or "").lower()
        ]
        like = f"%{lowered}%"
        rows = self.db.fetchall(
            """
            SELECT s.id AS song_id, s.playlist_id, s.title, s.artists, s.album,
                   s.position, s.cover_url, s.status, s.file_path, s.duration_ms,
                   p.name AS playlist_name, p.origin
            FROM songs s
            JOIN playlists p ON p.id = s.playlist_id
            WHERE LOWER(s.title) LIKE ?
               OR LOWER(s.artists) LIKE ?
               OR LOWER(COALESCE(s.album, '')) LIKE ?
            ORDER BY p.name COLLATE NOCASE, s.position ASC
            LIMIT 200
            """,
            (like, like, like),
        )
        for row in rows:
            file_path = row.get("file_path")
            row["downloaded"] = bool(
                row.get("status") == "DOWNLOADED" and file_path and Path(file_path).is_file()
            )
        return {"query": needle, "playlists": playlists, "songs": rows}

    # -- queue controls ---------------------------------------------------

    def queue_snapshot(self) -> Dict[str, Any]:
        return self.queue.snapshot()

    def pause_downloads(self) -> Dict[str, Any]:
        self.queue.pause()
        return self.queue.snapshot()

    def resume_downloads(self) -> Dict[str, Any]:
        self.queue.resume()
        return self.queue.snapshot()

    def clear_queued_downloads(self) -> Dict[str, Any]:
        canceled = self.queue.clear_queued()
        snapshot = self.queue.snapshot()
        snapshot["canceled"] = canceled
        return snapshot

    # -- diagnostics / maintenance ---------------------------------------

    def get_diagnostics(self) -> Dict[str, Any]:
        report = ghostify_dl.library_diagnostics_report()
        try:
            probe = ghostify_dl.boot_probe()
        except Exception as exc:  # noqa: BLE001
            probe = {"error": str(exc)}
        ffmpeg_found = bool(
            shutil.which(self.ffmpeg_path)
            or (Path(self.ffmpeg_path).is_file() if self.ffmpeg_path else False)
        )
        storage = self._storage_dir()
        try:
            usage = shutil.disk_usage(storage)
            disk = {
                "total": usage.total,
                "used": usage.used,
                "free": usage.free,
            }
        except OSError:
            disk = None
        js_runtime = {
            "configured_path": os.environ.get("GHOSTIFY_JS_RUNTIME") or "",
            "deno": shutil.which("deno") or "",
            "node": shutil.which("node") or "",
            "bun": shutil.which("bun") or "",
            "qjs": shutil.which("qjs") or "",
        }
        js_runtime["available"] = any(
            js_runtime[key] for key in ("configured_path", "deno", "node", "bun", "qjs")
        )
        return {
            **report,
            "boot_probe": probe,
            "ffmpeg": {"path": self.ffmpeg_path, "available": ffmpeg_found},
            "js_runtime": js_runtime,
            "storage_dir": str(storage),
            "disk": disk,
            "queue": self.queue.snapshot(),
            "settings": self.get_settings(),
        }

    def cleanup_temp(self, age_seconds: float = 0.0) -> int:
        downloader = None
        try:
            bitrate = int(self.get_settings().get("default_bitrate") or "320")
            downloader = ghostify_dl.make_downloader(
                str(self._storage_dir()),
                bitrate,
                _DEFAULT_TEMPLATE,
                self.ffmpeg_path,
                lyrics_providers=[],
            )
            return int(ghostify_dl.cleanup_temp(downloader, float(age_seconds)))
        except Exception as exc:  # noqa: BLE001
            raise APIError(500, f"Could not clean temporary files: {exc}", "CLEANUP_FAILED") from exc
        finally:
            if downloader is not None:
                try:
                    ghostify_dl.shutdown(downloader)
                except Exception:  # noqa: BLE001
                    pass

    def get_song_file(self, song_id: str) -> tuple[Path, Dict[str, Any]]:
        song = self.db.get_song(song_id, include_lyrics=False)
        if song is None:
            raise APIError(404, "Song not found.", "NOT_FOUND")
        path = song.get("file_path")
        if not path or not Path(path).is_file():
            raise APIError(404, "Audio file is not available on disk.", "FILE_MISSING")
        return Path(path), song
