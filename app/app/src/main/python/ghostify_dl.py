"""ghostify_dl — Ghostify Python bridge module (metadata fetch + track download).

Lives in Chaquopy's ``src/main/python`` directory and is imported in-process by
the Kotlin bridges (``PlaylistMetadataBridge`` / ``TrackDownloadBridge``) via
``Python.getInstance().getModule("ghostify_dl")``.

Merged from three component deliverables:
 * python-runtime  — interpreter boot probes + PATH prepending for ffmpeg;
 * metadata-fetch  — ``fetch_playlist`` (public Spotify playlist metadata);
 * track-download  — ``TrackDownloader`` (single-track spotdl downloads).

Design notes
------------
* ``spotdl`` and its dependencies are imported lazily and cached: interpreter
  boot stays fast and a broken spotdl install never prevents the app from
  booting (T-026).
* ``prepend_path`` extends ``os.environ["PATH"]`` so the bundled static
  ``ffmpeg`` (see ``FfmpegLocator``) is found by the ``subprocess`` calls
  spotdl makes (T-025).
* ``_select_yt_id`` keeps the deterministic first-result id. The advisory
  ``jev_selector`` (OpenRouter JEV) is intentionally disabled via the
  ``_JEV_RUNTIME_ENABLED`` master gate, so no OpenRouter request is ever
  made and downloads never depend on it.
* Every failure is surfaced as a typed exception whose ``str()`` is
  ``"<CODE>: <message>"`` (``GhostifyError`` for fetches,
  ``TrackDownloadError`` for downloads) so the Kotlin bridges can recover a
  stable machine-readable token from the Chaquopy exception text.
* The module is designed to run identically under Chaquopy on Android and under
  plain CPython (the component test-suites in ``tests/python`` exercise this
  exact file). A :class:`TrackDownloader` instance is *not* thread-safe: create
  one per worker and drive it from a single thread. The Kotlin wrapper enforces
  this by serialising all calls on a single lock.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import shutil
import sys
import threading
import time
import types
import unicodedata
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple, Union

from ghostify_consts import (
    DEFAULT_TIMEOUT as _CONST_DEFAULT_TIMEOUT,
    FALLBACK_SEARCH_LIMIT,
    FFMPEG_PROBE_TIMEOUT,
    GHOSTIFY_SEARCH_LIMIT,
    LYRICS_CONNECT_TIMEOUT,
    LYRICS_READ_TIMEOUT,
    PER_TRACK_YT_TIMEOUT as _CONST_PER_TRACK_YT_TIMEOUT,
    TEMP_SWEEP_AGE as _CONST_TEMP_SWEEP_AGE,
    DURATION_TOLERANCE as _CONST_DURATION_TOLERANCE,
    VIEWS_LOOKUP_MAX_BUDGET,
    VIEWS_LOOKUP_MIN_BUDGET,
    YT_CONCURRENCY as _CONST_YT_CONCURRENCY,
    YT_RESOLVE_RETRIES,
    YT_RETRY_BACKOFF_BASE,
    YT_POOL_BACKOFF_CAP as _CONST_YT_POOL_BACKOFF_CAP,
    YT_POOL_BACKOFF_BASE as _CONST_YT_POOL_BACKOFF_BASE,
)

logger = logging.getLogger("ghostify_dl")

_MODULES: Dict[str, Any] = {}

#: Path to a bundled JavaScript runtime (QuickJS `qjs`) configured at app boot.
#: yt-dlp 2026.x needs a JS runtime to solve YouTube's n/sig challenges.
_JS_RUNTIME_PATH: Optional[str] = None


def configure_js_runtime(path: Any) -> Dict[str, Any]:
    """Record the bundled JS runtime executable used by yt-dlp.

    Called from Kotlin after the APK's native library directory is available.
    Returns a small status dict so the caller can log/diagnose; never raises.
    """
    global _JS_RUNTIME_PATH
    try:
        candidate = os.path.abspath(str(path)) if path else ""
    except Exception:  # noqa: BLE001 - diagnostics only
        candidate = ""
    if candidate and os.path.isfile(candidate) and os.access(candidate, os.X_OK):
        _JS_RUNTIME_PATH = candidate
        logger.info("Configured YouTube JS runtime: %s", candidate)
        return {"configured": True, "path": candidate}
    _JS_RUNTIME_PATH = None
    logger.warning("YouTube JS runtime not configured (path=%r)", candidate)
    return {"configured": False, "path": candidate}


def _js_runtime_ytdlp_options() -> Dict[str, Any]:
    """yt-dlp options selecting the configured QuickJS runtime, or {}."""
    if not _JS_RUNTIME_PATH:
        return {}
    return {"js_runtimes": {"quickjs": {"path": _JS_RUNTIME_PATH}}}


def _js_runtime_ytdlp_args(yt_dlp_args: Optional[str]) -> str:
    """Append yt-dlp's ``--js-runtimes quickjs:<path>`` when configured."""
    args = (yt_dlp_args or "").strip()
    if not _JS_RUNTIME_PATH or "--js-runtimes" in args:
        return args
    flag = f"--js-runtimes quickjs:{_JS_RUNTIME_PATH}"
    return f"{args} {flag}".strip()


def _patch_chaquopy_asset_path() -> bool:
    """Make Chaquopy 17's ``AssetPath`` an ``os.PathLike``.

    Chaquopy serves packaged Python from APK assets, so
    ``importlib.resources.files()`` returns a Chaquopy ``AssetPath`` which is
    deliberately *not* an ``os.PathLike``. Packages that hand those objects to
    ``os.path`` functions break with ``TypeError: expected str, bytes or
    os.PathLike object, not AssetPath``. The first offender in our chain is
    pykakasi (``spotdl.utils.formatter`` runs ``pykakasi.kakasi()`` at import,
    which loads dictionaries via ``os.path.join(files("pykakasi") / "data",
    name)``). Giving the class an ``__fspath__`` lets ``os.path`` coerce it to
    the real on-disk path — Chaquopy extracts data files, so that path exists.
    """
    try:
        from java.android import importer
    except Exception:  # pragma: no cover - plain CPython host
        return False
    cls = getattr(importer, "AssetPath", None)
    if cls is None or getattr(cls, "__fspath__", None) is not None:
        return False
    cls.__fspath__ = lambda self: str(self)  # type: ignore[attr-defined]
    return True


_patched_asset_path = _patch_chaquopy_asset_path()
if _patched_asset_path:
    logger.debug("Patched Chaquopy AssetPath with __fspath__")


def _import(name):
    """Import *name* once and cache the module object."""
    module = _MODULES.get(name)
    if module is None:
        module = __import__(name, fromlist=["*"])
        _MODULES[name] = module
    return module


# ---------------------------------------------------------------------------
# Interpreter boot helpers (from python-runtime).
# ---------------------------------------------------------------------------


def prepend_path(directory):
    """Prepend *directory* to ``os.environ["PATH"]`` (idempotent).

    The bundled static ffmpeg binary is copied to ``filesDir/ffmpeg`` and that
    directory is added to PATH here, so spotdl's ``subprocess`` / ``shutil.which``
    resolves ``ffmpeg`` by name (T-025).
    """
    directory = os.path.abspath(directory)
    current = os.environ.get("PATH", "")
    parts = [p for p in current.split(os.pathsep) if p]
    if directory not in parts:
        os.environ["PATH"] = directory + os.pathsep + current
    return {"path": os.environ["PATH"], "ffmpeg": _which_ffmpeg()}


def boot_probe():
    """Interpreter self-check used by the boot tests (T-022..T-024)."""
    import platform

    return {
        "python_version": platform.python_version(),
        "platform": platform.platform(),
        "machine": platform.machine(),
        "pid": os.getpid(),
        "thread": threading.current_thread().name,
        "home": os.environ.get("HOME", ""),
        "has_ffmpeg": _which_ffmpeg() is not None,
    }


def _which_ffmpeg():
    return shutil.which("ffmpeg")


def import_spotdl():
    """Import spotdl; raises on failure. Cached across calls (T-026)."""
    module = _import("spotdl")
    return {
        "module": "spotdl",
        "version": getattr(module, "__version__", "unknown"),
    }


def ffmpeg_probe():
    """Run a trivial ffmpeg conversion and report the output size (T-025).

    Requires the bundled static ffmpeg to include libmp3lame (the codec spotdl
    uses for MP3 output); validated in the Phase-0 spike.
    """
    import subprocess
    import tempfile

    ffmpeg = _which_ffmpeg()
    if ffmpeg is None:
        raise RuntimeError("ffmpeg not found on PATH")
    out_dir = tempfile.mkdtemp(prefix="ghostify_ffmpeg_")
    out_path = os.path.join(out_dir, "tone.mp3")
    command = [
        ffmpeg,
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=440:duration=1",
        "-c:a",
        "libmp3lame",
        "-b:a",
        "128k",
        out_path,
    ]
    proc = subprocess.run(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=FFMPEG_PROBE_TIMEOUT,
    )
    if proc.returncode != 0:
        detail = proc.stderr.decode("utf-8", "replace") if proc.stderr else ""
        raise RuntimeError("ffmpeg probe failed rc=%d: %s" % (proc.returncode, detail))
    return {
        "converted": True,
        "bytes": os.path.getsize(out_path),
        "ffmpeg": ffmpeg,
    }


# ---------------------------------------------------------------------------
# Typed error model (metadata fetch) — stable wire contract with the Kotlin
# PlaylistMetadataBridge.
# ---------------------------------------------------------------------------

ERR_NO_NETWORK = "NO_NETWORK"
ERR_RATE_LIMITED = "RATE_LIMITED"
ERR_PRIVATE = "PRIVATE"
ERR_TIMEOUT = "TIMEOUT"
ERR_NOT_FOUND = "NOT_FOUND"
ERR_UNKNOWN = "UNKNOWN"

_ERROR_CODES = frozenset(
    {
        ERR_NO_NETWORK,
        ERR_RATE_LIMITED,
        ERR_PRIVATE,
        ERR_TIMEOUT,
        ERR_NOT_FOUND,
        ERR_UNKNOWN,
    }
)

_PUBLIC_ONLY_MESSAGE = "This playlist is private. Only public playlists are supported."


class GhostifyError(Exception):
    """Typed bridge failure. ``str()`` is ``"<CODE>: <message>"``."""

    def __init__(self, code: str, message: str) -> None:
        if code not in _ERROR_CODES:
            raise ValueError(f"Unknown error code: {code}")
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message

    def __str__(self) -> str:  # pragma: no cover - trivial
        return f"{self.code}: {self.message}"


# ---------------------------------------------------------------------------
# Typed error model (track download) — stable wire contract with the Kotlin
# TrackDownloadBridge.
# ---------------------------------------------------------------------------


class ErrorKind:
    """Stable machine-readable failure kinds the Kotlin side maps to messages."""

    NO_TRACK = "NO_TRACK"
    METADATA_FAILED = "METADATA_FAILED"
    SEARCH_FAILED = "SEARCH_FAILED"
    AUDIO_UNAVAILABLE = "AUDIO_UNAVAILABLE"
    CONVERSION_FAILED = "CONVERSION_FAILED"
    TAGGING_FAILED = "TAGGING_FAILED"
    VALIDATION_FAILED = "VALIDATION_FAILED"
    IO = "IO"
    INTERRUPTED = "INTERRUPTED"
    DEPENDENCY = "DEPENDENCY"
    UNKNOWN = "UNKNOWN"


class TrackDownloadError(Exception):
    """Raised for every download failure with a stable, machine-readable kind."""

    def __init__(self, kind: str, message: str):
        self.kind = kind
        self.message = message
        super().__init__(f"{kind}: {message}")

    def to_dict(self) -> Dict[str, Any]:
        return {"error_type": self.kind, "error": self.message}


# ---------------------------------------------------------------------------
# Defaults (metadata fetch). Canonical values live in ghostify_consts.
# ---------------------------------------------------------------------------

DEFAULT_TIMEOUT = _CONST_DEFAULT_TIMEOUT
DEFAULT_RESOLVE_YT = True
DEFAULT_PER_TRACK_YT_TIMEOUT = _CONST_PER_TRACK_YT_TIMEOUT
YT_CONCURRENCY = _CONST_YT_CONCURRENCY
YT_POOL_BACKOFF_CAP = _CONST_YT_POOL_BACKOFF_CAP
YT_POOL_BACKOFF_BASE = _CONST_YT_POOL_BACKOFF_BASE
_yt_semaphore = threading.Semaphore(YT_CONCURRENCY)

_PLAYLIST_ID_PATTERN = re.compile(r"^[A-Za-z0-9]{1,64}$")
_PLAYLIST_REF_PATTERN = re.compile(
    r"(?:open\.spotify\.com/playlist/|spotify:playlist:)([A-Za-z0-9]{1,64})"
)
_VIDEO_ID_PATTERN = re.compile(r"[?&]v=([A-Za-z0-9_-]{11})")

# ---------------------------------------------------------------------------
# JEV runtime gate (intentionally disabled).
# ---------------------------------------------------------------------------
# JEV stays fully in-tree (jev_selector.py, helpers, tests, demo display)
# but is never consulted: the master gate below is False and
# _is_jev_runtime_enabled() always returns False, so _select_yt_id and
# compare_yt_selection keep the deterministic first-result id without
# importing/calling jev_selector and without any network I/O. This also
# covers the demo tooling, which reaches JEV only through
# compare_yt_selection. Re-enabling requires an intentional code change
# here AND in jev_selector (see its own _JEV_RUNTIME_ENABLED gate);
# setting OPENROUTER_API_KEY / GHOSTIFY_JEV_ENABLED alone must not
# re-enable it.
_JEV_RUNTIME_ENABLED = False


def _is_jev_runtime_enabled() -> bool:
    """Master JEV gate — always False while JEV is intentionally disabled."""
    return False

# ---------------------------------------------------------------------------
# Module-level state (guarded).
# ---------------------------------------------------------------------------

_client_lock = threading.Lock()
_client_initialized = False
_fetch_lock = threading.Lock()
_yt_provider_lock = threading.Lock()
_yt_provider = None  # type: Optional[Any]
_worker_local = threading.local()


# ---------------------------------------------------------------------------
# Shared Spotify client.
# ---------------------------------------------------------------------------
#
# spotdl's SpotifyClient refuses to run more than once per process, yet a
# long-lived app legitimately builds several downloaders and issues fetches.
# The whole module therefore initialises the shared client exactly once.

_spotify_client_ready = False


def _ensure_spotify_client(
    client_id: Optional[str] = None, client_secret: Optional[str] = None
) -> None:
    """Initialise spotdl's global Spotify client exactly once, if needed.

    Public Spotify metadata endpoints need no credentials (v1 "public playlists
    only" model). Safe to call from any number of downloaders and from the
    playlist-fetch path.
    """
    global _spotify_client_ready
    if _spotify_client_ready:
        return
    try:
        from spotdl.utils.spotify import SpotifyClient, SpotifyError

        try:
            SpotifyClient()
        except SpotifyError:
            try:
                SpotifyClient.init(
                    client_id=client_id, client_secret=client_secret, no_cache=True
                )
            except SpotifyError:
                # Lost an init race with a concurrent component; the client must
                # exist now, otherwise re-raise below.
                SpotifyClient()
        _spotify_client_ready = True
    except ImportError:
        # Fall back to spotdl's public `SpotifyClient` entry point.
        from spotdl import SpotifyClient

        SpotifyClient.init(
            client_id=client_id, client_secret=client_secret, no_cache=True
        )
        _spotify_client_ready = True


# ===========================================================================
# METADATA FETCH  (fetch_playlist)
# ===========================================================================

# ---------------------------------------------------------------------------
# Wall-clock deadline helper.
# ---------------------------------------------------------------------------


def _call_with_deadline(timeout: Optional[float], func: Callable, *args: Any) -> Any:
    """Run ``func`` with a hard wall-clock deadline.

    On expiry a typed GhostifyError(TIMEOUT) is raised immediately; the worker
    thread keeps running in the background (Python cannot cancel in-flight
    sockets/requests) but its result is discarded. The worker is a daemon
    thread so it never blocks interpreter shutdown.
    """
    if timeout is None or timeout <= 0:
        return func(*args)

    box: Dict[str, Any] = {}
    done = threading.Event()

    def runner() -> None:
        try:
            box["result"] = func(*args)
        except BaseException as exc:  # noqa: BLE001 - capture every error type
            box["error"] = exc
        finally:
            done.set()

    thread = threading.Thread(target=runner, name="ghostify-dl-worker", daemon=True)
    thread.start()
    done.wait(timeout)
    if not done.is_set():
        raise GhostifyError(
            ERR_TIMEOUT, f"Playlist fetch timed out after {timeout:.0f}s."
        )
    if "error" in box:
        raise box["error"]  # type: ignore[misc]
    return box["result"]


# ---------------------------------------------------------------------------
# Pooled-branch retry helper (exponential backoff, capped total budget).
# ---------------------------------------------------------------------------


def _is_retryable_pool_error(exc: BaseException) -> bool:
    """Return True when a pooled-branch failure is worth retrying.

    Retryable: Timeout (incl. ``GhostifyError(TIMEOUT)`` from
    :func:`_call_with_deadline`), HTTP 429 / 5xx, ``ConnectionError``,
    ``YTMusicServerError`` / yt-dlp ``ExtractorError`` / ``DownloadError``.

    Non-retryable (fail fast): private/forbidden, not-found, programming
    errors (``ValueError``/``TypeError``/``AttributeError``), etc.
    """
    if isinstance(exc, GhostifyError):
        return exc.code in (ERR_TIMEOUT, ERR_RATE_LIMITED, ERR_NO_NETWORK)

    retryable_names = frozenset(
        {
            "YTMusicServerError",
            "ExtractorError",
            "DownloadError",
        }
    )

    current: Optional[BaseException] = exc
    seen: set = set()
    texts: List[str] = []
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        if type(current).__name__ in retryable_names:
            return True
        if isinstance(current, (TimeoutError, ConnectionError)):
            return True
        try:
            from requests import exceptions as requests_exceptions  # type: ignore

            if isinstance(
                current,
                (
                    requests_exceptions.Timeout,
                    requests_exceptions.ConnectionError,
                ),
            ):
                return True
        except Exception:  # noqa: BLE001 - requests always shipped, be defensive
            pass
        message = str(current)
        if message and message not in texts:
            texts.append(message)
        error_attr = getattr(current, "error", None)
        if isinstance(error_attr, str) and error_attr and error_attr not in texts:
            texts.append(error_attr)
        for klass in type(current).__mro__:
            if klass.__name__ in retryable_names:
                return True
        current = current.__cause__ or current.__context__

    joined = " | ".join(texts).lower()
    if not joined:
        return False
    retryable_patterns = (
        r"429",
        r"rate limit",
        r"too many request",
        r"quota",
        r"retry-after",
        r"50[0-4]",
        r"server error",
        r"bad gateway",
        r"service unavailable",
        r"gateway timeout",
        r"timed out",
        r"timeout",
        r"connection",
        r"network",
        r"temporary failure",
        r"ytmusicservererror",
        r"extractorerror",
        r"downloaderror",
    )
    return any(re.search(pattern, joined) is not None for pattern in retryable_patterns)


def _call_pool_branch_with_backoff(
    call: Callable[[], Any],
    per_track_timeout: float,
    cap: Optional[float] = None,
    base: Optional[float] = None,
) -> Any:
    """Call ``call`` under a per-attempt deadline, retrying on retryable errors.

    Each attempt is bounded by ``_call_with_deadline(per_track_timeout, ...)``;
    retryable failures (see :func:`_is_retryable_pool_error`) are retried with
    exponential backoff ``base * 2**attempt`` until the total ``cap`` budget
    (seconds, default :data:`YT_POOL_BACKOFF_CAP`) is exhausted. Non-retryable
    errors are re-raised immediately without sleeping.
    """
    if cap is None:
        cap = YT_POOL_BACKOFF_CAP
    if base is None:
        base = YT_POOL_BACKOFF_BASE
    if cap is None or cap <= 0:
        return _call_with_deadline(per_track_timeout, call)

    deadline = time.monotonic() + cap
    attempt = 0
    while True:
        try:
            return _call_with_deadline(per_track_timeout, call)
        except Exception as exc:  # noqa: BLE001 - predicate decides retry vs raise
            if not _is_retryable_pool_error(exc):
                raise
            now = time.monotonic()
            if now >= deadline:
                raise
            remaining = deadline - now
            # Cap the exponent so huge attempt counts (mocked sleeps in tests)
            # cannot raise OverflowError; min() then clamps to remaining.
            backoff = base * (2.0 ** min(attempt, 20))
            time.sleep(min(backoff, remaining))
            attempt += 1


# ---------------------------------------------------------------------------
# Public entry point.
# ---------------------------------------------------------------------------


def fetch_playlist(
    spotify_id: str, options: Optional[Dict[str, Any]] = None
) -> Dict[str, Any]:
    """Fetch full metadata for a public Spotify playlist.

    Args:
        spotify_id: A Spotify playlist id, a ``open.spotify.com/playlist/...``
            URL, or a ``spotify:playlist:...`` URI (defensive convenience -
            the app normally passes a bare id).
        options: Optional dict with keys ``timeout`` (float, seconds),
            ``resolve_yt`` (bool), ``per_track_yt_timeout`` (float, seconds),
            ``client_id`` / ``client_secret`` (ignored by the anonymous
            client, accepted for forward compatibility).

    Returns:
        The serializable result dict described in the module docstring.

    Raises:
        GhostifyError: with a stable ``code`` - never a raw exception.
    """
    opts = _normalize_options(options)
    playlist_id = _extract_playlist_id(spotify_id)
    _ensure_spotify_client(opts["client_id"], opts["client_secret"])

    try:
        with _fetch_lock:
            return _call_with_deadline(
                opts["timeout"],
                _fetch_impl,
                playlist_id,
                opts["resolve_yt"],
                opts["per_track_yt_timeout"],
            )
    except GhostifyError:
        raise
    except Exception as exc:  # noqa: BLE001 - must classify every failure
        raise _classify_error(exc) from exc


def fetch_playlist_youtube(
    url: str, options: Optional[Dict[str, Any]] = None
) -> Dict[str, Any]:
    """Fetch full metadata for a public YouTube playlist via yt-dlp.

    Args:
        url: A ``youtube.com/playlist?list=...`` URL.
        options: Optional dict with key ``timeout`` (float, seconds).

    Returns:
        The serializable result dict, structurally identical to
        :func:`fetch_playlist` but with ``origin`` set to ``"YOUTUBE"`` and
        each track's ``spotify_id`` set to the YouTube video id (so the
        download flow can play it directly without a Spotify lookup).
    """
    opts = _normalize_options(options)

    try:
        with _fetch_lock:
            return _call_with_deadline(
                opts["timeout"],
                _fetch_youtube_impl,
                url,
            )
    except GhostifyError:
        raise
    except Exception as exc:  # noqa: BLE001 - must classify every failure
        raise _classify_error(exc) from exc


def _fetch_youtube_impl(url: str) -> Dict[str, Any]:
    from yt_dlp import YoutubeDL

    # Do not pin extractor_args.youtube.player_client here: YouTube retires
    # clients frequently, and yt-dlp's per-release defaults pick currently
    # working clients. Pinning old clients is what caused
    # "Requested format is not available".
    yt_opts: Dict[str, Any] = {
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
        "extract_flat": True,
    }
    yt_opts.update(_js_runtime_ytdlp_options())
    with YoutubeDL(yt_opts) as ydl:
        info = ydl.extract_info(url, download=False)

    if not info or not info.get("entries"):
        raise GhostifyError(ERR_NOT_FOUND, "Playlist could not be fetched.")

    title = _clean(info.get("title")) or "YouTube Playlist"
    owner = _clean(info.get("uploader")) or _clean(info.get("creator")) or ""
    cover_url = _get_thumbnail_url(info)
    description = _clean(info.get("description")) or None

    tracks: List[Dict[str, Any]] = []
    for position, entry in enumerate(info["entries"]):
        if not entry:
            continue
        if _is_unavailable_youtube_entry(entry):
            continue
        video_id = entry.get("id") or ""
        if not video_id:
            continue
        track_title = _clean(entry.get("title")) or "Untitled"
        track_artist = _clean(entry.get("uploader")) or "Unknown Artist"
        duration_s = entry.get("duration") or 0
        tracks.append(
            {
                "position": int(position),
                "spotify_id": video_id,
                "title": track_title,
                "artists": track_artist,
                "album": "",
                "duration_ms": int(duration_s) * 1000,
                "cover_url": cover_url,
                "yt_id": video_id,
            }
        )

    return {
        "name": title,
        "owner": owner,
        "cover_url": cover_url,
        "description": description,
        "track_count": len(tracks),
        "tracks": tracks,
        "origin": "YOUTUBE",
    }


def _normalize_options(options: Optional[Dict[str, Any]]) -> Dict[str, Any]:
    opts = dict(options or {})
    timeout = opts.get("timeout", DEFAULT_TIMEOUT)
    per_track = opts.get("per_track_yt_timeout", DEFAULT_PER_TRACK_YT_TIMEOUT)
    try:
        timeout = float(timeout) if timeout is not None else None
        per_track = float(per_track)
    except (TypeError, ValueError):
        raise GhostifyError(ERR_UNKNOWN, "Invalid bridge options.") from None
    return {
        "timeout": timeout,
        "resolve_yt": bool(opts.get("resolve_yt", DEFAULT_RESOLVE_YT)),
        "per_track_yt_timeout": per_track,
        "client_id": str(opts.get("client_id") or ""),
        "client_secret": str(opts.get("client_secret") or ""),
    }


def _extract_playlist_id(spotify_id: Any) -> str:
    if not isinstance(spotify_id, str):
        raise GhostifyError(ERR_NOT_FOUND, "Playlist id must be a string.")
    value = spotify_id.strip()
    match = _PLAYLIST_REF_PATTERN.search(value)
    if match:
        return match.group(1)
    if _PLAYLIST_ID_PATTERN.match(value):
        return value
    raise GhostifyError(ERR_NOT_FOUND, "Invalid playlist id.")


def _fetch_impl(
    playlist_id: str,
    resolve_yt: bool,
    per_track_yt_timeout: float,
) -> Dict[str, Any]:
    from spotdl.types.playlist import Playlist

    url = f"https://open.spotify.com/playlist/{playlist_id}"
    try:
        metadata, songs = Playlist.get_metadata(url)
    except KeyError as exc:
        # Anonymous endpoint returned a GenericError payload (private/deleted
        # playlist); spotdl's formatter reduces it to a bare KeyError. Diagnose
        # once to give the user an accurate typed error.
        diagnosed = _diagnose_playlist(playlist_id)
        if diagnosed is not None:
            raise diagnosed from exc
        raise GhostifyError(
            ERR_NOT_FOUND,
            "Playlist could not be fetched. It may be private or deleted.",
        ) from exc

    # Best-effort album/cover enrichment (T-012): spotdl 4.5.x anonymous track
    # payloads omit album + cover entirely, so fill them from the paginated
    # GraphQL source. A failure yields {} and tracks simply keep empty strings.
    # Run enrichment and YouTube resolution in parallel since they are independent.
    enrichment_result: Dict[str, Any] = {}
    enrichment_error: Optional[BaseException] = None

    def _enrich() -> None:
        nonlocal enrichment_result, enrichment_error
        try:
            enrichment_result = _fetch_album_enrichment(playlist_id)
        except BaseException as exc:
            enrichment_error = exc

    enrichment_thread = threading.Thread(target=_enrich, name="ghostify-enrich", daemon=True)
    enrichment_thread.start()

    yt_ids = _resolve_yt_ids(songs, resolve_yt, per_track_yt_timeout)
    enrichment_thread.join()

    if enrichment_error is not None:
        logger.debug("Album enrichment failed for %s: %s", playlist_id, enrichment_error)
    enrichment = enrichment_result

    tracks = [
        _song_to_dict(song, position, yt_ids[position], enrichment)
        for position, song in enumerate(songs)
    ]
    return {
        "name": _clean(metadata.get("name")),
        "owner": _clean(metadata.get("author_name")),
        "cover_url": _clean(metadata.get("cover_url")) or None,
        "description": _clean(metadata.get("description")) or None,
        "track_count": len(tracks),
        "tracks": tracks,
        "origin": "SPOTIFY",
    }


def _song_to_dict(
    song: Any,
    position: int,
    yt_id: Optional[str],
    enrichment: Dict[str, Any],
) -> Dict[str, Any]:
    song_id = _clean(getattr(song, "song_id", None)) or ""
    album, cover = enrichment.get(song_id, (None, None))
    artists = getattr(song, "artists", None) or []
    duration_s = getattr(song, "duration", 0) or 0
    return {
        "position": int(position),
        "spotify_id": song_id,
        "title": _clean(getattr(song, "name", None)) or "",
        "artists": ", ".join(a for a in (_clean(a) for a in artists) if a),
        "album": _clean(getattr(song, "album_name", None)) or album or "",
        "duration_ms": int(duration_s) * 1000,
        "cover_url": _clean(getattr(song, "cover_url", None)) or cover or None,
        "yt_id": yt_id,
    }


def _clean(value: Any) -> Optional[str]:
    if value is None:
        return None
    value = str(value).strip()
    return value or None


_UNAVAILABLE_VIDEO_TITLES = frozenset(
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
_UNAVAILABLE_VIDEO_ARTISTS = frozenset({"", "unknown artist"})


def _is_unavailable_youtube_entry(entry: Dict[str, Any]) -> bool:
    """True for the empty placeholder yt-dlp emits for unavailable videos.

    Those entries carry no title/uploader and a zero duration (rendered by the
    app as "Untitled" / "Unknown Artist" / 0:00), so they can never download.
    """
    title = (_clean(entry.get("title")) or "").casefold()
    artist = (
        _clean(entry.get("uploader"))
        or _clean(entry.get("artist"))
        or ""
    ).casefold()
    raw_duration = entry.get("duration")
    try:
        duration = float(raw_duration or 0)
    except (TypeError, ValueError):
        duration = 0.0
    return (
        duration <= 0
        and title in _UNAVAILABLE_VIDEO_TITLES
        and artist in _UNAVAILABLE_VIDEO_ARTISTS
    )


def _get_thumbnail_url(info: Dict[str, Any]) -> Optional[str]:
    """Return the best available thumbnail URL from a yt-dlp info dict.

    Falls back from ``thumbnail`` → ``thumbnails`` list (largest) when
    ``extract_flat`` is used (which often leaves ``thumbnail`` empty).
    """
    url = info.get("thumbnail")
    if url:
        return _clean(url)
    thumbnails = info.get("thumbnails") or []
    if thumbnails:
        best = max(thumbnails, key=lambda t: t.get("width", 0) * t.get("height", 0))
        url = best.get("url")
        if url:
            return _clean(url)
    return None


def _fetch_album_enrichment(playlist_id: str) -> Dict[str, Any]:
    """Map ``spotify_id -> (album_name, album_cover_url)`` for the playlist."""
    try:
        from spotapi import PublicPlaylist

        enriched: Dict[str, Any] = {}
        playlist = PublicPlaylist(playlist_id)
        for content in playlist.paginate_playlist():
            for item in content.get("items", ()) or ():
                track = _graphql_track_data(item)
                uri = track.get("uri") or ""
                if not uri.startswith("spotify:track:"):
                    continue
                song_id = uri.split(":")[-1]
                album = track.get("albumOfTrack") or {}
                sources = (album.get("coverArt") or {}).get("sources") or []
                cover = None
                if sources:
                    cover = max(
                        sources,
                        key=lambda s: (s.get("height") or 0) * (s.get("width") or 0),
                    ).get("url")
                if song_id:
                    enriched[song_id] = (_clean(album.get("name")), cover or None)
        return enriched
    except Exception as exc:  # noqa: BLE001 - enrichment must never fail the fetch
        logger.debug("Album enrichment failed for %s: %s", playlist_id, exc)
        return {}


def _graphql_track_data(item: Any) -> Dict[str, Any]:
    for key in ("itemV2", "itemV3"):
        wrapper = item.get(key) if isinstance(item, dict) else None
        data = wrapper.get("data") if isinstance(wrapper, dict) else None
        if isinstance(data, dict) and data.get("__typename") == "Track":
            return data
    return {}


def _resolve_yt_ids(songs: Any, resolve_yt: bool, per_track_timeout: float) -> list:
    """Resolve YouTube ids for every song (bounded-parallel, T-020)."""
    count = len(songs) if isinstance(songs, (list, tuple)) else 0
    if count == 0 or not resolve_yt or per_track_timeout <= 0:
        return [None] * count

    results: Dict[int, Optional[str]] = {}
    done = threading.Event()
    remaining = {"n": count}
    lock = threading.Lock()

    def run(index: int, song: Any) -> None:
        with _yt_semaphore:
            results[index] = _resolve_yt_id(song, per_track_timeout)
        with lock:
            remaining["n"] -= 1
            if remaining["n"] == 0:
                done.set()

    threads = [
        threading.Thread(target=run, args=(i, s), name=f"ghostify-yt-{i}", daemon=True)
        for i, s in enumerate(songs)
    ]
    for t in threads:
        t.start()

    done.wait()
    return [results.get(i) for i in range(count)]


def _get_yt_provider() -> Any:
    """Thread-local YouTubeMusic provider (session not safe to share)."""
    provider = getattr(_worker_local, "provider", None)
    if provider is not None:
        return provider
    from spotdl.providers.audio.ytmusic import YouTubeMusic

    provider = YouTubeMusic()
    _worker_local.provider = provider
    return provider


def _get_youtube_fallback_provider() -> Any:
    """Thread-local plain-YouTube fallback provider (yt-dlp ytsearch)."""
    provider = getattr(_worker_local, "yt_fallback", None)
    if provider is not None:
        return provider
    from spotdl.providers.audio.youtube import YouTube

    provider = YouTube()
    _worker_local.yt_fallback = provider
    return provider


def _first_result_video_id(results: Any) -> Optional[str]:
    """First search result carrying a video id, in raw provider order.

    This is the historical, deterministic selection: JEV only ever *replaces*
    it after a validated decision, so a missing key or any failure keeps the
    pre-JEV behaviour byte for byte.
    """
    for result in results or ():
        video_id = _extract_video_id(getattr(result, "url", None))
        if video_id:
            return video_id
    return None


def _select_yt_id(
    song: Any, results: Any, per_track_timeout: float
) -> Optional[str]:
    """Pick a YouTube id from ``results`` (deterministic first-result).

    JEV is intentionally disabled: the deterministic candidate is computed
    and returned verbatim. The advisory selector is never imported or
    called, so no OpenRouter request can be made.
    """
    if results is None:
        results = ()
    elif not isinstance(results, (list, tuple)):
        results = list(results)

    fallback = _first_result_video_id(results)
    if not fallback:
        return None

    # JEV runtime gate (intentionally disabled): never import/call
    # jev_selector. Always keeps the deterministic fallback; no OpenRouter
    # request can be made, even when a key is configured.
    if not _is_jev_runtime_enabled():
        logger.debug(
            "JEV disabled by runtime kill-switch; using deterministic candidate"
        )
        return fallback

    try:
        import jev_selector
    except Exception as exc:  # noqa: BLE001 - selector is optional
        logger.debug(
            "JEV selector unavailable (%s); using deterministic candidate",
            type(exc).__name__,
        )
        return fallback

    try:
        config = jev_selector.JevConfig.from_env(timeout_cap=per_track_timeout)
        if not config.enabled or not config.api_key:
            return fallback
        shortlist = jev_selector.build_shortlist(results, song, config)
        if not shortlist.is_ambiguous():
            return fallback
        chosen = jev_selector.select_video_id(song, shortlist, config)
        return chosen or fallback
    except Exception as exc:  # noqa: BLE001 - never break resolution
        logger.debug(
            "JEV selection failed (%s); using deterministic candidate",
            type(exc).__name__,
        )
        return fallback


def compare_yt_selection(
    song: Any,
    results: Any,
    per_track_timeout: float = DEFAULT_PER_TRACK_YT_TIMEOUT,
    transport: Optional[Callable] = None,
) -> Dict[str, Any]:
    """Report the original and the JEV decision for one song, side by side.

    Read-only counterpart of :func:`_select_yt_id`: it reuses the very same
    deterministic candidate and reports it as both the original and the
    effective pick. JEV is intentionally disabled, so ``jev_video_id`` stays
    ``None``, ``effective_video_id`` always equals the deterministic
    candidate, and ``transport`` is never called (no OpenRouter request can
    be made, including from the demo tooling).

    Never raises, and never returns the API key.
    """
    if results is None:
        results = ()
    elif not isinstance(results, (list, tuple)):
        results = list(results)

    original = _first_result_video_id(results)
    report: Dict[str, Any] = {
        "candidate_count": len(results),
        "original_video_id": original,
        "original_url": _watch_url(original),
        "jev_video_id": None,
        "jev_url": None,
        "effective_video_id": original,
        "agree": True,
        "changed": False,
        "outcome": "no_candidates",
        "reason": "no candidate carried a YouTube video id",
        "confidence": None,
        "shortlist_ids": [],
        "shortlist_count": 0,
        "shortlist_fallback_id": None,
        "ambiguous": False,
        "jev_enabled": False,
        "api_key_present": False,
        "model": None,
        "endpoint": None,
        "selector_error": None,
    }
    if not original:
        return report

    # JEV runtime gate (intentionally disabled): report inactive/fallback
    # without calling decide or transport (no network, no API key use).
    # Shortlist is still built locally so the demo keeps its 3-column
    # display. Intentional; re-enabling requires a code change.
    if not _is_jev_runtime_enabled():
        logger.debug(
            "JEV disabled by runtime kill-switch; using deterministic candidate"
        )
        try:
            import jev_selector as _jev_mod

            _cfg = _jev_mod.JevConfig.from_env(timeout_cap=per_track_timeout)
            _shortlist = _jev_mod.build_shortlist(results, song, _cfg)
            report.update(
                {
                    "outcome": "inactive",
                    "reason": "JEV disabled by runtime kill-switch "
                    "(GHOSTIFY_JEV_ENABLED forced off); "
                    "deterministic candidate kept",
                    "shortlist_ids": [
                        candidate.video_id
                        for candidate in _shortlist.candidates
                    ],
                    "shortlist_count": len(_shortlist),
                    "shortlist_fallback_id": _shortlist.fallback_id,
                    "ambiguous": _shortlist.is_ambiguous(),
                    "jev_enabled": False,
                    "api_key_present": bool(
                        os.environ.get("OPENROUTER_API_KEY")
                    ),
                    "model": _cfg.model,
                    "endpoint": _cfg.endpoint,
                }
            )
        except Exception as exc:  # noqa: BLE001 - never break comparison
            report["outcome"] = "inactive"
            report["reason"] = (
                "JEV disabled by runtime kill-switch "
                "(GHOSTIFY_JEV_ENABLED forced off); "
                "deterministic candidate kept"
            )
            report["jev_enabled"] = False
            report["selector_error"] = type(exc).__name__
        return report

    try:
        import jev_selector
    except Exception as exc:  # noqa: BLE001 - selector is optional
        logger.debug(
            "JEV selector unavailable (%s); using deterministic candidate",
            type(exc).__name__,
        )
        report["outcome"] = "selector_unavailable"
        report["reason"] = "jev_selector unavailable (%s)" % type(exc).__name__
        report["selector_error"] = type(exc).__name__
        return report

    try:
        config = jev_selector.JevConfig.from_env(timeout_cap=per_track_timeout)
        shortlist = jev_selector.build_shortlist(results, song, config)
        decision = jev_selector.decide(song, shortlist, config, transport)
    except Exception as exc:  # noqa: BLE001 - never break resolution
        logger.debug(
            "JEV selection failed (%s); using deterministic candidate",
            type(exc).__name__,
        )
        report["outcome"] = "selector_failed"
        report["reason"] = "JEV comparison failed (%s)" % type(exc).__name__
        report["selector_error"] = type(exc).__name__
        return report

    effective = decision.video_id or original
    report.update(
        {
            "jev_video_id": decision.video_id,
            "jev_url": _watch_url(decision.video_id),
            "effective_video_id": effective,
            "effective_url": _watch_url(effective),
            "agree": decision.video_id is None or decision.video_id == original,
            "changed": bool(decision.video_id) and decision.video_id != original,
            "outcome": decision.outcome,
            "reason": decision.reason,
            "confidence": decision.confidence,
            "shortlist_ids": [candidate.video_id for candidate in shortlist.candidates],
            "shortlist_count": len(shortlist),
            "shortlist_fallback_id": shortlist.fallback_id,
            "ambiguous": shortlist.is_ambiguous(),
            "jev_enabled": bool(config.enabled and config.api_key),
            "api_key_present": bool(config.api_key),
            "model": config.model,
            "endpoint": config.endpoint,
        }
    )
    return report


def _watch_url(video_id: Optional[str]) -> Optional[str]:
    """Canonical watch URL for *video_id* (or None)."""
    if not video_id:
        return None
    return f"https://www.youtube.com/watch?v={video_id}"


def search_yt_candidates(
    song: Any,
    limit: int = GHOSTIFY_SEARCH_LIMIT,
    per_track_timeout: float = DEFAULT_PER_TRACK_YT_TIMEOUT,
) -> Dict[str, Any]:
    """Return the raw YouTube candidate results for *song*, pooled.

    Pooled: gathers ALL candidates from YouTube Music (songs + videos) AND
    plain YouTube (ytsearch) FIRST, deduped by URL, so callers scoring with
    :func:`_score_candidates` (single ``order_results`` pass) rank the full
    YT+YTM pool together. Tooling surface only: the production download path
    and :func:`_resolve_yt_id` (deterministic first-result) behaviour are
    untouched.

    Never raises. Returns ``results`` (possibly empty), ``provider``,
    ``query`` and ``error`` (the last provider exception's class name).

    Each branch is retried with exponential backoff on retryable failures
    (timeout / 429 / 5xx / connection / YTMusicServerError / yt-dlp
    ExtractorError / DownloadError) within a capped total budget
    (:data:`YT_POOL_BACKOFF_CAP`), so a rate-limited branch can recover
    instead of permanently shrinking the pool. Per-attempt deadline stays at
    ``per_track_timeout``.
    """
    report: Dict[str, Any] = {
        "results": [],
        "provider": None,
        "query": None,
        "error": None,
    }
    if per_track_timeout <= 0:
        report["error"] = "TimeoutBudget"
        return report

    from spotdl.utils.formatter import create_song_title

    report["query"] = create_song_title(song.name, song.artists or [], for_lyrics=False)

    def _music_songs() -> Any:
        return _get_yt_provider().get_results(
            report["query"], filter="songs", ignore_spelling=True, limit=limit
        )

    def _music_videos() -> Any:
        return _get_yt_provider().get_results(
            report["query"], filter="videos", ignore_spelling=True, limit=limit
        )

    def _youtube() -> Any:
        return _get_youtube_fallback_provider().get_results(report["query"], limit=limit)

    pooled: List[Any] = []
    seen: set = set()
    sources: List[str] = []
    for provider_name, call in (
        ("youtube-music:songs", _music_songs),
        ("youtube-music:videos", _music_videos),
        ("youtube", _youtube),
    ):
        try:
            results = _call_pool_branch_with_backoff(call, per_track_timeout)
        except Exception as exc:  # noqa: BLE001 - report, never raise
            logger.debug(
                "%s candidate search failed for %s: %s",
                provider_name,
                getattr(song, "song_id", "?"),
                type(exc).__name__,
            )
            report["error"] = type(exc).__name__
            continue
        if not results:
            continue
        sources.append(provider_name)
        for result in results:
            url = getattr(result, "url", None)
            if url and url in seen:
                continue
            if url:
                seen.add(url)
            pooled.append(result)
    if pooled:
        report["results"] = pooled
        report["provider"] = "+".join(sources) if sources else "pooled"
        report["error"] = None
    return report


def _resolve_yt_id(song: Any, per_track_timeout: float) -> Optional[str]:
    """Resolve a YouTube id for ``song`` or return None on any failure.

    Tries YouTube Music first; if no results, falls back to plain YouTube
    search (ytsearch) before giving up. Both paths hand their full result set
    to ``_select_yt_id``, which returns the deterministic first usable id
    (JEV is intentionally disabled).
    """
    if per_track_timeout <= 0:
        return None
    yt_retries = YT_RESOLVE_RETRIES
    from spotdl.utils.formatter import create_song_title

    query = create_song_title(song.name, song.artists or [], for_lyrics=False)

    def _search_ytmusic() -> Optional[str]:
        provider = _get_yt_provider()
        results = provider.get_results(
            query, filter="songs", ignore_spelling=True, limit=GHOSTIFY_SEARCH_LIMIT
        )
        return _select_yt_id(song, results, per_track_timeout)

    def _search_youtube_fallback() -> Optional[str]:
        provider = _get_youtube_fallback_provider()
        results = provider.get_results(query, limit=GHOSTIFY_SEARCH_LIMIT)
        return _select_yt_id(song, results, per_track_timeout)

    # Try YouTube Music with retries (retryable failures only).
    last_exc: Optional[BaseException] = None
    pool_deadline = time.monotonic() + YT_POOL_BACKOFF_CAP
    for attempt in range(yt_retries):
        try:
            result = _call_with_deadline(per_track_timeout, _search_ytmusic)
            if result:
                return result
        except Exception as exc:  # noqa: BLE001
            last_exc = exc
            if not _is_retryable_pool_error(exc):
                break
        if attempt < yt_retries - 1:
            if time.monotonic() >= pool_deadline:
                break
            remaining = pool_deadline - time.monotonic()
            time.sleep(min(YT_RETRY_BACKOFF_BASE * (attempt + 1), remaining))

    # Fallback: plain YouTube search (same capped exponential backoff).
    logger.debug(
        "YTMusic returned no results for %s, trying YouTube fallback",
        getattr(song, "song_id", "?"),
    )
    try:
        result = _call_pool_branch_with_backoff(
            _search_youtube_fallback, per_track_timeout
        )
        if result:
            return result
    except Exception as exc:  # noqa: BLE001
        last_exc = exc

    logger.debug(
        "YouTube resolution failed for song %s after %d attempts: %s",
        getattr(song, "song_id", "?"),
        yt_retries,
        last_exc,
    )
    return None


def _extract_video_id(url: Any) -> Optional[str]:
    if not url:
        return None
    match = _VIDEO_ID_PATTERN.search(str(url))
    return match.group(1) if match else None


def _classify_error(exc: BaseException) -> GhostifyError:
    """Map an arbitrary exception to a typed GhostifyError."""
    texts = _collect_error_texts(exc)
    joined = " | ".join(texts).lower()

    if _matches(
        joined, (r"429", r"rate limit", r"too many request", r"quota", r"retry-after")
    ):
        return GhostifyError(
            ERR_RATE_LIMITED,
            "Spotify is rate-limiting requests. Wait a moment and try again.",
        )
    if _matches(
        joined,
        (
            r"private",
            r"403",
            r"forbidden",
            r"permission",
            r"not authorized",
            r"access denied",
            r"collaborator",
            r"privacy",
        ),
    ):
        return GhostifyError(ERR_PRIVATE, _PUBLIC_ONLY_MESSAGE)
    if _matches(
        joined,
        (
            r"404",
            r"not found",
            r"does not exist",
            r"deleted",
            r"wrong playlist",
            r"invalid playlist",
            r"bad request",
        ),
    ):
        return GhostifyError(
            ERR_NOT_FOUND,
            "Playlist not found. It may have been deleted or the id is invalid.",
        )
    if _is_read_timeout(exc) or _matches(joined, (r"read timed out", r"read timeout")):
        return GhostifyError(ERR_TIMEOUT, "The Spotify request timed out. Try again.")
    if _is_connection_error(exc) or _matches(
        joined,
        (
            r"connection",
            r"connect timeout",
            r"resolve",
            r"name or service not known",
            r"temporary failure in name resolution",
            r"network is unreachable",
            r"failed to establish a new connection",
        ),
    ):
        return GhostifyError(
            ERR_NO_NETWORK, "Network unavailable. Check your connection and try again."
        )
    return GhostifyError(ERR_UNKNOWN, _first_text(texts) or "Unknown bridge error.")


def _classify_from_text(text: str) -> GhostifyError:
    """Classify a raw GraphQL error message from the anonymous Spotify API."""
    lowered = (text or "").lower()
    if _matches(lowered, (r"429", r"rate limit", r"too many request", r"quota")):
        return GhostifyError(
            ERR_RATE_LIMITED,
            "Spotify is rate-limiting requests. Wait a moment and try again.",
        )
    if _matches(
        lowered, (r"private", r"403", r"forbidden", r"permission", r"collaborator")
    ):
        return GhostifyError(ERR_PRIVATE, _PUBLIC_ONLY_MESSAGE)
    if _matches(
        lowered,
        (
            r"404",
            r"not found",
            r"does not exist",
            r"deleted",
            r"invalid playlist",
            r"wrong playlist",
            r"400",
            r"bad request",
        ),
    ):
        return GhostifyError(
            ERR_NOT_FOUND,
            "Playlist not found. It may have been deleted or the id is invalid.",
        )
    return GhostifyError(ERR_UNKNOWN, text or "Playlist could not be fetched.")


def _collect_error_texts(exc: BaseException) -> list:
    texts: list = []
    seen = set()
    current = exc
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        message = str(current)
        if message and message not in texts:
            texts.append(message)
        error_attr = getattr(current, "error", None)
        if isinstance(error_attr, str) and error_attr and error_attr not in texts:
            texts.append(error_attr)
        current = current.__cause__ or current.__context__
    return texts


def _matches(text: str, patterns) -> bool:
    return any(re.search(pattern, text) is not None for pattern in patterns)


def _first_text(texts: list) -> str:
    return texts[0] if texts else ""


def _is_read_timeout(exc: BaseException) -> bool:
    try:
        from requests import exceptions as requests_exceptions
    except Exception:  # noqa: BLE001 - spotdl always ships requests
        return False
    return _chain_contains(
        exc, (requests_exceptions.ReadTimeout, requests_exceptions.Timeout)
    )


def _is_connection_error(exc: BaseException) -> bool:
    try:
        from requests import exceptions as requests_exceptions
    except Exception:  # noqa: BLE001
        return False
    return _chain_contains(
        exc,
        (
            requests_exceptions.ConnectionError,
            requests_exceptions.ConnectTimeout,
        ),
    )


def _chain_contains(exc: BaseException, types: tuple) -> bool:
    current = exc
    seen = set()
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        if isinstance(current, types):
            return True
        current = current.__cause__ or current.__context__
    return False


def _extract_graphql_message(payload: Any) -> str:
    """Safely pull a human-readable message from a GraphQL payload."""
    message = (payload or {}).get("message") if isinstance(payload, dict) else None
    if isinstance(message, str):
        return message
    if isinstance(message, dict):
        inner = message.get("message") or message.get("text")
        if isinstance(inner, str):
            return inner
    return ""


def _diagnose_playlist(playlist_id: str) -> Optional[GhostifyError]:
    """Read the raw anonymous-API payload to distinguish private vs deleted."""
    try:
        from spotapi import PublicPlaylist

        raw = PublicPlaylist(playlist_id).get_playlist_info()
        playlist_v2 = (raw or {}).get("data", {}).get("playlistV2", {})
        typename = playlist_v2.get("__typename")
        message = _extract_graphql_message(playlist_v2)
        if typename == "NotFound":
            return GhostifyError(
                ERR_NOT_FOUND,
                "Playlist not found. It may have been deleted or the id is invalid.",
            )
        if typename == "GenericError" and message:
            return _classify_from_text(message)
        return GhostifyError(ERR_UNKNOWN, "Playlist metadata could not be parsed.")
    except GhostifyError:
        raise
    except Exception as exc:  # noqa: BLE001 - probe failed (e.g. network)
        logger.debug("Playlist diagnostic probe failed: %s", exc)
        return None


# ===========================================================================
# TRACK DOWNLOAD  (TrackDownloader)
# ===========================================================================

DEFAULT_TEMPLATE = "{artists} - {title}"
ALLOWED_BITRATES = (128, 192, 320)

SIDECAR_EXT = ".spotdl"
SIDECAR_SCHEMA = 1

DEFAULT_TEMP_SWEEP_AGE = _CONST_TEMP_SWEEP_AGE  # seconds
DEFAULT_DURATION_TOLERANCE = _CONST_DURATION_TOLERANCE  # seconds


def extract_spotify_id(url: Any) -> Optional[str]:
    """Return the 22-char Spotify track id for a track URL/URI, else None."""
    if not isinstance(url, str):
        return None
    match = re.search(
        r"(?:open\.spotify\.com/track/|spotify:track[:/])([A-Za-z0-9]{22})", url
    )
    return match.group(1) if match else None


def _normalize_spotify_url(url: str) -> str:
    """Convert a ``spotify:track:`` URI to an HTTPS URL.

    spotdl 4.5.2's ``parse_query`` resolves wrong metadata when given the
    ``spotify:track:`` URI format (it silently falls back to unrelated songs).
    The ``https://open.spotify.com/track/`` format works correctly.
    """
    spotify_id = extract_spotify_id(url)
    if spotify_id and url.startswith("spotify:"):
        return f"https://open.spotify.com/track/{spotify_id}"
    return url


def _is_spotify_url(url: str) -> bool:
    return "open.spotify.com" in url or url.startswith("spotify:")


def _is_youtube_playlist_url(url: str) -> bool:
    """Detect YouTube playlist URLs (both ``.com`` and music variants)."""
    if not isinstance(url, str):
        return False
    return "youtube.com/playlist?list=" in url or "youtu.be/playlist?list=" in url


def _is_youtube_video_url(url: str) -> bool:
    """Detect a single YouTube video URL (not a playlist)."""
    if not isinstance(url, str):
        return False
    if "youtube.com/playlist?list=" in url:
        return False
    if "youtu.be/playlist?list=" in url:
        return False
    return "youtube.com/watch?v=" in url or ("youtu.be/" in url and "?" in url)


def sanitize_filename(name: str, separator: str = "-") -> str:
    """Return a filesystem-safe file *name* (no path separators)."""
    if not isinstance(name, str):
        raise TypeError(f"sanitize_filename expects str, got {type(name).__name__}")
    out = unicodedata.normalize("NFC", name)
    out = out.replace("/", separator).replace("\\", separator)
    out = "".join(char for char in out if char not in "?*|<>")
    out = out.replace('"', "'").replace(":", "-")
    out = re.sub(r"\s{2,}", " ", out).strip().rstrip(".")
    if not out or all(char in separator + " " for char in out):
        return "_"
    return out


def _normalize_bitrate(bitrate: Union[int, str, None]) -> str:
    """Normalise a bitrate (128/192/320, with or without a 'k' suffix) to '128k'."""
    if bitrate is None:
        bitrate = ALLOWED_BITRATES[-1]
    if isinstance(bitrate, int):
        bitrate = str(bitrate)
    if isinstance(bitrate, str):
        candidate = bitrate.strip().lower()
        if candidate.endswith("k"):
            candidate = candidate[:-1]
        if candidate.isdigit() and int(candidate) in ALLOWED_BITRATES:
            return f"{candidate}k"
    raise ValueError(
        f"Unsupported bitrate {bitrate!r}; expected one of {ALLOWED_BITRATES} kbps"
    )


def _normalize_template(template: Any) -> str:
    """Sanitise an output template: never let an extension end up doubled."""
    if not isinstance(template, str) or not template.strip():
        return DEFAULT_TEMPLATE
    template = template.strip().replace("\\", "/")
    if template.endswith(".{output-ext}"):
        return template
    for ext in (".mp3", ".m4a", ".flac", ".opus", ".wav"):
        if template.endswith(ext):
            template = template[: -len(ext)]
    return template


def _iter_sidecars(root: Path):
    """Yield every ``*.spotdl`` sidecar file under *root* (recursively)."""
    try:
        with os.scandir(root) as iterator:
            for entry in iterator:
                try:
                    if entry.is_dir(follow_symlinks=False):
                        yield from _iter_sidecars(Path(entry.path))
                    elif entry.name.endswith(SIDECAR_EXT):
                        yield Path(entry.path)
                except OSError:
                    continue
    except OSError:
        return


# --------------------------------------------------------------------------- #
# Process-level sidecar index cache.
#
# The Kotlin wrapper builds a fresh :class:`TrackDownloader` per track, so a
# per-instance index re-scanned and re-parsed *every* ``*.spotdl`` sidecar for
# *every* track: O(tracks x sidecars) reads (on the real device ~1370 x 766,
# and sidecars embed the full lyrics, so each parse allocated a lot of native
# memory).  The index therefore lives at process level, keyed by the canonical
# output directory, and is built at most once per directory.  It holds only
# paths (``{"path", "file"}`` per entry) so it stays tiny; the fresh instances
# merely borrow a reference to the shared dict.
# --------------------------------------------------------------------------- #
_SIDECAR_INDEX_CACHE: Dict[str, Dict[str, Dict[str, Any]]] = {}
_SIDECAR_INDEX_LOCK = threading.Lock()


def _sidecar_cache_key(output_dir: Union[str, os.PathLike, Path]) -> str:
    """Canonical (absolute, symlinks-resolved) cache key for *output_dir*."""
    path = Path(output_dir).expanduser()
    try:
        return str(path.resolve())
    except OSError:
        return str(path.absolute())


def _build_sidecar_index_for(output_dir: Path) -> Dict[str, Dict[str, Any]]:
    """Scan *output_dir* once and map spotify id/url -> ``{path, file}``."""
    index: Dict[str, Dict[str, Any]] = {}
    for sidecar in _iter_sidecars(output_dir):
        try:
            info = json.loads(sidecar.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        entry = {"path": sidecar, "file": output_dir / info.get("file", "")}
        if info.get("spotify_id"):
            index.setdefault(info["spotify_id"], entry)
        if info.get("url"):
            index.setdefault(info["url"], entry)
    return index


def _get_sidecar_index(output_dir: Path) -> Dict[str, Dict[str, Any]]:
    """Return the shared sidecar index for *output_dir*, building it once."""
    key = _sidecar_cache_key(output_dir)
    with _SIDECAR_INDEX_LOCK:
        index = _SIDECAR_INDEX_CACHE.get(key)
        if index is None:
            index = _build_sidecar_index_for(output_dir)
            _SIDECAR_INDEX_CACHE[key] = index
        return index


def _invalidate_sidecar_index(output_dir: Union[str, os.PathLike, Path]) -> None:
    """Drop the cached index for *output_dir* so the next lookup rebuilds it."""
    key = _sidecar_cache_key(output_dir)
    with _SIDECAR_INDEX_LOCK:
        _SIDECAR_INDEX_CACHE.pop(key, None)


def _add_sidecar_to_index(
    output_dir: Path,
    spotify_id: Optional[str],
    url: Optional[str],
    sidecar: Path,
    mp3: Path,
) -> None:
    """Incrementally register a freshly written sidecar (avoids a rescan).

    If the directory was never indexed we intentionally do nothing: the index
    is built lazily only when a lookup actually needs it, so a run that never
    checks sidecars never pays for (or holds) one.
    """
    key = _sidecar_cache_key(output_dir)
    entry = {"path": sidecar, "file": mp3}
    with _SIDECAR_INDEX_LOCK:
        index = _SIDECAR_INDEX_CACHE.get(key)
        if index is None:
            return
        if spotify_id:
            index.setdefault(spotify_id, entry)
        if url:
            index.setdefault(url, entry)


def _remove_sidecar_from_index(output_dir: Path, sidecar: Path) -> None:
    """Drop entries that point at a sidecar we just deleted."""
    key = _sidecar_cache_key(output_dir)
    with _SIDECAR_INDEX_LOCK:
        index = _SIDECAR_INDEX_CACHE.get(key)
        if index is None:
            return
        for index_key in [k for k, entry in index.items() if entry["path"] == sidecar]:
            index.pop(index_key, None)


def _sidecar_index_has_missing_files(index: Dict[str, Dict[str, Any]]) -> bool:
    """True if any indexed mp3 has vanished (index is stale)."""
    try:
        # Snapshot the values: another worker may be adding entries concurrently.
        return any(not entry["file"].exists() for entry in list(index.values()))
    except Exception:  # noqa: BLE001 - staleness probing must never raise
        return False


def _thread_event_loop() -> Any:
    """Return the current thread's event loop **without creating one**, or None.

    ``asyncio.get_event_loop()`` would create (and register) a brand-new loop on
    the main thread when none is set, which we must avoid while detaching spotdl's
    loop.  The policy's thread-local is a CPython implementation detail, so this
    is strictly best-effort.
    """
    try:
        local = getattr(asyncio.get_event_loop_policy(), "_local", None)
        if local is not None:
            return getattr(local, "_loop", None)
    except Exception:  # noqa: BLE001 - best effort only
        pass
    return None


def _release_spotdl_downloader(downloader: Any) -> None:
    """Best-effort teardown of one spotdl ``Downloader``'s native resources.

    Closes each audio provider's ``YoutubeDL`` (and YTMusic/requests sessions;
    see ``spotdl/providers/audio/base.py``) and the downloader's private asyncio
    event loop (created in ``spotdl/download/downloader.py``), then detaches the
    loop from this thread.  Never raises and is safe on a partially built object,
    because a single track may construct the primary *and* the YouTube-fallback
    downloader and both must be released explicitly.
    """
    if downloader is None:
        return

    for provider in list(getattr(downloader, "audio_providers", None) or []):
        closer = getattr(provider, "close", None)
        if callable(closer):
            try:
                closer()
            except Exception:  # noqa: BLE001 - teardown must not raise
                pass
        handler = getattr(provider, "audio_handler", None)
        if handler is not None:
            for closer_name in ("close", "__exit__"):
                closer = getattr(handler, closer_name, None)
                if not callable(closer):
                    continue
                try:
                    if closer_name == "__exit__":
                        closer(None, None, None)
                    else:
                        closer()
                except Exception:  # noqa: BLE001 - teardown must not raise
                    pass
                break
            progress_hooks = getattr(handler, "_progress_hooks", None)
            if isinstance(progress_hooks, list):
                progress_hooks.clear()
        session = getattr(provider, "session", None)
        if session is not None:
            try:
                session.close()
            except Exception:  # noqa: BLE001 - teardown must not raise
                pass

    progress_handler = getattr(downloader, "progress_handler", None)
    if progress_handler is not None:
        try:
            progress_handler.update_callback = None
        except Exception:  # noqa: BLE001 - teardown must not raise
            pass

    loop = getattr(downloader, "loop", None)
    if loop is None:
        return
    try:
        # Only clear the thread's loop when it is *this* loop, so an unrelated
        # loop is never disturbed.
        if _thread_event_loop() is loop:
            asyncio.set_event_loop(None)
    except Exception:  # noqa: BLE001
        pass
    try:
        if not loop.is_closed():
            loop.close()
    except Exception:  # noqa: BLE001
        pass


def _release_thread_local_providers() -> None:
    """Close this thread's cached spotdl search providers.

    ``_get_yt_provider`` / ``_get_youtube_fallback_provider`` keep a provider
    per thread.  Its YTMusic ``requests.Session`` and yt-dlp ``YoutubeDL``
    (which registers a urllib3 logging handler referencing itself) would
    otherwise stay alive for the lifetime of a long-lived worker thread.
    Safe on threads that never created them and never raises.
    """
    for attr in ("provider", "yt_fallback"):
        provider = getattr(_worker_local, attr, None)
        if provider is None:
            continue
        try:
            setattr(_worker_local, attr, None)
        except Exception:  # noqa: BLE001
            pass
        closer = getattr(provider, "close", None)
        if callable(closer):
            try:
                closer()
                continue
            except Exception:  # noqa: BLE001 - teardown must not raise
                pass
        handler = getattr(provider, "audio_handler", None)
        if handler is not None:
            try:
                handler.close()
            except Exception:  # noqa: BLE001
                pass


_KNOWN_EXCEPTION_KINDS = {
    "QueryError": ErrorKind.NO_TRACK,
    "SongError": ErrorKind.NO_TRACK,
    "SongNotFoundError": ErrorKind.SEARCH_FAILED,
    "SpotifyError": ErrorKind.METADATA_FAILED,
    "DownloaderError": ErrorKind.SEARCH_FAILED,
    "AudioProviderError": ErrorKind.AUDIO_UNAVAILABLE,
    "LookupError": ErrorKind.SEARCH_FAILED,
    "FFmpegError": ErrorKind.CONVERSION_FAILED,
    "MetadataError": ErrorKind.TAGGING_FAILED,
}


def _kind_for(exc: BaseException) -> str:
    """Map an exception to a stable ErrorKind."""
    if isinstance(exc, TrackDownloadError):
        return exc.kind
    if isinstance(exc, KeyboardInterrupt):
        return ErrorKind.INTERRUPTED
    if isinstance(exc, OSError):
        return ErrorKind.IO
    return _KNOWN_EXCEPTION_KINDS.get(type(exc).__name__, ErrorKind.UNKNOWN)


def _exception_class_name(message: str) -> str:
    match = re.search(r"-\s*([A-Za-z_][A-Za-z0-9_.]*Error)\s*:", message)
    return match.group(1) if match else ""


def _kind_from_error_text(message: str) -> str:
    """Derive a stable kind from a spotdl error string (``url - Error: ...``)."""
    kind = _KNOWN_EXCEPTION_KINDS.get(_exception_class_name(message))
    if kind is not None:
        return kind
    lowered = message.lower()
    if "yt-dlp failed" in lowered or "no match" in lowered:
        return ErrorKind.SEARCH_FAILED
    if "no longer exists" in lowered or "couldn't get metadata" in lowered:
        return ErrorKind.METADATA_FAILED
    if "ffmpeg" in lowered and "error" in lowered:
        return ErrorKind.CONVERSION_FAILED
    # yt-dlp / YouTube download errors: video unavailable, age-restricted,
    # geo-blocked, 403 forbidden, or a missing JS runtime (Deno/Node.js).
    if (
        "yt-dlp download error" in lowered
        or "http error 403" in lowered
        or "this video is not available" in lowered
        or "age-restricted" in lowered
        or "sign in to confirm" in lowered
        or "region-blocked" in lowered
        or "no supported javascript runtime" in lowered
        or "require deno" in lowered
        or "require node" in lowered
        or "javascript runtime" in lowered
        or "audio_unavailable" in lowered
    ):
        return ErrorKind.AUDIO_UNAVAILABLE
    return ErrorKind.UNKNOWN


# Candidate method names for each hook, so the same API works with plain Python
# callables and with Java/Kotlin objects passed through Chaquopy.
_START_NAMES = ("on_download_start", "onDownloadStart", "onStart")
_PROGRESS_NAMES = ("on_progress", "onProgress")
_COMPLETE_NAMES = ("on_download_complete", "onDownloadComplete", "onComplete")


def _as_callable(hook: Any, method_names: Tuple[str, ...]) -> Optional[Callable]:
    if hook is None:
        return None
    # Prefer an explicitly-named callback method. For a Chaquopy Java/Kotlin
    # proxy object `callable(hook)` is True (it implements __call__ for SAM
    # dispatch), but calling the object directly fails unless it is a functional
    # interface — our multi-method HookAdapter is not. Resolving the named
    # method dispatches to the concrete Java method instead.
    for name in method_names:
        method = getattr(hook, name, None)
        if method is not None and callable(method):
            return method
    if callable(hook):
        return hook
    raise TrackDownloadError(
        ErrorKind.IO,
        f"Progress hook {hook!r} exposes none of the methods {method_names}",
    )


def _fire(hook: Optional[Callable], *args: Any) -> None:
    """Invoke a hook, never letting it break the download."""
    if hook is None:
        return
    try:
        hook(*args)
    except Exception:  # noqa: BLE001 - hooks are external; log and continue
        logger.exception("Ignoring failure of progress hook %r", hook)


# ---------------------------------------------------------------------------
# App-download dry-run preview (live code for tools/jev_selection_demo.py).
# ---------------------------------------------------------------------------
#
# The Android app downloads through ``TrackDownloader.download(url, …,
# yt_id, meta)`` where ``meta`` is the flat map built by Kotlin
# ``buildMetaPayload`` (keys ``name``/``artists``/``album``/``duration_sec``/
# ``image_url``) and ``yt_id`` is the stored ``song.ytId`` (``None`` for
# Spotify tracks today because ``resolve_yt`` defaults to false). The song
# is rebuilt with ``Song.from_missing_data`` and, when no ``yt_id`` pins a
# ``download_url``, spotdl's own ``Downloader.search`` picks the URL using
# its live scoring (``order_results`` + ``get_best_result`` with view
# weighting). ``preview_app_selection`` runs exactly that selection path
# without downloading, writing sidecars, or touching the filesystem, so the
# demo's middle column can call live code instead of a copy.

#: Audio providers the app downloads with (single source of truth).
_APP_AUDIO_PROVIDERS = ["youtube-music", "youtube"]


def build_app_meta(song: Any) -> Dict[str, Any]:
    """Build the ``meta`` wire map for *song*, mirroring ``buildMetaPayload``.

    Reads the same Spotify fields the Kotlin bridge forwards (title, artist
    list, album, duration seconds, cover URL) and returns the same five
    contract keys, so :func:`preview_app_selection` rebuilds the Song the
    same way :meth:`TrackDownloader.download` does on device.
    """
    name = getattr(song, "name", None)
    raw_artists = getattr(song, "artists", None) or []
    if isinstance(raw_artists, str):
        artists = [part.strip() for part in raw_artists.split(",") if part.strip()]
    else:
        try:
            artists = [str(part).strip() for part in list(raw_artists) if str(part).strip()]
        except TypeError:
            artists = []
    album = getattr(song, "album_name", None) or ""
    try:
        duration_sec = float(getattr(song, "duration", None) or 0)
    except (TypeError, ValueError):
        duration_sec = 0.0
    cover = getattr(song, "cover_url", None)
    return {
        "name": name,
        "artists": artists,
        "album": album if isinstance(album, str) else "",
        "duration_sec": duration_sec,
        "image_url": cover if isinstance(cover, str) and cover else None,
    }


def _coerce_meta_dict(meta: Any) -> Optional[Dict[str, Any]]:
    """Normalize bridge-passed *meta* into a plain Python dict.

    On Android, Chaquopy passes Kotlin ``Map``/``List`` objects as opaque Java
    proxies rather than Python ``dict``/``list``. The Kotlin bridge sends a
    ``LinkedHashMap`` (with an ``ArrayList`` for artists), so unwrap Java
    containers explicitly instead of rejecting them with ``isinstance``.
    """
    if isinstance(meta, dict):
        return meta
    if meta is None:
        return None
    entry_set = getattr(meta, "entrySet", None)
    if callable(entry_set):
        try:
            result: Dict[str, Any] = {}
            iterator = entry_set().iterator()
            while iterator.hasNext():
                entry = iterator.next()
                result[str(entry.getKey())] = entry.getValue()
            return result
        except Exception:  # noqa: BLE001 - fall through to other containers
            logger.debug("Could not coerce Java Map metadata", exc_info=True)
    items = getattr(meta, "items", None)
    if callable(items):
        try:
            return {str(key): value for key, value in items()}
        except Exception:  # noqa: BLE001 - unusable metadata
            logger.debug("Could not coerce mapping metadata", exc_info=True)
    return None


def _coerce_meta_artists(raw_artists: Any) -> Optional[List[str]]:
    """Normalize the artists field from a Python or Chaquopy Java container."""
    if isinstance(raw_artists, str):
        artists = [part.strip() for part in raw_artists.split(";") if part.strip()]
        return artists or None
    if not isinstance(raw_artists, (list, tuple)):
        # Chaquopy Java List proxy exposes toArray() returning a jarray, which
        # implements Python's sequence protocol.
        to_array = getattr(raw_artists, "toArray", None)
        if not callable(to_array):
            return None
        try:
            raw_artists = list(to_array())
        except Exception:  # noqa: BLE001 - unusable artists container
            logger.debug("Could not coerce Java List artists", exc_info=True)
            return None
    if not isinstance(raw_artists, (list, tuple)):
        return None
    artists = [part for part in raw_artists if isinstance(part, str) and part.strip()]
    return artists or None


def _build_song_from_meta(meta: Any, url: str) -> Optional[Any]:
    """Build a Song from bridge-passed *meta*, or None when unusable.

    Single implementation behind both :meth:`TrackDownloader._song_from_meta`
    and :func:`preview_app_selection`, so the demo preview and the device
    download path can never drift apart. Accepts both plain Python dict/list
    and Chaquopy Java Map/List proxies. Never raises.
    """
    try:
        meta_dict = _coerce_meta_dict(meta)
        if meta_dict is None:
            return None
        name = meta_dict.get("name")
        if not isinstance(name, str) or not name.strip():
            return None
        artists = _coerce_meta_artists(meta_dict.get("artists"))
        if not artists:
            return None

        album = meta_dict.get("album")
        album_name = album if isinstance(album, str) else ""
        try:
            duration = max(0, int(round(float(meta_dict.get("duration_sec") or 0))))
        except (TypeError, ValueError):
            duration = 0
        image_url = meta_dict.get("image_url")
        cover_url = image_url if isinstance(image_url, str) and image_url else None

        from spotdl.types.song import Song

        return Song.from_missing_data(
            name=name.strip(),
            artist=artists[0],
            artists=artists,
            song_id=extract_spotify_id(url) or "",
            duration=duration,
            url=url,
            genres=[],
            disc_number=1,
            disc_count=1,
            album_name=album_name,
            album_artist=artists[0],
            year=0,
            date="",
            track_number=1,
            tracks_count=1,
            explicit=False,
            publisher=artists[0],
            isrc=None,
            cover_url=cover_url,
            copyright_text=None,
            album_id="",
        )
    except Exception:  # noqa: BLE001 - preview/download callers fall back
        logger.debug("Could not build Song from meta", exc_info=True)
        return None


def _app_downloader_settings() -> Dict[str, Any]:
    """Spotdl settings matching :class:`TrackDownloader`'s search path.

    Single source for the provider list and scoring flags the preview and
    the real downloader share, so a future app change to providers or
    ``filter_results`` propagates to the demo automatically. ``output`` is
    never written during a preview search; it only satisfies Downloader's
    required settings schema.
    """
    return {
        "output": "{artists} - {title}.{output-ext}",
        "format": "mp3",
        "bitrate": "320k",
        "overwrite": "skip",
        "scan_for_songs": False,
        "audio_providers": list(_APP_AUDIO_PROVIDERS),
        "lyrics_providers": [],
        "yt_dlp_args": _js_runtime_ytdlp_args("--format bestaudio/best"),
        "ffmpeg": "ffmpeg",
        "threads": 1,
        "filter_results": True,
        "simple_tui": True,
        "print_errors": False,
        "log_level": "DEBUG",
        "generate_lrc": False,
        "sponsor_block": False,
        "create_skip_file": False,
        "respect_skip_file": False,
        "restrict": None,
    }


def _score_candidates(app_song: Any, candidates: Any, per_track_timeout: float) -> Dict[str, Any]:
    """Score already-fetched *candidates* with the live spotdl scoring.

    Calls ``spotdl.utils.matching.order_results`` (the same function
    ``AudioProvider.search`` uses) and, when it yields scored results, the
    live provider ``get_best_result`` view-aware pick — never a re-typed
    copy. Pure CPU when candidates carry cached ``views`` ints (YTM parsed
    at map time); only uncached (``views is None``) candidates trigger
    ``get_views`` lookups, each bounded to a small per-candidate budget
    with per-candidate ``0`` fallback so one slow/failing lookup cannot
    abort the whole view-weighting to ``max(scored)``. The outer deadline
    wrapper is kept to cap the total; no download, no file IO. Returns an
    ``app_video_id``/``app_url``/``app_reason`` dict (provider/query are
    filled in by the caller).
    """
    from spotdl.utils.matching import order_results

    results = list(candidates or [])
    if not results:
        return {"app_video_id": None, "app_url": None,
                "app_reason": "no candidates to score"}
    scored = order_results(results, app_song, None)
    if not scored:
        return {"app_video_id": None, "app_url": None,
                "app_reason": "live order_results filtered every candidate out"}
    best_url: Optional[str] = None
    best_result = None
    try:
        from spotdl.providers.audio.ytmusic import YouTubeMusic

        try:
            probe = YouTubeMusic()
        except Exception:  # noqa: BLE001 - fall back to pure scored order
            probe = None
        if probe is not None:
            # Resilient per-candidate get_views: separate small budget
            # (min(per_track_timeout slice, 3s)) + try/except fallback to 0
            # per candidate, so a single timeout/failure degrades that one
            # candidate instead of aborting the whole weighting. Cached
            # views ints bypass the network entirely inside get_best_result.
            try:
                _orig_get_views = probe.get_views
                try:
                    _n_candidates = len(scored)
                except Exception:  # noqa: BLE001 - defensive
                    _n_candidates = 0
                if per_track_timeout and per_track_timeout > 0 and _n_candidates > 0:
                    _per_candidate = min(
                        VIEWS_LOOKUP_MAX_BUDGET,
                        max(VIEWS_LOOKUP_MIN_BUDGET, per_track_timeout / max(1, _n_candidates)),
                    )
                elif per_track_timeout and per_track_timeout > 0:
                    _per_candidate = min(VIEWS_LOOKUP_MAX_BUDGET, per_track_timeout)
                else:
                    _per_candidate = VIEWS_LOOKUP_MAX_BUDGET

                def _bounded_get_views(
                    url: Any,
                    _orig: Callable = _orig_get_views,
                    _budget: float = _per_candidate,
                ) -> int:
                    try:
                        if _budget and _budget > 0:
                            return _call_with_deadline(_budget, _orig, url)
                        return _orig(url)
                    except Exception:  # noqa: BLE001 - per-candidate fallback
                        logger.debug(
                            "bounded get_views failed for %s, using 0", url
                        )
                        return 0

                probe.get_views = _bounded_get_views  # type: ignore[method-assign]
            except Exception:  # noqa: BLE001 - keep original get_views
                pass
            if per_track_timeout > 0:
                best_result, _score = _call_with_deadline(
                    per_track_timeout, probe.get_best_result, scored
                )
            else:
                best_result, _score = probe.get_best_result(scored)
            best_url = getattr(best_result, "url", None)
        else:
            raise RuntimeError("no probe provider")
    except Exception:  # noqa: BLE001 - fall back to top scored result
        try:
            best_result = max(scored.items(), key=lambda item: item[1])[0]
            best_url = getattr(best_result, "url", None)
        except Exception:  # noqa: BLE001 - reported below as no video id
            best_result = None
            best_url = None
    video_id = _extract_video_id(best_url)
    if not video_id and isinstance(best_url, str) and best_url.strip():
        for result in results:
            candidate_id = _extract_video_id(getattr(result, "url", None))
            if candidate_id and getattr(result, "url", None) == best_url:
                video_id = candidate_id
                break
        else:
            result_id = getattr(best_result, "result_id", None) if "best_result" in locals() else None
            if isinstance(result_id, str) and result_id.strip():
                video_id = result_id.strip()
    if not video_id:
        return {"app_video_id": None, "app_url": None,
                "app_reason": "live scoring picked a result without a video id"}
    return {
        "app_video_id": video_id,
        "app_url": _watch_url(video_id),
        "app_reason": "live spotdl order_results + get_best_result scoring",
    }


def preview_app_selection(
    song: Any,
    meta: Optional[Dict[str, Any]] = None,
    yt_id: Optional[str] = None,
    url: Optional[str] = None,
    per_track_timeout: float = DEFAULT_PER_TRACK_YT_TIMEOUT,
    downloader: Optional[Any] = None,
    candidates: Optional[Any] = None,
) -> Dict[str, Any]:
    """Dry-run the exact URL choice ``TrackDownloader.download`` would make.

    Mirrors the device: rebuilds the Song from *meta* (built with
    :func:`build_app_meta` when omitted, exactly like Kotlin
    ``buildMetaPayload`` does), pins ``download_url`` when *yt_id* is set,
    otherwise runs the live spotdl scoring (``order_results`` +
    ``get_best_result``) on the rebuilt Song. When *candidates* (already
    fetched provider results) are given they are scored in place with those
    same live functions, so no second search and no file IO happens;
    otherwise the live spotdl ``Downloader.search`` (same providers, same
    flags as :class:`TrackDownloader`) is run. Never downloads, never
    writes sidecars or files. Never raises: failures are reported as
    ``app_video_id`` None with an ``app_reason``.
    """
    spotify_url = url or getattr(song, "url", None) or ""
    if not isinstance(spotify_url, str):
        spotify_url = ""
    if meta is None:
        try:
            meta = build_app_meta(song)
        except Exception:  # noqa: BLE001 - fall back to the caller's song
            meta = None
    app_song = _build_song_from_meta(meta, spotify_url) if meta is not None else None
    if app_song is None:
        app_song = song
    try:
        from spotdl.utils.formatter import create_song_title

        app_query: Optional[str] = create_song_title(
            getattr(app_song, "name", None),
            getattr(app_song, "artists", None) or [],
            for_lyrics=False,
        )
    except Exception:  # noqa: BLE001 - query is informational only
        app_query = None
    app_provider = "+".join(_APP_AUDIO_PROVIDERS)

    if yt_id:
        video_id = _extract_video_id(f"https://www.youtube.com/watch?v={yt_id}") or yt_id
        return {
            "app_video_id": video_id,
            "app_url": _watch_url(video_id),
            "app_provider": app_provider,
            "app_query": app_query,
            "app_reason": "pre-resolved yt_id; download would use it directly without search",
        }
    if candidates is not None:
        try:
            scored = _score_candidates(app_song, candidates, per_track_timeout)
            if not scored.get("app_video_id"):
                return {
                    "app_video_id": None,
                    "app_url": None,
                    "app_provider": app_provider,
                    "app_query": app_query,
                    "app_reason": scored.get("app_reason") or "app scoring found no match",
                }
            scored.setdefault("app_provider", app_provider)
            scored.setdefault("app_query", app_query)
            return scored
        except Exception as exc:  # noqa: BLE001 - preview must never raise
            logger.debug("App preview scoring failed (%s)", type(exc).__name__)
            return {
                "app_video_id": None,
                "app_url": None,
                "app_provider": app_provider,
                "app_query": app_query,
                "app_reason": "app scoring failed (%s)" % type(exc).__name__,
            }
    if per_track_timeout <= 0:
        return {
            "app_video_id": None,
            "app_url": None,
            "app_provider": app_provider,
            "app_query": app_query,
            "app_reason": "no search budget (per_track_timeout<=0)",
        }
    try:
        search_fn = None
        owned = False
        spotdl_downloader = None
        if downloader is not None:
            inner = getattr(downloader, "_downloader", None)
            if inner is not None and hasattr(inner, "search"):
                spotdl_downloader = inner
            elif hasattr(downloader, "search"):
                spotdl_downloader = downloader
        if spotdl_downloader is None:
            from spotdl.download.downloader import Downloader as SpotdlDownloader

            spotdl_downloader = SpotdlDownloader(_app_downloader_settings())
            owned = True
        search_fn = spotdl_downloader.search
        try:
            found_url = _call_with_deadline(per_track_timeout, search_fn, app_song)
        finally:
            if owned:
                try:
                    loop = getattr(spotdl_downloader, "loop", None)
                    if loop is not None and not loop.is_closed():
                        loop.stop()
                except Exception:  # noqa: BLE001 - best effort only
                    pass
        video_id = _extract_video_id(found_url)
        if not video_id and isinstance(found_url, str) and found_url.strip():
            video_id = found_url.strip()
        if not video_id:
            return {
                "app_video_id": None,
                "app_url": None,
                "app_provider": app_provider,
                "app_query": app_query,
                "app_reason": "spotdl search returned no usable URL",
            }
        return {
            "app_video_id": video_id,
            "app_url": _watch_url(video_id),
            "app_provider": app_provider,
            "app_query": app_query,
            "app_reason": "live spotdl Downloader.search scoring (order_results + views)",
        }
    except Exception as exc:  # noqa: BLE001 - preview must never raise
        logger.debug("App preview search failed (%s)", type(exc).__name__)
        return {
            "app_video_id": None,
            "app_url": None,
            "app_provider": app_provider,
            "app_query": app_query,
            "app_reason": "app search failed (%s)" % type(exc).__name__,
        }


class TrackDownloader:
    """Downloads one track at a time through spotdl's programmatic API.

    Not thread-safe: create one instance per worker and use it from a single
    thread (the Kotlin wrapper serialises all calls).
    """

    def __init__(
        self,
        output_dir: Union[str, os.PathLike],
        bitrate: Union[int, str] = ALLOWED_BITRATES[-1],
        output_template: str = DEFAULT_TEMPLATE,
        ffmpeg: str = "ffmpeg",
        audio_providers: Optional[List[str]] = None,
        lyrics_providers: Optional[List[str]] = None,
        yt_dlp_args: Optional[str] = None,
        max_filename_length: int = 255,
        temp_sweep_age: float = DEFAULT_TEMP_SWEEP_AGE,
        duration_tolerance: float = DEFAULT_DURATION_TOLERANCE,
    ) -> None:
        from mutagen.mp3 import MP3  # noqa: F401  (validated at import, used in _validate)
        from spotdl.download.downloader import Downloader
        from spotdl.utils.config import get_temp_path

        self.output_dir = Path(output_dir).expanduser().resolve()
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.bitrate = _normalize_bitrate(bitrate)
        self.output_template = _normalize_template(output_template)
        self.max_filename_length = max_filename_length
        self.temp_sweep_age = temp_sweep_age
        self.duration_tolerance = duration_tolerance
        self.ffmpeg = ffmpeg

        if ffmpeg and shutil.which(ffmpeg) is None and not Path(ffmpeg).is_file():
            raise TrackDownloadError(
                ErrorKind.DEPENDENCY,
                f"ffmpeg not found on PATH ('{ffmpeg}'); the bundled binary must be "
                "exposed, e.g. by prepending its directory to PATH",
            )

        settings: Dict[str, Any] = {
            "output": self._template_joined(),
            "format": "mp3",
            "bitrate": self.bitrate,
            "overwrite": "skip",
            "scan_for_songs": False,
            "audio_providers": audio_providers or list(_APP_AUDIO_PROVIDERS),
            "lyrics_providers": lyrics_providers or [],
            "yt_dlp_args": _js_runtime_ytdlp_args(
                yt_dlp_args or "--format bestaudio/best"
            ),
            "ffmpeg": ffmpeg,
            "threads": 1,
            "filter_results": True,
            "simple_tui": True,  # no Rich TUI — headless Android
            "print_errors": False,
            "log_level": "DEBUG",
            "generate_lrc": False,
            "sponsor_block": False,
            "create_skip_file": False,
            "respect_skip_file": False,
            "restrict": None,
            "max_filename_length": max_filename_length,
        }
        try:
            _ensure_spotify_client()
            self._downloader = Downloader(settings)
        except Exception as exc:  # noqa: BLE001 - typed regardless of cause
            raise TrackDownloadError(
                _kind_for(exc), f"Could not initialise spotdl downloader: {exc}"
            ) from exc

        # Bridge spotdl's per-event tracker into our own on_progress hook.
        self._downloader.progress_handler.update_callback = self._on_spotdl_progress

        self._temp_dir = Path(get_temp_path())
        # Reference to the shared, process-level sidecar index (see
        # _get_sidecar_index); it is the same dict object for every downloader on
        # the same output directory, so it costs no extra memory.
        self._sidecar_index: Optional[Dict[str, Dict[str, Any]]] = None
        self._active_progress: Optional[Callable] = None
        self._shutdown_done = False

        # Hard-kill orphans (a prior download that never got to clean up).
        self.cleanup_temp()

    def _search(self, url: str) -> List[Any]:
        """Resolve *url* into fully-populated Song objects (Spotify metadata)."""
        from spotdl.utils.search import parse_query
        from yt_dlp import YoutubeDL  # local import: only needed for YouTube

        if _is_youtube_playlist_url(url):
            return self._search_youtube_playlist(url)
        if _is_youtube_video_url(url):
            # Leave player_client to yt-dlp's defaults: hardcoding stale
            # clients makes metadata extraction fail with
            # "Requested format is not available".
            video_opts: Dict[str, Any] = {
                "quiet": True,
                "no_warnings": True,
                "skip_download": True,
            }
            video_opts.update(_js_runtime_ytdlp_options())
            return self._search_youtube_video(
                url,
                YoutubeDL(video_opts),
            )
        return parse_query(
            query=[_normalize_spotify_url(url)],
            threads=self._downloader.settings["threads"],
            use_ytm_data=self._downloader.settings["ytm_data"],
            playlist_numbering=self._downloader.settings["playlist_numbering"],
            album_type=self._downloader.settings["album_type"],
            playlist_retain_track_cover=self._downloader.settings[
                "playlist_retain_track_cover"
            ],
        )

    def _search_youtube_video(self, url: str, ydl: Any) -> List[Any]:
        """Resolve a single YouTube video URL into a Song object via yt-dlp.

        spotdl's ``parse_query`` falls through to ``Song.from_search_term`` for
        plain YouTube video URLs (it only has special handling for YouTube Music
        and ``open.spotify.com`` URLs), which treats the entire URL as a search
        string and resolves to the wrong track. Extracting the metadata directly
        with yt-dlp and building a Song with ``download_url`` set avoids that.
        """
        from spotdl.types.song import Song

        info = ydl.extract_info(url, download=False)
        if not info:
            return []
        # If yt-dlp returns a list of formats, take the first entry.
        if isinstance(info, list):
            return []
        video_id = (
            info.get("id") or url.split("v=")[-1].split("&")[0] if "v=" in url else ""
        )
        title = _clean(info.get("title")) or "Untitled"
        artist = (
            _clean(info.get("uploader"))
            or _clean(info.get("artist"))
            or "Unknown Artist"
        )
        watch_url = f"https://www.youtube.com/watch?v={video_id}"
        song = Song.from_missing_data(
            name=title,
            artist=artist,
            artists=[artist],
            song_id=video_id,
            duration=info.get("duration") or 0,
            url=watch_url,
            download_url=watch_url,
            genres=[],
            disc_number=1,
            disc_count=1,
            album_name=info.get("album") or artist or "Unknown Album",
            album_artist=artist or "Unknown Artist",
            year=info.get("release_year") or 0,
            date=info.get("release_date") or "",
            track_number=1,
            tracks_count=1,
            explicit=False,
            publisher=artist or "Unknown Publisher",
            isrc=None,
            cover_url=_get_thumbnail_url(info) or None,
            copyright_text=None,
            album_id="",
        )
        return [song]

    def _search_youtube_playlist(self, url: str) -> List[Any]:
        """Resolve a YouTube playlist URL into Song objects via yt-dlp.

        Falls back to direct yt-dlp extraction when ytmusicapi (used by
        spotdl's ``parse_query``) cannot resolve the playlist.
        """
        yt_dlp_args = self._downloader.settings.get("yt_dlp_args") or ""
        # Use yt-dlp's default YouTube clients; a pinned list goes stale when
        # YouTube retires/changes clients.
        yt_opts: Dict[str, Any] = {
            "quiet": True,
            "no_warnings": True,
            "skip_download": True,
            "extract_flat": True,
        }
        yt_opts.update(_js_runtime_ytdlp_options())
        if yt_dlp_args:
            from spotdl.utils.formatter import args_to_ytdlp_options
            import shlex

            yt_opts = args_to_ytdlp_options(shlex.split(yt_dlp_args), yt_opts)

        songs: List[Any] = []
        from yt_dlp import YoutubeDL  # local import: only needed for YouTube playlists
        from spotdl.types.song import Song

        with YoutubeDL(yt_opts) as ydl:
            info = ydl.extract_info(url, download=False)
            if not info or not info.get("entries"):
                return songs
            for entry in info["entries"]:
                if not entry:
                    continue
                if _is_unavailable_youtube_entry(entry):
                    continue
                video_id = entry.get("id")
                if not video_id:
                    continue
                title = entry.get("title") or entry.get("description") or ""
                artist = entry.get("uploader") or "Unknown Artist"
                watch_url = f"https://www.youtube.com/watch?v={video_id}"
                song = Song.from_missing_data(
                    name=title,
                    artist=artist,
                    artists=[artist],
                    song_id=video_id,
                    duration=entry.get("duration") or 0,
                    url=watch_url,
                    download_url=watch_url,
                    genres=[],
                    disc_number=1,
                    disc_count=1,
                    album_name=entry.get("album") or artist,
                    album_artist=artist,
                    year=entry.get("release_year") or 0,
                    date=entry.get("release_date") or "",
                    track_number=1,
                    tracks_count=1,
                    explicit=False,
                    publisher=artist,
                    isrc=None,
                    cover_url=_get_thumbnail_url(entry) or None,
                    copyright_text=None,
                    album_id="",
                )
                songs.append(song)
        return songs

    def _template_joined(self) -> str:
        template = self.output_template
        if not template.endswith(".{output-ext}"):
            for ext in (".mp3", ".m4a", ".flac", ".opus", ".wav"):
                if template.endswith(ext):
                    template = template[: -len(ext)]
                    break
            template += ".{output-ext}"
        return str(self.output_dir / template)

    def _output_path_for_song(self, song: Any) -> Path:
        """Compute the exact path spotdl will write for *song*."""
        from spotdl.utils.formatter import create_file_name

        try:
            return create_file_name(
                song=song,
                template=self._template_joined(),
                file_extension="mp3",
                restrict=None,
                file_name_length=self.max_filename_length,
            )
        except ValueError:
            title = sanitize_filename((song.name or "song")[:60])
            artist = sanitize_filename((song.artist or "artist")[:40])
            return self.output_dir / f"{artist} - {title}.mp3"

    def _build_sidecar_index(self) -> Dict[str, Dict[str, Any]]:
        """Build a fresh index for this instance's output dir.

        The authoritative index is shared process-wide (see
        :func:`_get_sidecar_index`); this helper is retained as a thin,
        side-effect-free builder for callers that need an independent snapshot.
        """
        return _build_sidecar_index_for(self.output_dir)

    def _find_sidecar(
        self, spotify_id: Optional[str], url: str
    ) -> Optional[Tuple[Path, Path]]:
        """Return ``(mp3, sidecar)`` for an already-downloaded track, else None.

        Uses the shared, process-level index so the sidecar set is scanned at
        most once per output directory for the whole process (the old per
        instance index re-read/re-parsed every sidecar on every track).
        """
        index = _get_sidecar_index(self.output_dir)
        self._sidecar_index = index  # borrow a reference; dropped on shutdown()

        def lookup(candidate: Dict[str, Dict[str, Any]]) -> Optional[Tuple[Path, Path]]:
            for key in (spotify_id, url):
                if not key:
                    continue
                entry = candidate.get(key)
                if entry is not None and entry["file"].exists():
                    return entry["file"], entry["path"]
            return None

        hit = lookup(index)
        if hit is not None:
            return hit
        # Possible stale index (a sidecar was deleted externally). Rebuild once.
        if _sidecar_index_has_missing_files(index):
            _invalidate_sidecar_index(self.output_dir)
            index = _get_sidecar_index(self.output_dir)
            self._sidecar_index = index
            hit = lookup(index)
            if hit is not None:
                return hit
        return None

    def _write_sidecar(self, song: Any, mp3: Path) -> None:
        info: Dict[str, Any] = {
            "schema": SIDECAR_SCHEMA,
            "spotify_id": song.song_id,
            "url": song.url,
            "title": song.name,
            "artists": list(song.artists or []),
            "album": song.album_name,
            "bitrate": self.bitrate,
            "downloaded_at": int(time.time()),
            "file": mp3.name,
        }
        lyrics = getattr(song, "lyrics", None)
        if lyrics:
            info["lyrics"] = lyrics
        sidecar = mp3.with_name(mp3.name + SIDECAR_EXT)
        tmp = sidecar.with_name("." + sidecar.name + ".tmp")
        tmp.write_text(json.dumps(info, ensure_ascii=True, indent=2), encoding="utf-8")
        os.replace(tmp, sidecar)
        # Register the new sidecar in the shared index incrementally instead of
        # invalidating it: the next _find_sidecar call sees it without rescanning
        # (or re-parsing) every sidecar in the directory.
        _add_sidecar_to_index(self.output_dir, song.song_id, song.url, sidecar, mp3)

    def _snapshot_temp(self) -> set:
        if not self._temp_dir.is_dir():
            return set()
        try:
            return set(self._temp_dir.iterdir())
        except OSError:
            return set()

    def _cleanup_attempt(self, before: set) -> None:
        """Remove temp files created by the attempt that just finished."""
        if not self._temp_dir.is_dir():
            return
        try:
            for path in self._temp_dir.iterdir():
                if path not in before:
                    try:
                        path.unlink()
                    except OSError:
                        pass
        except OSError:
            pass

    def cleanup_temp(self, age_seconds: Optional[float] = None) -> int:
        """Delete orphaned temp files left by killed/interrupted downloads."""
        threshold = time.time() - (
            age_seconds if age_seconds is not None else self.temp_sweep_age
        )
        removed = 0
        if not self._temp_dir.is_dir():
            return 0
        for path in self._temp_dir.iterdir():
            try:
                if path.is_file() and path.stat().st_mtime < threshold:
                    path.unlink()
                    removed += 1
            except OSError:
                continue
        return removed

    def _on_spotdl_progress(self, tracker: Any, message: str) -> None:
        """Relay spotdl's per-event tracker into the caller's on_progress hook."""
        hook = self._active_progress
        if hook is None:
            return
        try:
            percent = min(100, max(0, int(getattr(tracker, "progress", 0) or 0)))
        except (TypeError, ValueError):
            percent = 0
        _fire(hook, percent, message or "")

    def _fallback_search_yt_id(self, song: Any) -> Optional[str]:
        """Broader search when the pre-resolved yt_id fails (YTM first, YT fallback)."""
        try:
            title = getattr(song, "name", "") or ""
            artists = getattr(song, "artists", []) or []
            artist_str = artists[0] if artists else ""
            queries = [
                f"{title} {artist_str}",
                f"{title} {artist_str} official",
                f"{title} {artist_str} music video",
            ]
            for query in queries:
                if not query.strip():
                    continue
                try:
                    results = _get_yt_provider().get_results(
                        query, filter="songs", ignore_spelling=True, limit=FALLBACK_SEARCH_LIMIT
                    )
                    video_id = _first_result_video_id(results)
                    if video_id:
                        logger.debug("Fallback search found video_id=%s for query=%s", video_id, query)
                        return video_id
                except Exception as exc:
                    logger.debug("Fallback YTM search failed for query=%s: %s", query, exc)
                try:
                    results = _get_youtube_fallback_provider().get_results(
                        query, limit=FALLBACK_SEARCH_LIMIT
                    )
                    video_id = _first_result_video_id(results)
                    if video_id:
                        logger.debug("Fallback YouTube search found video_id=%s for query=%s", video_id, query)
                        return video_id
                except Exception as exc:
                    logger.debug("Fallback YouTube search failed for query=%s: %s", query, exc)
                    continue
            return None
        except Exception as exc:
            logger.debug("Fallback search initialization failed: %s", exc)
            return None

    def _fallback_download_youtube(
        self,
        song: Any,
        url: str,
        on_start: Any,
        on_complete: Any,
        active_progress: Any,
        result_fn: Any,
    ) -> Dict[str, Any]:
        """Retry download using regular YouTube instead of YouTube Music.

        Creates a fresh spotdl Downloader configured with only the plain
        ``"youtube"`` audio provider, then attempts the same download pipeline.
        This is the broad fallback that covers cases where YouTube Music fails
        but the audio is still available on regular YouTube.
        """
        try:
            from spotdl.download.downloader import Downloader as SpotdlDownloader

            fallback_settings: Dict[str, Any] = {
                "output": self._template_joined(),
                "format": "mp3",
                "bitrate": self.bitrate,
                "overwrite": "skip",
                "scan_for_songs": False,
                "audio_providers": ["youtube"],
                "lyrics_providers": [],
                "yt_dlp_args": _js_runtime_ytdlp_args(""),
                "ffmpeg": self.ffmpeg,
                "threads": 1,
                "filter_results": True,
                "simple_tui": True,
                "print_errors": False,
                "log_level": "DEBUG",
                "generate_lrc": False,
                "sponsor_block": False,
                "create_skip_file": False,
                "respect_skip_file": False,
                "restrict": None,
                "max_filename_length": self.max_filename_length,
            }
            fallback_downloader = SpotdlDownloader(fallback_settings)
            fallback_downloader.progress_handler.update_callback = self._on_spotdl_progress

            # Temporarily swap in the fallback downloader
            original_downloader = self._downloader
            self._downloader = fallback_downloader
            try:
                logger.info("Attempting YouTube (non-Music) fallback for %s", getattr(song, "name", url))
                return self._download_song(
                    song, url, on_start, on_complete, active_progress, result_fn
                )
            finally:
                self._downloader = original_downloader
                # The fallback owns its own event loop + YoutubeDL instances;
                # release them now instead of leaking them into the native heap.
                _release_spotdl_downloader(fallback_downloader)
        except Exception as exc:
            logger.debug("YouTube fallback failed: %s", exc)
            raise

    def download(
        self,
        url: str,
        on_start: Any = None,
        on_complete: Any = None,
        on_progress: Any = None,
        yt_id: Optional[str] = None,
        meta: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        """Download one track (see component TESTS.md T-030..T-041)."""
        if not isinstance(url, str) or not url.strip():
            raise TrackDownloadError(ErrorKind.NO_TRACK, "Empty track URL")
        url = url.strip()

        if _is_spotify_url(url) and extract_spotify_id(url) is None:
            raise TrackDownloadError(
                ErrorKind.NO_TRACK,
                f"Expected a single Spotify track URL/URI, got: {url}",
            )

        on_start = _as_callable(on_start, _START_NAMES)
        on_complete = _as_callable(on_complete, _COMPLETE_NAMES)
        self._active_progress = _as_callable(on_progress, _PROGRESS_NAMES)

        def result(
            status: str,
            output_path: Optional[str] = None,
            song: Optional[Any] = None,
            track: Optional[Dict[str, Any]] = None,
            error: Optional[str] = None,
            kind: Optional[str] = None,
        ) -> Dict[str, Any]:
            payload: Dict[str, Any] = {"status": status, "url": url}
            payload.update(_track_dict(song) if song is not None else (track or {}))
            payload["output_path"] = output_path
            payload["bitrate"] = self.bitrate
            if output_path and os.path.exists(output_path):
                try:
                    payload["file_size"] = os.path.getsize(output_path)
                except OSError:
                    payload["file_size"] = None
            else:
                payload["file_size"] = None
            payload["error_type"] = kind
            payload["error"] = error
            payload["yt_url"] = f"https://www.youtube.com/watch?v={yt_id}" if yt_id else None
            if song is not None:
                payload["yt_name"] = getattr(song, "name", None)
                _artists = getattr(song, "artists", None) or []
                payload["yt_channel"] = _artists[0] if _artists else None
            else:
                payload["yt_name"] = None
                payload["yt_channel"] = None
            return payload

        # 1) Sidecar fast path — zero network.
        spotify_id = extract_spotify_id(url)
        hit = self._find_sidecar(spotify_id, url)
        if hit is not None:
            mp3, sidecar = hit
            try:
                info = json.loads(sidecar.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                info = {}
            _fire(on_start, info or {"url": url})
            _fire(on_complete, result("SKIPPED", str(mp3), track=info))
            return result("SKIPPED", str(mp3), track=info)

        # 2) Resolve metadata (network — Spotify only).
        #
        # Fast path: Kotlin already fetched the Spotify metadata at fetch time
        # and passes it through the bridge as ``meta``, so we can build the
        # Song locally and skip the per-track Spotify re-fetch entirely (bulk
        # downloads would otherwise hammer the API and hit rate limits).
        # Absent/invalid ``meta`` falls back to the legacy search unchanged.
        song = self._song_from_meta(meta, url)
        if song is None:
            try:
                songs = self._search(url)
            except Exception as exc:  # noqa: BLE001 - typed regardless of cause
                raise TrackDownloadError(
                    _kind_for(exc), f"Could not resolve track metadata for {url}: {exc}"
                ) from exc
            if not songs:
                raise TrackDownloadError(ErrorKind.NO_TRACK, f"No track found for: {url}")
            song = songs[0]

        if yt_id:
            song.download_url = f"https://www.youtube.com/watch?v={yt_id}"
        print(
            f"[GHOSTIFY_DEBUG] download: yt_id={yt_id} download_url={getattr(song, 'download_url', None)} song={getattr(song, 'name', None)}",
            flush=True,
        )

        try:
            return self._download_song(
                song, url, on_start, on_complete, self._active_progress, result
            )
        except TrackDownloadError as exc:
            if exc.kind not in (ErrorKind.AUDIO_UNAVAILABLE, ErrorKind.SEARCH_FAILED):
                raise

            # Step 1: If we had a pre-resolved yt_id, try a broader YT Music search
            if yt_id and exc.kind == ErrorKind.AUDIO_UNAVAILABLE:
                logger.info(
                    "Download failed with AUDIO_UNAVAILABLE for yt_id=%s, attempting fallback search",
                    yt_id,
                )
                fallback_yt_id = self._fallback_search_yt_id(song)
                if fallback_yt_id and fallback_yt_id != yt_id:
                    song.download_url = f"https://www.youtube.com/watch?v={fallback_yt_id}"
                    print(
                        f"[GHOSTIFY_DEBUG] download fallback: yt_id={fallback_yt_id} download_url={song.download_url}",
                        flush=True,
                    )
                    try:
                        return self._download_song(
                            song, url, on_start, on_complete, self._active_progress, result
                        )
                    except TrackDownloadError:
                        pass  # Fall through to Step 2

            # Step 2: Try downloading from regular YouTube (non-Music)
            logger.info(
                "Attempting YouTube (non-Music) fallback for %s", getattr(song, "name", url),
            )
            return self._fallback_download_youtube(
                song, url, on_start, on_complete, self._active_progress, result
            )

    def _song_from_meta(self, meta: Any, url: str) -> Optional[Any]:
        """Build a Song from bridge-passed fetch-time metadata, or None.

        Kotlin stores title/artists/album/duration/cover when the user picks a
        track; passing it here lets :meth:`download` skip the Spotify API.
        Returns None (never raises) for absent or unusable *meta* so the caller
        falls back to the legacy ``_search`` resolution path. Delegates to
        :func:`_build_song_from_meta` so the download path and the dry-run
        preview share one implementation.
        """
        return _build_song_from_meta(meta, url)

    def _download_song(
        self,
        song: Any,
        url: str,
        on_start: Any,
        on_complete: Any,
        active_progress: Any,
        result_fn: Any,
    ) -> Dict[str, Any]:
        """Shared download pipeline for a pre-resolved song.

        Used by both :meth:`download` (single-track) and
        :meth:`download_playlist` (YouTube playlist) so the exact same
        validation, sidecar, and cleanup logic applies to every track.
        """
        # 3) Canonical identity re-check now that we know the real URL.
        hit = self._find_sidecar(song.song_id, song.url)
        if hit is not None:
            mp3, sidecar = hit
            if mp3.exists():
                try:
                    info = json.loads(sidecar.read_text(encoding="utf-8"))
                except (OSError, ValueError):
                    info = {}
                lyrics = getattr(song, "lyrics", None) or info.get("lyrics")
                _fire(on_start, _track_dict(song))
                payload = result_fn("SKIPPED", str(mp3), song=song, track=info)
                if lyrics:
                    payload["lyrics"] = lyrics
                _fire(on_complete, payload)
                return payload

        expected = self._output_path_for_song(song)
        existed_before = expected.exists()

        _fire(active_progress, 0, "Preparing")
        _fire(on_start, _track_dict(song))

        before = self._snapshot_temp()
        error_count = len(self._downloader.errors)
        path: Optional[Path] = None
        print(
            f"[GHOSTIFY_DEBUG] _download_song: download_url={getattr(song, 'download_url', None)} duration={getattr(song, 'duration', None)}",
            flush=True,
        )
        # Live pooled scoring: when nothing pins a URL (normal Spotify,
        # yt_id is None), leave download_url as None so
        # Downloader.search_and_download -> Downloader.search (pooled YT+YTM
        # + set scorer + YTM+5 + forbidden-5 + step4-off) picks the URL.
        # Pinned paths (yt_id from fetch/YouTube origin, YouTube
        # video/playlist download_url) still bypass search by design.
        recovered = False
        try:
            _song, path = self._downloader.search_and_download(song)
        except BaseException as exc:  # noqa: BLE001 - KeyboardInterrupt etc.
            self._cleanup_attempt(before)
            # If the audio file landed on disk despite the error (e.g. download
            # succeeded but metadata tagging failed), recover it instead of
            # treating the whole download as a failure.
            if expected.exists() and expected.stat().st_size > 0:
                logger.warning(
                    "Download raised %s but file exists at %s — recovering",
                    type(exc).__name__,
                    expected,
                )
                _song = song
                path = expected
                recovered = True
            elif isinstance(exc, TrackDownloadError):
                raise
            else:
                raise TrackDownloadError(_kind_for(exc), str(exc)) from exc
        finally:
            self._active_progress = None

        if path is None:
            self._cleanup_attempt(before)
            new_errors = self._downloader.errors[error_count:]
            message = new_errors[-1] if new_errors else "spotdl returned no result"
            kind = _kind_from_error_text(message)
            self._remove_failed_artifact(expected, existed_before)
            raise TrackDownloadError(kind, message)

        path = Path(path)

        # 5) Integrity validation — skip for recovered files (audio downloaded
        #    OK but tagging failed; tags are non-fatal).
        if recovered:
            warnings: List[str] = ["metadata tagging skipped (recovered)"]
        else:
            warnings = self._validate(path, song)
        logger.info("Downloaded %s with warnings: %s", path, warnings or "none")

        # 6) Persist the sidecar so the next request skips without network.
        self._write_sidecar(song, path)

        # 7) Download complete.
        lyrics = getattr(_song, "lyrics", None)
        if not lyrics:
            lyrics = self._read_lyrics_from_mp3(path)
        payload = result_fn("DOWNLOADED", str(path), song=_song)
        if lyrics:
            payload["lyrics"] = lyrics
        _fire(on_complete, payload)
        return payload

    # -- playlist -------------------------------------------------------------- #

    def download_playlist(
        self,
        url: str,
        on_start: Any = None,
        on_complete: Any = None,
        on_progress: Any = None,
    ) -> List[Dict[str, Any]]:
        """Download every track from a YouTube playlist URL."""
        if not isinstance(url, str) or not url.strip():
            raise TrackDownloadError(ErrorKind.NO_TRACK, "Empty playlist URL")
        url = url.strip()
        if not _is_youtube_playlist_url(url):
            raise TrackDownloadError(
                ErrorKind.NO_TRACK,
                f"Expected a YouTube playlist URL, got: {url}",
            )

        on_start = _as_callable(on_start, _START_NAMES)
        on_complete = _as_callable(on_complete, _COMPLETE_NAMES)
        self._active_progress = _as_callable(on_progress, _PROGRESS_NAMES)

        try:
            songs = self._search(url)
        except Exception as exc:  # noqa: BLE001
            raise TrackDownloadError(
                _kind_for(exc), f"Could not resolve playlist metadata for {url}: {exc}"
            ) from exc

        if not songs:
            raise TrackDownloadError(
                ErrorKind.NO_TRACK, f"No tracks found in playlist: {url}"
            )

        def playlist_result(
            status: str,
            output_path: Optional[str] = None,
            song: Optional[Any] = None,
            track: Optional[Dict[str, Any]] = None,
            error: Optional[str] = None,
            kind: Optional[str] = None,
        ) -> Dict[str, Any]:
            payload: Dict[str, Any] = {
                "status": status,
                "url": url,
                "position": song.song_id if song else None,
            }
            payload.update(_track_dict(song) if song is not None else (track or {}))
            payload["output_path"] = output_path
            payload["bitrate"] = self.bitrate
            if output_path and os.path.exists(output_path):
                try:
                    payload["file_size"] = os.path.getsize(output_path)
                except OSError:
                    payload["file_size"] = None
            else:
                payload["file_size"] = None
            payload["error_type"] = kind
            payload["error"] = error
            if song is not None and song.url:
                _vid = _extract_video_id(song.url)
                payload["yt_url"] = f"https://www.youtube.com/watch?v={_vid}" if _vid else None
                payload["yt_name"] = getattr(song, "name", None)
                _artists = getattr(song, "artists", None) or []
                payload["yt_channel"] = _artists[0] if _artists else None
            else:
                payload["yt_url"] = None
                payload["yt_name"] = None
                payload["yt_channel"] = None
            return payload

        _fire(on_start, {"status": "PLAYLIST", "url": url, "track_count": len(songs)})

        results: List[Dict[str, Any]] = []
        for song in songs:
            try:
                entry = self._download_song(
                    song,
                    song.url,
                    on_start,
                    on_complete,
                    self._active_progress,
                    playlist_result,
                )
            except TrackDownloadError as exc:
                if exc.kind in (ErrorKind.AUDIO_UNAVAILABLE, ErrorKind.SEARCH_FAILED):
                    # Step 1: Try broader YT Music search for AUDIO_UNAVAILABLE
                    if exc.kind == ErrorKind.AUDIO_UNAVAILABLE:
                        logger.info(
                            "Playlist download failed with AUDIO_UNAVAILABLE for song %s, attempting fallback search",
                            song.song_id,
                        )
                        fallback_yt_id = self._fallback_search_yt_id(song)
                        if fallback_yt_id:
                            original_url = song.download_url
                            song.download_url = f"https://www.youtube.com/watch?v={fallback_yt_id}"
                            try:
                                entry = self._download_song(
                                    song,
                                    song.url,
                                    on_start,
                                    on_complete,
                                    self._active_progress,
                                    playlist_result,
                                )
                            except TrackDownloadError:
                                song.download_url = original_url
                                # Step 2: Fall through to YouTube fallback
                                entry = None
                            else:
                                results.append(entry)
                                continue
                        else:
                            entry = None

                    # Step 2: Try YouTube (non-Music) fallback
                    if entry is None:
                        logger.info(
                            "Attempting YouTube (non-Music) fallback for %s",
                            getattr(song, "name", song.song_id),
                        )
                        try:
                            entry = self._fallback_download_youtube(
                                song,
                                song.url,
                                on_start,
                                on_complete,
                                self._active_progress,
                                playlist_result,
                            )
                        except TrackDownloadError as yt_exc:
                            entry = playlist_result(
                                "FAILED", song=song, error=str(yt_exc), kind=yt_exc.kind
                            )
                else:
                    entry = playlist_result(
                        "FAILED", song=song, error=str(exc), kind=exc.kind
                    )
            results.append(entry)

        _fire(
            on_complete,
            {"status": "PLAYLIST_DONE", "url": url, "track_count": len(results)},
        )
        return results

    def _remove_failed_artifact(
        self, path: Optional[Path], existed_before: bool
    ) -> None:
        """Remove a corrupt/partial output file without touching a pre-existing one."""
        if path is None:
            return
        try:
            if not path.exists():
                return
            if existed_before and path.stat().st_size > 0:
                return  # a real, pre-existing file — leave it alone
            path.unlink()
            sidecar = path.with_name(path.name + SIDECAR_EXT)
            if sidecar.exists():
                sidecar.unlink()
                # Keep the shared index honest: a deleted sidecar must not be
                # returned by a later _find_sidecar call.
                _remove_sidecar_from_index(self.output_dir, sidecar)
        except OSError:
            pass

    def _read_lyrics_from_mp3(self, path: Path) -> Optional[str]:
        """Read lyrics from MP3 ID3 USLT tags as fallback when spotdl doesn't populate them."""
        try:
            from mutagen.mp3 import MP3
            audio = MP3(str(path))
            uslt = audio.getall("USLT")
            if uslt:
                text = uslt[0].text
                if isinstance(text, list):
                    text = "\n".join(text)
                return text if text and text.strip() else None
        except Exception:  # noqa: BLE001 - best-effort
            pass
        return None

    def _validate(self, path: Path, song: Optional[Any]) -> List[str]:
        """Return validation warnings, raising VALIDATION_FAILED on fatal issues."""
        from mutagen.mp3 import MP3

        try:
            audio = MP3(str(path))
        except Exception as exc:  # noqa: BLE001 - not a readable MP3
            self._remove_failed_artifact(path, existed_before=False)
            raise TrackDownloadError(
                ErrorKind.VALIDATION_FAILED,
                f"Downloaded file is not a readable MP3: {exc}",
            ) from exc

        if audio.info is None or audio.info.length <= 0:
            self._remove_failed_artifact(path, existed_before=False)
            raise TrackDownloadError(
                ErrorKind.VALIDATION_FAILED, "Downloaded file has no audio stream"
            )

        if song is not None and getattr(song, "duration", None):
            expected_seconds = float(song.duration)
            if abs(audio.info.length - expected_seconds) > self.duration_tolerance:
                self._remove_failed_artifact(path, existed_before=False)
                raise TrackDownloadError(
                    ErrorKind.VALIDATION_FAILED,
                    f"Truncated download: file plays {audio.info.length:.1f}s but "
                    f"track is {expected_seconds:.1f}s",
                )
            try:
                actual_bytes = path.stat().st_size
                expected_bytes = int(
                    expected_seconds * int(self.bitrate[:-1]) * 1000 / 8
                )
                if expected_bytes > 0 and actual_bytes < expected_bytes * 0.6:
                    self._remove_failed_artifact(path, existed_before=False)
                    raise TrackDownloadError(
                        ErrorKind.VALIDATION_FAILED,
                        f"Truncated download: file is {actual_bytes} bytes but "
                        f"a {expected_seconds:.0f}s track at {self.bitrate} "
                        f"should be about {expected_bytes} bytes",
                    )
            except OSError:
                pass

        tags = audio.tags
        warnings: List[str] = []
        if tags is None:
            self._remove_failed_artifact(path, existed_before=False)
            raise TrackDownloadError(
                ErrorKind.VALIDATION_FAILED, "Downloaded MP3 has no ID3 tags"
            )
        if not tags.get("TIT2"):
            self._remove_failed_artifact(path, existed_before=False)
            raise TrackDownloadError(
                ErrorKind.VALIDATION_FAILED, "Downloaded MP3 is missing its title tag"
            )
        if not tags.get("TPE1"):
            self._remove_failed_artifact(path, existed_before=False)
            raise TrackDownloadError(
                ErrorKind.VALIDATION_FAILED, "Downloaded MP3 is missing its artist tag"
            )
        if not tags.get("TALB"):
            warnings.append("album tag missing")
        if not any(key.startswith("APIC") for key in tags.keys()):
            if song is not None and getattr(song, "cover_url", None):
                warnings.append("cover art missing")
        return warnings

    def expected_output_path(self, url: str) -> Optional[str]:
        """Return the path this track would be written to, or None if unknown."""
        if not isinstance(url, str) or not url.strip():
            return None
        hit = self._find_sidecar(extract_spotify_id(url), url.strip())
        if hit is not None:
            return str(hit[0])
        try:
            songs = self._search(url.strip())
        except Exception:  # noqa: BLE001 - best effort, caller may retry
            return None
        if not songs:
            return None
        return str(self._output_path_for_song(songs[0]))

    # -- teardown -------------------------------------------------------------- #

    def shutdown(self) -> None:
        """Release the native/CPython resources this instance owns.

        The Kotlin wrapper builds a fresh :class:`TrackDownloader` per track, and
        each one owns a spotdl ``Downloader`` that (see
        ``spotdl/download/downloader.py``) creates its own asyncio event loop
        (``asyncio.new_event_loop()`` + ``asyncio.set_event_loop()``) and one
        ``yt_dlp.YoutubeDL`` per audio provider.  Because those are only
        reachable through reference cycles (loop <-> tasks <-> handlers), CPython
        does not reclaim them promptly; the native heap therefore grew ~74 MB ->
        ~2.9 GB over a bulk run and Android killed the process (``LOW_MEMORY``).

        Idempotent and exception-safe: safe to call twice, on a partially
        initialised instance, or after ``__init__`` failed.  The Kotlin bridge
        calls this on the object returned by :func:`make_downloader`.
        """
        if getattr(self, "_shutdown_done", False):
            return
        self._shutdown_done = True

        # Release the spotdl Downloader: per-provider YoutubeDL handlers first,
        # then its private asyncio loop, then detach the loop from this thread.
        _release_spotdl_downloader(getattr(self, "_downloader", None))
        _release_thread_local_providers()

        # Drop references so CPython can reclaim the native objects immediately
        # instead of at interpreter shutdown.
        self._downloader = None
        self._sidecar_index = None
        self._active_progress = None

    def __del__(self) -> None:
        try:
            self.shutdown()
        except Exception:  # noqa: BLE001 - a finalizer must never raise
            pass


def _track_dict(song: Any) -> Dict[str, Any]:
    return {
        "url": song.url,
        "spotify_id": song.song_id,
        "title": song.name,
        "artists": ", ".join(song.artists or []),
        "album": song.album_name,
        "duration_ms": (song.duration * 1000) if song.duration else None,
    }


# --------------------------------------------------------------------------- #
# Module-level convenience API (what Kotlin/Chaquopy calls).
# --------------------------------------------------------------------------- #


def make_downloader(
    output_dir: Union[str, os.PathLike],
    bitrate: Union[int, str] = ALLOWED_BITRATES[-1],
    output_template: str = DEFAULT_TEMPLATE,
    ffmpeg: str = "ffmpeg",
    audio_providers: Optional[List[str]] = None,
    lyrics_providers: Optional[List[str]] = None,
    yt_dlp_args: Optional[str] = None,
    **kwargs: Any,
) -> TrackDownloader:
    """Build a :class:`TrackDownloader` (positional args for the Kotlin bridge)."""
    # Chaquopy passes Java lists as opaque proxy objects that Python can't
    # iterate, so we convert on receipt.  Default to musixmatch+azlyrics
    # when the Kotlin side doesn't pass lyrics providers (null / empty).
    # Genius is excluded because its public token is frequently rate-limited (HTTP 429).
    if audio_providers is not None:
        audio_providers = list(audio_providers)
    if lyrics_providers is not None:
        lyrics_providers = list(lyrics_providers)
    else:
        lyrics_providers = ["synced"]
    return TrackDownloader(
        output_dir=output_dir,
        bitrate=bitrate,
        output_template=output_template,
        ffmpeg=ffmpeg,
        audio_providers=audio_providers,
        lyrics_providers=lyrics_providers,
        yt_dlp_args=yt_dlp_args,
        **kwargs,
    )


def download(
    downloader: TrackDownloader,
    url: str,
    on_start: Any = None,
    on_complete: Any = None,
    on_progress: Any = None,
    yt_id: Optional[str] = None,
    meta: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """Download one track via an existing :class:`TrackDownloader`."""
    if not isinstance(downloader, TrackDownloader):
        raise TypeError(
            "downloader must be a TrackDownloader (create it with make_downloader)"
        )
    return downloader.download(
        url, on_start=on_start, on_complete=on_complete, on_progress=on_progress,
        yt_id=yt_id, meta=meta,
    )


def download_playlist(
    downloader: TrackDownloader,
    url: str,
    on_start: Any = None,
    on_complete: Any = None,
    on_progress: Any = None,
) -> List[Dict[str, Any]]:
    """Download all tracks from a YouTube playlist via an existing downloader."""
    if not isinstance(downloader, TrackDownloader):
        raise TypeError(
            "downloader must be a TrackDownloader (create it with make_downloader)"
        )
    return downloader.download_playlist(
        url, on_start=on_start, on_complete=on_complete, on_progress=on_progress
    )


def expected_output_path(downloader: TrackDownloader, url: str) -> Optional[str]:
    """Return the path *url* would be written to (see TrackDownloader)."""
    if not isinstance(downloader, TrackDownloader):
        raise TypeError(
            "downloader must be a TrackDownloader (create it with make_downloader)"
        )
    return downloader.expected_output_path(url)


def cleanup_temp(
    downloader: TrackDownloader, age_seconds: Optional[float] = None
) -> int:
    """Delete orphaned temp files left by interrupted downloads."""
    if not isinstance(downloader, TrackDownloader):
        raise TypeError(
            "downloader must be a TrackDownloader (create it with make_downloader)"
        )
    return downloader.cleanup_temp(age_seconds)


def shutdown(downloader: TrackDownloader) -> None:
    """Release a :class:`TrackDownloader`'s native resources.

    Module-level counterpart of :meth:`TrackDownloader.shutdown` so the Kotlin
    bridge can call ``ghostify_dl.shutdown(handle)`` (idempotent, never raises for
    a valid instance).
    """
    if not isinstance(downloader, TrackDownloader):
        raise TypeError(
            "downloader must be a TrackDownloader (create it with make_downloader)"
        )
    downloader.shutdown()


def fetch_lyrics(name: str, artists: str, provider: str = "synced") -> Optional[str]:
    """Fetch lyrics for a track without downloading it.

    Returns the LRC text or None if no lyrics were found.
    """
    import syncedlyrics.providers.base as _base

    _orig_default = _base.TimeoutSession.request.__defaults__
    try:
        _base.TimeoutSession.request.__defaults__ = (LYRICS_CONNECT_TIMEOUT, LYRICS_READ_TIMEOUT)
        if provider == "genius":
            from spotdl.providers.lyrics.genius import Genius
            lyrics_provider = Genius()
        elif provider == "musixmatch":
            from spotdl.providers.lyrics.musixmatch import MusixMatch
            lyrics_provider = MusixMatch()
        elif provider == "azlyrics":
            from spotdl.providers.lyrics.azlyrics import AzLyrics
            lyrics_provider = AzLyrics()
        else:
            from spotdl.providers.lyrics.synced import Synced
            lyrics_provider = Synced()
        return lyrics_provider.get_lyrics(name, [artists])
    finally:
        _base.TimeoutSession.request.__defaults__ = _orig_default


DIAGNOSTICS_CUSTOM_VERSION = "my libs"
DIAGNOSTICS_MISSING_VERSION = "not installed"
DIAGNOSTICS_MISSING_ERROR = "ImportError"
DIAGNOSTICS_UNKNOWN_VERSION = "unknown"

_VERSION_ATTRS = ("__version__", "version", "VERSION")

_DIAGNOSTIC_MODULES: Tuple[Tuple[str, Optional[str], bool], ...] = (
    ("spotdl", "spotdl", False),
    ("yt_dlp", "yt-dlp", False),
    ("ytmusicapi", "ytmusicapi", False),
    ("requests", "requests", False),
    ("curl_cffi", "curl_cffi", False),
    ("spotapi", "spotapi", False),
    ("SpotipyFree", "spotipyfree", False),
    ("syncedlyrics", "syncedlyrics", False),
    ("rapidfuzz", "rapidfuzz", False),
    ("jev_selector", None, True),
    ("ghostify_dl", None, True),
)


def _diagnostics_version_value(value: Any) -> Optional[str]:
    if isinstance(value, str):
        return value.strip() or None
    if isinstance(value, types.ModuleType):
        return _diagnostics_version_value(getattr(value, "__version__", None))
    return None


def _diagnostics_module_version(module: Any, distribution: Optional[str]) -> Optional[str]:
    for attr in _VERSION_ATTRS:
        found = _diagnostics_version_value(getattr(module, attr, None))
        if found:
            return found
    if not distribution:
        return None
    try:
        from importlib import metadata

        return str(metadata.version(distribution)).strip() or None
    except Exception:  # noqa: BLE001 - metadata is best effort
        return None


def _diagnostics_module_source(module: Any) -> str:
    path = getattr(module, "__file__", None)
    if path is None:
        return ""
    try:
        return str(path)
    except Exception:  # noqa: BLE001 - exotic path objects stay unreported
        return ""


def _diagnostics_import(module_name: str) -> Tuple[Any, Optional[str]]:
    if module_name == __name__:
        return sys.modules.get(__name__), None
    try:
        return _import(module_name), None
    except Exception as exc:  # noqa: BLE001 - an optional module may be absent
        logger.debug(
            "library_diagnostics: %s unavailable (%s)", module_name, type(exc).__name__
        )
        return None, type(exc).__name__


def _diagnostics_row(
    module_name: str,
    module: Any,
    error: Optional[str],
    distribution: Optional[str],
    custom: bool,
) -> Dict[str, Any]:
    if module is None:
        return {
            "name": module_name,
            "version": DIAGNOSTICS_MISSING_VERSION,
            "source": "",
            "error": error or DIAGNOSTICS_MISSING_ERROR,
        }
    if custom:
        version = DIAGNOSTICS_CUSTOM_VERSION
    else:
        version = (
            _diagnostics_module_version(module, distribution) or DIAGNOSTICS_UNKNOWN_VERSION
        )
    return {
        "name": module_name,
        "version": version,
        "source": _diagnostics_module_source(module),
        "error": None,
    }


def library_diagnostics() -> List[Dict[str, Any]]:
    """Report the loaded version and file of every Python library the app uses."""
    rows: List[Dict[str, Any]] = []
    for module_name, distribution, custom in _DIAGNOSTIC_MODULES:
        module, error = _diagnostics_import(module_name)
        rows.append(
            _diagnostics_row(module_name, module, error, distribution, custom)
        )
    return rows


def library_diagnostics_report() -> Dict[str, Any]:
    """Return [library_diagnostics] plus the interpreter it was read from."""
    import platform

    return {
        "python_version": platform.python_version(),
        "implementation": platform.python_implementation(),
        "executable": sys.executable,
        "libraries": library_diagnostics(),
    }
