"""Synced-lyrics resolver for the web UI.

The only lyrics provider is LRCLIB (https://lrclib.net) — free public API.
Every request to lrclib.net goes through the process-wide queued limiter in
``lrclib_client.py`` (hard cap: 40 requests per rolling 60 seconds total across
all LRCLIB endpoints). Candidates are scored against the track's known title,
artists, album and duration so cover versions / live versions / wrong matches
are rejected. Results are cached in memory (per song metadata) and 429
responses trigger a short cooldown.
"""

from __future__ import annotations

import difflib
import re
import threading
import time
import unicodedata
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple

import requests

from lrclib_client import is_local_lrclib_backend, lrclib_get

# (connect, read) timeout matching ghostify_consts.LYRICS_* values.
_HTTP_TIMEOUT = (8, 10)

_LRCLIB_HEADERS = {
    "User-Agent": "GhostifyWeb/1.0 (local desktop app; https://lrclib.net)",
    "Accept": "application/json",
}

_LRC_TAG_RE = re.compile(r"\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]")
_CREDIT_RE = re.compile(
    r"^(?:作词|作曲|编曲|混音|母带|制作|录音|监制|出品|发行|词|曲|"
    r"OP|SP|Lyrics by|Composed by|Written by|Produced by|Arranged by|"
    r"Mixed by|Mastered by|Music by|Producer|Lyricist|Publisher|Copyright|"
    r"Produced|Engineer|Mixing|Mastering)\s*[:：]",
    re.IGNORECASE,
)

_SONG_RESULT = Tuple[str, str]  # (lyrics_text, source_provider)

# Cache TTLs (seconds).
_SUCCESS_TTL = 6 * 60 * 60
_FAILURE_TTL = 10 * 60
_LRCLIB_COOLDOWN = 5 * 60


def _norm(value: Any) -> str:
    text = str(value or "")
    text = unicodedata.normalize("NFKD", text)
    text = text.casefold()
    # Remove bracketed version qualifiers such as "(Live)", "[Remastered]".
    text = re.sub(r"[\(\[].*?[\)\]]", " ", text)
    # Strip featured artist tails.
    text = re.sub(r"\s+(?:feat\.?|ft\.?|featuring|with)\s+.*$", " ", text)
    text = re.sub(r"[^\w\s]", " ", text, flags=re.UNICODE)
    return " ".join(text.split())


def _split_artists(artists: Any) -> List[str]:
    if isinstance(artists, (list, tuple)):
        raw_parts = [str(a) for a in artists]
    else:
        raw_parts = re.split(r"\s*(?:,|;|/|&|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b)\s*", str(artists or ""), flags=re.I)
    out: List[str] = []
    for part in raw_parts:
        norm = _norm(part)
        if norm and norm not in out:
            out.append(norm)
    return out


def _ratio(a: str, b: str) -> float:
    if not a or not b:
        return 0.0
    if a == b:
        return 1.0
    if a in b or b in a:
        return 0.9
    return difflib.SequenceMatcher(None, a, b).ratio()


def _score_candidate(
    title: str,
    artists: Any,
    album: str,
    duration_ms: int,
    cand_title: Any,
    cand_artists: Any,
    cand_album: Any,
    cand_duration_ms: Any,
    has_synced: bool,
) -> float:
    norm_title = _norm(title)
    norm_cand_title = _norm(cand_title)
    if not norm_title or not norm_cand_title:
        return -100.0
    title_ratio = _ratio(norm_title, norm_cand_title)
    if title_ratio < 0.35:
        return -100.0
    score = title_ratio * 50.0

    expected_artists = _split_artists(artists)
    cand_list = _split_artists(cand_artists)
    if expected_artists and cand_list:
        main_sim = max(_ratio(expected_artists[0], c) for c in cand_list)
        score += main_sim * 18.0
        if len(expected_artists) > 1:
            extra_sims = []
            for exp in expected_artists[1:]:
                extra_sims.append(max(_ratio(exp, c) for c in cand_list))
            score += (sum(extra_sims) / len(extra_sims)) * 10.0
        else:
            score += main_sim * 10.0
    # If candidate has no artist info at all, don't penalize heavily.

    try:
        expected_ms = int(duration_ms or 0)
        cand_ms = int(float(cand_duration_ms or 0))
    except (TypeError, ValueError):
        expected_ms = 0
        cand_ms = 0
    if expected_ms > 0 and cand_ms > 0:
        diff_s = abs(expected_ms - cand_ms) / 1000.0
        if diff_s <= 1.0:
            score += 20.0
        elif diff_s <= 3.0:
            score += 16.0
        elif diff_s <= 6.0:
            score += 10.0
        elif diff_s <= 12.0:
            score += 4.0
        elif diff_s > 25.0:
            score -= 12.0

    norm_album = _norm(album)
    norm_cand_album = _norm(cand_album)
    if norm_album and norm_cand_album:
        if norm_album == norm_cand_album or norm_album in norm_cand_album or norm_cand_album in norm_album:
            score += 4.0

    if has_synced:
        score += 10.0
    return score


def _ms_to_lrc_timestamp(ms: int) -> str:
    value = max(0, int(ms))
    mins = value // 60000
    secs = (value % 60000) // 1000
    cs = (value % 1000) // 10
    return f"{mins:02d}:{secs:02d}.{cs:02d}"


def normalize_lrc(text: Any) -> Optional[str]:
    """Normalize timed LRC text; strip credit/meta lines; return None if untimed."""
    if not text or not isinstance(text, str):
        return None
    lines: List[str] = []
    for raw_line in text.replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        line = raw_line.strip()
        if not line:
            continue
        tags = list(_LRC_TAG_RE.finditer(line))
        if not tags:
            continue
        content = line[tags[-1].end():].strip()
        if not content:
            continue
        if _CREDIT_RE.match(content):
            continue
        # Drop purely metadata lines like "作词 : ..." without colon formatting.
        for tag in tags:
            try:
                mins = int(tag.group(1))
                secs = int(tag.group(2))
                frac = tag.group(3) or "0"
                if len(frac) == 1:
                    ms = int(frac) * 100
                elif len(frac) == 2:
                    ms = int(frac) * 10
                else:
                    ms = int(frac[:3])
                total_ms = mins * 60000 + secs * 1000 + ms
            except (TypeError, ValueError):
                continue
            lines.append(f"[{_ms_to_lrc_timestamp(total_ms)}] {content}")
    if not lines:
        return None
    lines.sort(key=lambda item: item[:10])
    return "\n".join(lines)


class LyricsResolver:
    def __init__(self, legacy_fetch: Optional[Callable[..., Optional[str]]] = None) -> None:
        # Kept for backwards-compatible construction; only LRCLIB is used.
        self._legacy_fetch = None
        self._lock = threading.RLock()
        self._cache: Dict[str, Tuple[float, Optional[_SONG_RESULT]]] = {}
        self._lrclib_cooldown_until = 0.0

    # -- cache ------------------------------------------------------------

    def _cache_key(self, provider: str, title: str, artists: Any, duration_ms: int) -> str:
        artist_key = ",".join(_split_artists(artists)[:3])
        dur_bucket = int(round((int(duration_ms or 0)) / 1000.0)) if duration_ms else 0
        return f"{provider}|{_norm(title)}|{artist_key}|{dur_bucket}"

    def _cache_get(self, key: str) -> Tuple[bool, Optional[_SONG_RESULT]]:
        now = time.time()
        with self._lock:
            entry = self._cache.get(key)
            if entry and entry[0] > now:
                return True, entry[1]
            if entry:
                self._cache.pop(key, None)
        return False, None

    def _cache_set(self, key: str, result: Optional[_SONG_RESULT]) -> None:
        ttl = _SUCCESS_TTL if result else _FAILURE_TTL
        with self._lock:
            if len(self._cache) > 500:
                # Drop expired entries first; then trim oldest arbitrarily.
                now = time.time()
                for k in [k for k, v in self._cache.items() if v[0] <= now]:
                    self._cache.pop(k, None)
                if len(self._cache) > 500:
                    for k in list(self._cache.keys())[:100]:
                        self._cache.pop(k, None)
            self._cache[key] = (time.time() + ttl, result)

    # -- public API -------------------------------------------------------

    def fetch(
        self,
        title: str,
        artists: Any,
        album: str = "",
        duration_ms: int = 0,
        provider: str = "auto",
    ) -> Optional[_SONG_RESULT]:
        chosen = (provider or "auto").strip().lower()
        # LRCLIB is the only provider. "auto"/"synced" are historical aliases
        # kept for existing API callers and always resolve via LRCLIB.
        if chosen not in ("auto", "lrclib", "synced"):
            return None
        return self._lrclib(title, artists, album, duration_ms)

    # -- LRCLIB -----------------------------------------------------------

    def _lrclib(self, title: str, artists: Any, album: str, duration_ms: int) -> Optional[_SONG_RESULT]:
        cache_key = self._cache_key("lrclib", title, artists, duration_ms)
        hit, cached = self._cache_get(cache_key)
        if hit:
            return cached
        local_backend = is_local_lrclib_backend()
        if not local_backend:
            with self._lock:
                if time.time() < self._lrclib_cooldown_until:
                    # Don't hammer online LRCLIB during a 429 cooldown.
                    return None

        artist_list = _split_artists(artists)
        first_artist = artist_list[0] if artist_list else str(artists or "")
        queries: List[Dict[str, Any]] = []
        if title:
            base_params: Dict[str, Any] = {"track_name": str(title), "artist_name": first_artist}
            if local_backend:
                if album:
                    base_params["album_name"] = str(album)
                if duration_ms:
                    try:
                        base_params["duration"] = round(float(duration_ms) / 1000.0, 3)
                    except (TypeError, ValueError):
                        pass
            queries.append(base_params)
            full_artists = ", ".join(artist_list)
            if len(artist_list) > 1 and full_artists != first_artist:
                alt_params: Dict[str, Any] = {"track_name": str(title), "artist_name": full_artists}
                if local_backend:
                    if album:
                        alt_params["album_name"] = str(album)
                    if duration_ms:
                        try:
                            alt_params["duration"] = round(float(duration_ms) / 1000.0, 3)
                        except (TypeError, ValueError):
                            pass
                queries.append(alt_params)

        candidates: List[Dict[str, Any]] = []
        for params in queries:
            try:
                response = lrclib_get(
                    "/api/search",
                    params=params,
                    headers=_LRCLIB_HEADERS,
                    timeout=((30, 120) if local_backend else _HTTP_TIMEOUT),
                )
            except requests.RequestException:
                continue
            if response.status_code == 429 and not local_backend:
                retry_after = 60
                try:
                    retry_after = int(response.headers.get("Retry-After", "60"))
                except (TypeError, ValueError):
                    pass
                with self._lock:
                    self._lrclib_cooldown_until = time.time() + max(
                        30, min(_LRCLIB_COOLDOWN, retry_after or _LRCLIB_COOLDOWN)
                    )
                break
            if not response.ok:
                continue
            try:
                data = response.json()
            except ValueError:
                continue
            if isinstance(data, list) and data:
                candidates.extend(item for item in data if isinstance(item, dict))
                break

        result = self._pick_lrclib(title, artists, album, duration_ms, candidates)
        self._cache_set(cache_key, result)
        return result

    def _pick_lrclib(
        self,
        title: str,
        artists: Any,
        album: str,
        duration_ms: int,
        candidates: List[Dict[str, Any]],
    ) -> Optional[_SONG_RESULT]:
        scored: List[Tuple[float, Dict[str, Any], bool]] = []
        for item in candidates:
            synced = normalize_lrc(item.get("syncedLyrics"))
            plain = (item.get("plainLyrics") or "").strip() or None
            has_synced = bool(synced)
            duration_ms_cand = 0
            try:
                duration_ms_cand = int(float(item.get("duration") or 0) * 1000)
            except (TypeError, ValueError):
                duration_ms_cand = 0
            score = _score_candidate(
                title,
                artists,
                album,
                duration_ms,
                item.get("trackName"),
                item.get("artistName"),
                item.get("albumName"),
                duration_ms_cand,
                has_synced,
            )
            if score >= 45:
                scored.append((score, item, has_synced))
        if not scored:
            return None
        scored.sort(key=lambda entry: (entry[2], entry[0]), reverse=True)
        best_score, best_item, has_synced = scored[0]
        synced = normalize_lrc(best_item.get("syncedLyrics"))
        if synced:
            return synced, "lrclib"
        plain = (best_item.get("plainLyrics") or "").strip()
        if plain and best_score >= 60:
            return plain, "lrclib"
        return None
