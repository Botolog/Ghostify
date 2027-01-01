"""Global queued rate limiter for every lrclib.net HTTP request.

Every request made to lrclib.net from the web UI must go through
``lrclib_get`` / ``lrclib_request`` so all endpoints share one process-wide
queue and a hard cap of 40 requests per rolling 60-second window (by default).
Requests wait in the queue instead of failing when the budget is full; this
mirrors a promise semaphore/rate limiter in JS.
"""

from __future__ import annotations

import os
import threading
import time
from collections import deque
from typing import Any, Deque, Dict, Optional
from urllib.parse import urlparse

import requests

LRCLIB_BASE_URL = "https://lrclib.net"
DEFAULT_MAX_REQUESTS = 40
DEFAULT_WINDOW_SECONDS = 60.0

# Backend switch: "local" routes every LRCLIB request to the local SQLite
# wrapper (no rate limit queue); "online" uses lrclib.net through the limiter.
# Override with GHOSTIFY_LRCLIB_BACKEND=online|local without touching code.
DEFAULT_LRCLIB_BACKEND = "local"
LOCAL_WRAPPER_URL = "http://127.0.0.1:8766"


def _env_positive_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or not str(raw).strip():
        return default
    try:
        value = int(float(raw))
    except (TypeError, ValueError):
        return default
    return max(1, value)


def _env_positive_float(name: str, default: float) -> float:
    raw = os.environ.get(name)
    if raw is None or not str(raw).strip():
        return default
    try:
        value = float(raw)
    except (TypeError, ValueError):
        return default
    return value if value > 0 else default


class LrclibRateLimiter:
    """Rolling-window rate limiter: at most N requests per W seconds total.

    ``acquire`` blocks until a slot is available (queued) and records the
    request start time. Thread-safe and shared process-wide via ``_LIMITER``.
    """

    def __init__(self, max_requests: int = DEFAULT_MAX_REQUESTS, window_seconds: float = DEFAULT_WINDOW_SECONDS) -> None:
        self.max_requests = max(1, int(max_requests))
        self.window_seconds = float(window_seconds) if float(window_seconds) > 0 else DEFAULT_WINDOW_SECONDS
        self._timestamps: Deque[float] = deque()
        self._cond = threading.Condition()

    def _prune_locked(self, now: float) -> None:
        cutoff = now - self.window_seconds
        while self._timestamps and self._timestamps[0] <= cutoff:
            self._timestamps.popleft()

    def acquire(self) -> float:
        """Wait for a slot, record it, and return the wait duration in seconds."""
        with self._cond:
            started_waiting = time.monotonic()
            while True:
                now = time.monotonic()
                self._prune_locked(now)
                if len(self._timestamps) < self.max_requests:
                    self._timestamps.append(now)
                    self._cond.notify_all()
                    return max(0.0, now - started_waiting)
                wait_s = max(0.005, self.window_seconds - (now - self._timestamps[0]))
                self._cond.wait(timeout=wait_s)

    def snapshot(self) -> Dict[str, Any]:
        with self._cond:
            now = time.monotonic()
            self._prune_locked(now)
            return {
                "max_requests": self.max_requests,
                "window_seconds": self.window_seconds,
                "used": len(self._timestamps),
                "remaining": max(0, self.max_requests - len(self._timestamps)),
                "oldest_timestamp": self._timestamps[0] if self._timestamps else None,
                "next_slot_in_s": (
                    max(0.0, self.window_seconds - (now - self._timestamps[0]))
                    if len(self._timestamps) >= self.max_requests and self._timestamps
                    else 0.0
                ),
            }

    def reset(self) -> None:
        with self._cond:
            self._timestamps.clear()
            self._cond.notify_all()


_LIMITER = LrclibRateLimiter(
    max_requests=_env_positive_int("GHOSTIFY_LRCLIB_MAX_REQUESTS", DEFAULT_MAX_REQUESTS),
    window_seconds=_env_positive_float("GHOSTIFY_LRCLIB_WINDOW_SECONDS", DEFAULT_WINDOW_SECONDS),
)


def lrclib_backend_mode() -> str:
    raw = str(os.environ.get("GHOSTIFY_LRCLIB_BACKEND") or DEFAULT_LRCLIB_BACKEND).strip().lower()
    if raw in ("local", "wrapper", "sqlite", "offline"):
        return "local"
    return "online"


def is_local_lrclib_backend() -> bool:
    return lrclib_backend_mode() == "local"


def local_wrapper_url() -> str:
    raw = str(
        os.environ.get("GHOSTIFY_LRCLIB_LOCAL_URL") or LOCAL_WRAPPER_URL
    ).strip()
    return raw.rstrip("/") or LOCAL_WRAPPER_URL


def rate_limit_enabled() -> bool:
    return not is_local_lrclib_backend()


def lrclib_backend_info() -> Dict[str, Any]:
    local = is_local_lrclib_backend()
    return {
        "backend": "local" if local else "online",
        "local_wrapper_url": local_wrapper_url() if local else None,
        "online_base_url": None if local else LRCLIB_BASE_URL,
        "rate_limit_enabled": not local,
        "limiter": _LIMITER.snapshot(),
    }


def get_limiter() -> LrclibRateLimiter:
    return _LIMITER


def limiter_snapshot() -> Dict[str, Any]:
    return _LIMITER.snapshot()


def _resolve_url(url_or_path: str) -> str:
    text = str(url_or_path or "").strip()
    if not text:
        raise ValueError("Empty LRCLIB URL")
    if text.startswith("/"):
        return LRCLIB_BASE_URL + text
    return text


def _ensure_lrclib_url(url: str) -> None:
    host = (urlparse(url).hostname or "").lower()
    if host != "lrclib.net" and not host.endswith(".lrclib.net"):
        raise ValueError(f"Refusing non-lrclib.net request through LRCLIB limiter: {url}")
    if urlparse(url).scheme not in ("http", "https"):
        raise ValueError(f"Invalid LRCLIB URL scheme: {url}")


def _resolve_local_url(url_or_path: str) -> str:
    """Map any lrclib.net URL/path to the local wrapper endpoint."""
    text = str(url_or_path or "").strip()
    if text.startswith("/"):
        path_and_query = text
    else:
        parsed = urlparse(text)
        path_and_query = parsed.path or "/api/search"
        if parsed.query:
            path_and_query += "?" + parsed.query
        if not path_and_query.startswith("/"):
            path_and_query = "/" + path_and_query
    return local_wrapper_url() + path_and_query


def lrclib_request(method: str, url_or_path: str, **kwargs: Any):
    """Execute one LRCLIB request using the configured local/online backend."""
    method_upper = str(method or "GET").upper()
    if is_local_lrclib_backend():
        # Local SQLite wrapper: every request is sent directly, with NO rate
        # limit guard, cooldown, or 40/min queue.
        url = _resolve_local_url(url_or_path)
        if method_upper == "GET":
            return requests.get(url, **kwargs)
        return requests.request(method_upper, url, **kwargs)
    url = _resolve_url(url_or_path)
    _ensure_lrclib_url(url)
    _LIMITER.acquire()
    if method_upper == "GET":
        # Use requests.get so existing tests/patches targeting requests.get work.
        return requests.get(url, **kwargs)
    return requests.request(method_upper, url, **kwargs)


def lrclib_get(url_or_path: str, **kwargs: Any):
    """Queue + execute a GET request against lrclib.net."""
    return lrclib_request("GET", url_or_path, **kwargs)
