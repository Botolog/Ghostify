#!/usr/bin/env python3
"""Tiny stdlib HTTP server for the Ghostify web UI.

Run from the repository root:

    python webui/server.py

Everything under /api/ calls into GhostifyWebApp (webui/backend.py), which in
turn imports the existing app Python backend (ghostify_dl.py).
"""

from __future__ import annotations

import argparse
import json
import mimetypes
import os
import re
import sys
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, Optional
from urllib.parse import parse_qs, unquote, urlparse

from backend import APIError, GhostifyWebApp, WEBUI_DIR

STATIC_DIR = WEBUI_DIR / "static"

_CONTENT_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".ico": "image/x-icon",
}


class GhostifyHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True
    app: GhostifyWebApp


class GhostifyHandler(BaseHTTPRequestHandler):
    server: GhostifyHTTPServer
    protocol_version = "HTTP/1.1"

    # -- HTTP verbs -------------------------------------------------------

    def do_GET(self) -> None:
        self._handle("GET")

    def do_HEAD(self) -> None:
        self._handle("HEAD")

    def do_POST(self) -> None:
        self._handle("POST")

    def do_PUT(self) -> None:
        self._handle("PUT")

    def do_PATCH(self) -> None:
        self._handle("PATCH")

    def do_DELETE(self) -> None:
        self._handle("DELETE")

    def do_OPTIONS(self) -> None:
        self._send_bytes(
            204,
            b"",
            extra_headers={
                "Access-Control-Allow-Origin": "*",
                "Access-Control-Allow-Methods": "GET,POST,PUT,PATCH,DELETE,OPTIONS",
                "Access-Control-Allow-Headers": "Content-Type",
            },
        )

    # -- shared request machinery ----------------------------------------

    def _handle(self, method: str) -> None:
        parsed = urlparse(self.path)
        path = unquote(parsed.path)
        query = parse_qs(parsed.query)
        try:
            if path.startswith("/api/"):
                self._handle_api(method, path, query)
                return
            if method in ("GET", "HEAD"):
                self._serve_static(path, head=(method == "HEAD"))
                return
            self._send_json(405, {"error": "Method not allowed", "code": "METHOD_NOT_ALLOWED"})
        except APIError as exc:
            self._send_json(exc.status, exc.to_dict())
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as exc:  # noqa: BLE001 - keep the server alive
            traceback.print_exc()
            try:
                self._send_json(500, {"error": f"Internal error: {exc}", "code": "INTERNAL"})
            except Exception:  # noqa: BLE001
                pass

    def _read_json(self, required: bool = True) -> Dict[str, Any]:
        length_header = self.headers.get("Content-Length")
        if not length_header:
            if required:
                return {}
            return {}
        try:
            length = int(length_header)
        except ValueError:
            raise APIError(400, "Invalid Content-Length.", "BAD_REQUEST") from None
        if length < 0 or length > 20 * 1024 * 1024:
            raise APIError(413, "Request body too large.", "TOO_LARGE")
        if length == 0:
            return {}
        raw = self.rfile.read(length)
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            raise APIError(400, "Request body must be valid JSON.", "BAD_REQUEST") from None
        if not isinstance(data, dict):
            raise APIError(400, "Request body must be a JSON object.", "BAD_REQUEST")
        return data

    def _send_bytes(
        self,
        status: int,
        payload: bytes,
        content_type: str = "application/octet-stream",
        extra_headers: Optional[Dict[str, str]] = None,
        head: bool = False,
    ) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("X-Content-Type-Options", "nosniff")
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        if not head and payload:
            try:
                self.wfile.write(payload)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def _send_json(self, status: int, payload: Any) -> None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self._send_bytes(
            status,
            data,
            "application/json; charset=utf-8",
            {"Cache-Control": "no-store"},
            head=(self.command == "HEAD"),
        )

    # -- static files -----------------------------------------------------

    def _serve_static(self, path: str, head: bool = False) -> None:
        if path in ("/", "/index.html"):
            rel = "index.html"
        elif path.startswith("/static/"):
            rel = path[len("/static/"):]
        else:
            # Friendly direct paths like /app.js
            rel = path.lstrip("/")
        if rel == "favicon.ico":
            self._send_bytes(204, b"", "image/x-icon", head=head)
            return
        static_root = STATIC_DIR.resolve()
        target = (static_root / rel).resolve()
        try:
            target.relative_to(static_root)
        except ValueError:
            self._send_json(404, {"error": "Not found", "code": "NOT_FOUND"})
            return
        if not target.is_file():
            self._send_json(404, {"error": "Not found", "code": "NOT_FOUND"})
            return
        suffix = target.suffix.lower()
        content_type = _CONTENT_TYPES.get(suffix) or mimetypes.guess_type(str(target))[0] or "application/octet-stream"
        try:
            data = target.read_bytes()
        except OSError as exc:
            self._send_json(500, {"error": str(exc), "code": "IO"})
            return
        self._send_bytes(
            200,
            data,
            content_type,
            {"Cache-Control": "no-cache"},
            head=head,
        )

    # -- audio streaming --------------------------------------------------

    def _serve_stream(self, song_id: str, head: bool = False) -> None:
        app = self.server.app
        try:
            path, _song = app.get_song_file(song_id)
        except APIError as exc:
            self._send_json(exc.status, exc.to_dict())
            return

        try:
            size = path.stat().st_size
        except OSError as exc:
            self._send_json(500, {"error": str(exc), "code": "IO"})
            return

        start = 0
        end = size - 1
        partial = False
        range_header = self.headers.get("Range")
        if range_header and range_header.startswith("bytes=") and "," not in range_header:
            spec = range_header[len("bytes="):].strip()
            match = re.match(r"^(\d*)-(\d*)$", spec)
            if match:
                start_s, end_s = match.groups()
                if start_s == "" and end_s != "":
                    # Suffix range: last N bytes.
                    suffix = int(end_s)
                    start = max(0, size - suffix)
                    end = size - 1
                else:
                    start = int(start_s) if start_s else 0
                    end = int(end_s) if end_s else size - 1
                if start > end or start >= size or end < 0:
                    self._send_bytes(
                        416,
                        b"",
                        "audio/mpeg",
                        {"Content-Range": f"bytes */{size}"},
                        head=head,
                    )
                    return
                end = min(end, size - 1)
                partial = True

        length = max(0, end - start + 1)
        ctype = _CONTENT_TYPES.get(path.suffix.lower()) or mimetypes.guess_type(str(path))[0] or "audio/mpeg"
        if ctype.startswith("text/") or ctype == "application/octet-stream":
            ctype = "audio/mpeg"

        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        self.send_header("Cache-Control", "private, max-age=3600")
        self.send_header("X-Content-Type-Options", "nosniff")
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()

        if head or length <= 0:
            return

        try:
            with path.open("rb") as fh:
                fh.seek(start)
                remaining = length
                while remaining > 0:
                    chunk = fh.read(min(64 * 1024, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except OSError:
            pass

    # -- API routing ------------------------------------------------------

    def _handle_api(self, method: str, path: str, query: Dict[str, Any]) -> None:
        app = self.server.app
        parts = [p for p in path.strip("/").split("/") if p]
        # parts[0] == "api"
        rest = parts[1:]
        body = self._read_json() if method in ("POST", "PUT", "PATCH") else {}
        q = lambda key, default="": (query.get(key) or [default])[0]

        if method == "GET" and rest == ["health"]:
            self._send_json(200, {"ok": True, "name": "Ghostify Web", "version": "1.0"})
            return

        # ---- LRCLIB backend status (local SQLite wrapper vs online)
        if method == "GET" and rest in (["lrclib", "status"], ["lrclib", "backend"]):
            self._send_json(200, app.get_lrclib_backend_status())
            return

        # ---- background missing-lyrics collector (all lyricless songs)
        if method == "GET" and rest in (["lyrics", "collect-missing"], ["lyrics", "collect-missing", "status"]):
            self._send_json(200, app.get_collect_missing_lyrics_status())
            return
        if method == "POST" and rest in (["lyrics", "collect-missing"], ["lyrics", "collect-missing", "start"]):
            self._send_json(
                200,
                app.start_collect_missing_lyrics(
                    downloaded_only=bool(body.get("downloaded_only", False))
                ),
            )
            return
        if method == "POST" and rest == ["lyrics", "collect-missing", "pause"]:
            self._send_json(200, app.pause_collect_missing_lyrics())
            return
        if method == "POST" and rest == ["lyrics", "collect-missing", "resume"]:
            self._send_json(200, app.resume_collect_missing_lyrics())
            return
        if method == "POST" and rest == ["lyrics", "collect-missing", "cancel"]:
            self._send_json(200, app.cancel_collect_missing_lyrics())
            return

        # ---- settings
        if method == "GET" and rest == ["settings"]:
            self._send_json(200, app.get_settings())
            return
        if method in ("PUT", "POST") and rest == ["settings"]:
            self._send_json(200, app.update_settings(body))
            return

        # ---- playlists collection
        if method == "GET" and rest == ["playlists"]:
            self._send_json(200, {"playlists": app.list_playlists()})
            return
        if method == "POST" and rest == ["playlists", "preview"]:
            url = str(body.get("url") or "").strip()
            self._send_json(200, app.preview_playlist(url))
            return
        if method == "POST" and rest == ["playlists"]:
            url = str(body.get("url") or "").strip()
            auto = body.get("auto_download")
            if auto is not None:
                auto = bool(auto)
            self._send_json(201, app.add_playlist(url, auto_download=auto))
            return

        # ---- playlist item
        if len(rest) >= 2 and rest[0] == "playlists":
            playlist_id = rest[1]
            tail = rest[2:]

            if method == "GET" and not tail:
                self._send_json(200, app.get_playlist_detail(playlist_id))
                return
            if method == "PATCH" and not tail:
                self._send_json(200, app.rename_playlist(playlist_id, str(body.get("name") or "")))
                return
            if method == "DELETE" and not tail:
                self._send_json(200, app.delete_playlist(playlist_id))
                return
            if method == "POST" and tail == ["download"]:
                queued = app.download_all(playlist_id)
                self._send_json(200, {"queued": queued, "playlist": app.get_playlist_detail(playlist_id)})
                return
            if method == "POST" and tail == ["sync"]:
                summary = app.sync_playlist(playlist_id)
                summary["playlist"] = app.get_playlist_detail(playlist_id)
                self._send_json(200, summary)
                return
            if method == "POST" and tail == ["sort"]:
                field = str(body.get("field") or "position")
                direction = str(body.get("direction") or "asc")
                self._send_json(200, app.sort_playlist(playlist_id, field, direction))
                return

        # ---- songs
        if len(rest) >= 2 and rest[0] == "songs":
            song_id = rest[1]
            tail = rest[2:]

            if method == "GET" and not tail:
                self._send_json(200, app.get_song_detail(song_id))
                return
            if method == "PATCH" and not tail:
                self._send_json(
                    200,
                    app.update_song_metadata(
                        song_id,
                        title=body.get("title"),
                        artists=body.get("artists"),
                        album=body.get("album"),
                    ),
                )
                return
            if method == "DELETE" and not tail:
                self._send_json(200, app.delete_song(song_id))
                return
            if method == "POST" and tail == ["download"]:
                self._send_json(200, {"task": app.download_song(song_id)})
                return
            if method == "POST" and tail == ["move"]:
                self._send_json(200, app.move_song(song_id, body.get("to_index", 0)))
                return
            if method == "POST" and tail == ["rigid-align"]:
                self._send_json(200, app.rigid_align_song(song_id, body.get("lines")))
                return
            if method == "POST" and tail == ["nonrigid-align"]:
                self._send_json(200, app.nonrigid_align_song(song_id, body.get("lines")))
                return
            if method == "POST" and tail == ["generate-lyrics"]:
                self._send_json(
                    201,
                    app.generate_song_lyrics(
                        song_id,
                        language=str(body.get("language") or "auto"),
                        force=bool(body.get("force", True)),
                        reference_provider=str(body.get("provider") or "auto"),
                    ),
                )
                return
            if method == "GET" and tail == ["generation"]:
                self._send_json(200, app.get_song_generation(song_id))
                return
            if method == "GET" and tail == ["lyrics"]:
                self._send_json(200, app.get_song_lyrics(song_id))
                return
            if method == "POST" and tail == ["lyrics", "fetch"]:
                provider = str(body.get("provider") or "auto")
                self._send_json(200, app.fetch_song_lyrics(song_id, provider))
                return
            if method == "PUT" and tail == ["lyrics"]:
                self._send_json(
                    200,
                    app.save_song_lyrics(
                        song_id,
                        body.get("lyrics"),
                        offset_ms=body.get("offset_ms"),
                        edited=bool(body.get("edited", True)),
                        source=body.get("source"),
                    ),
                )
                return
            if method in ("PUT", "POST") and tail == ["lyrics", "offset"]:
                self._send_json(200, app.set_lyrics_offset(song_id, body.get("offset_ms", 0)))
                return

        # ---- audio stream
        if method in ("GET", "HEAD") and len(rest) == 2 and rest[0] == "stream":
            self._serve_stream(rest[1], head=(method == "HEAD"))
            return

        # ---- download queue
        if method == "GET" and rest == ["queue"]:
            self._send_json(200, app.queue_snapshot())
            return
        if method == "POST" and rest == ["queue", "pause"]:
            self._send_json(200, app.pause_downloads())
            return
        if method == "POST" and rest == ["queue", "resume"]:
            self._send_json(200, app.resume_downloads())
            return
        if method == "POST" and rest == ["queue", "clear"]:
            self._send_json(200, app.clear_queued_downloads())
            return

        # ---- GPU lyric generation queue
        if method == "GET" and rest == ["asr", "status"]:
            self._send_json(200, app.get_asr_status())
            return
        if method == "POST" and rest == ["asr", "pause"]:
            self._send_json(200, app.pause_asr())
            return
        if method == "POST" and rest == ["asr", "resume"]:
            self._send_json(200, app.resume_asr())
            return
        if method == "POST" and rest == ["asr", "clear-pending"]:
            self._send_json(200, app.clear_asr_pending())
            return
        if method == "POST" and rest == ["asr", "unload"]:
            self._send_json(200, app.unload_asr_worker())
            return
        if method == "POST" and rest == ["asr", "generate-all"]:
            self._send_json(
                200,
                app.generate_all_lyrics(
                    language=str(body.get("language") or "auto"),
                    force=bool(body.get("force", False)),
                    retry_errors=bool(body.get("retry_errors", True)),
                ),
            )
            return
        if method == "GET" and rest == ["asr", "results"]:
            self._send_json(200, app.list_asr_results())
            return

        # ---- auto alignment dataset generation
        if method == "GET" and rest == ["auto-align", "status"]:
            self._send_json(200, app.get_auto_align_status())
            return
        if method == "POST" and rest == ["auto-align", "pause"]:
            self._send_json(200, app.pause_auto_align())
            return
        if method == "POST" and rest == ["auto-align", "resume"]:
            self._send_json(200, app.resume_auto_align())
            return
        if method == "POST" and rest == ["auto-align", "clear-pending"]:
            self._send_json(200, app.clear_auto_align_pending())
            return
        if method == "POST" and rest in (["auto-align", "reset"], ["auto-align", "reset-all"]):
            self._send_json(200, app.reset_auto_align_dataset())
            return
        if method == "POST" and rest == ["auto-align", "enqueue-all"]:
            self._send_json(
                200,
                app.enqueue_all_auto_align(
                    only_with_lyrics=bool(body.get("only_with_lyrics", True)),
                    force=bool(body.get("force", False)),
                    retry_rejected=bool(body.get("retry_rejected", False)),
                    mode=str(body.get("mode") or "rigid"),
                    fetch_missing_lyrics=bool(body.get("fetch_missing_lyrics", False)),
                ),
            )
            return
        if method == "POST" and rest == ["auto-align", "retry-rejected"]:
            self._send_json(
                200,
                app.retry_rejected_auto_align(
                    mode=str(body.get("mode")) if body.get("mode") else None
                ),
            )
            return
        if method == "GET" and rest == ["auto-align", "tasks"]:
            self._send_json(
                200,
                app.list_auto_align_tasks(
                    status=q("status", "all"),
                    limit=q("limit", "60"),
                    offset=q("offset", "0"),
                    query=q("q", ""),
                ),
            )
            return
        if method == "GET" and rest == ["auto-align", "export"]:
            self._send_json(200, {"records": app.export_auto_align_approved()})
            return
        if len(rest) >= 3 and rest[0] == "auto-align" and rest[1] == "songs":
            song_id = rest[2]
            tail = rest[3:]
            if method == "GET" and not tail:
                self._send_json(200, app.get_auto_align_detail(song_id))
                return
            if method == "POST" and tail == ["enqueue"]:
                self._send_json(
                    200,
                    app.enqueue_auto_align_song(
                        song_id,
                        force=bool(body.get("force", True)),
                        retry_rejected=bool(body.get("retry_rejected", True)),
                        mode=str(body.get("mode") or "rigid"),
                    ),
                )
                return
            if method == "POST" and tail == ["approve"]:
                self._send_json(
                    200,
                    app.approve_auto_align_song(song_id, body.get("delta_ms")),
                )
                return
            if method == "POST" and tail == ["reject"]:
                self._send_json(
                    200,
                    app.reject_auto_align_song(song_id, body.get("reason")),
                )
                return

        # ---- search
        if method == "GET" and rest == ["search"]:
            self._send_json(200, app.search_library(q("q")))
            return

        # ---- diagnostics / maintenance
        if method == "GET" and rest == ["diagnostics"]:
            self._send_json(200, app.get_diagnostics())
            return
        if method == "POST" and rest == ["maintenance", "cleanup"]:
            try:
                age = float(body.get("age_seconds", 0.0))
            except (TypeError, ValueError):
                raise APIError(400, "age_seconds must be a number.", "BAD_REQUEST") from None
            removed = app.cleanup_temp(age)
            self._send_json(200, {"removed": removed})
            return

        raise APIError(404, "Unknown API endpoint.", "NOT_FOUND")

    def log_message(self, fmt: str, *args: Any) -> None:
        # Keep request logs short and on stderr.
        sys.stderr.write("[ghostify-web] %s - %s\n" % (self.address_string(), fmt % args))


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Ghostify local web UI server")
    parser.add_argument("--host", default="127.0.0.1", help="Bind address (default 127.0.0.1)")
    parser.add_argument("--port", type=int, default=8765, help="Port (default 8765)")
    parser.add_argument(
        "--data-dir",
        default=os.environ.get("GHOSTIFY_WEB_DATA", str(Path.home() / ".ghostify-web")),
        help="Directory for the SQLite DB and default music storage",
    )
    parser.add_argument(
        "--music-dir",
        default=os.environ.get("GHOSTIFY_WEB_MUSIC"),
        help="Override the music download directory",
    )
    args = parser.parse_args(argv)

    data_dir = Path(args.data_dir).expanduser()
    music_dir = Path(args.music_dir).expanduser() if args.music_dir else None
    app = GhostifyWebApp(data_dir=data_dir, music_dir=music_dir)

    server = GhostifyHTTPServer((args.host, args.port), GhostifyHandler)
    server.app = app
    shown_host = "localhost" if args.host in ("0.0.0.0", "::") else args.host
    print(f"Ghostify web UI: http://{shown_host}:{args.port}")
    print(f"Library database: {data_dir / 'ghostify.db'}")
    print(f"Music storage:    {app.get_settings()['storage_dir']}")
    print("Press Ctrl+C to stop.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping...")
    finally:
        server.server_close()
        app.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
