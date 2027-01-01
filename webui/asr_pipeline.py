#!/usr/bin/env python3
"""GPU lyric timing pipeline worker.

This file is launched by ``webui/asr_manager.py`` using the user's global
Python interpreter (``~/global/bin/python``), which has torch/transformers/
audio-separator/librosa installed.  It runs as a persistent JSON-lines worker:

  stdin : one JSON task per line
  stdout: protocol events only (stdout is redirected to stderr so library
          prints/tqdm output cannot corrupt the protocol)
  stderr: redirected by the manager into a log file

Pipeline per song:
  1. Separate vocals with htdemucs (audio-separator) on the GPU once.
  2. Transcribe the same vocals with BOTH CohereLabs/cohere-transcribe-2.0-nano
     and CohereLabs/cohere-transcribe-2.0, extracting word-level start/end
     timestamps from each model's alignment head and timing each model.
  3. Align each model's ASR words to the online reference lyrics line-by-line
     and produce line-start-only LRC timestamps.  If no reference exists (or
     the reference does not match at all), split the ASR words into lines using
     pauses/punctuation instead.

The result JSON keeps the nano result at the top level (backwards compatible)
and stores both model results plus timing comparison under ``models`` and
``timings``.
"""

from __future__ import annotations

import argparse
import difflib
import gc
import json
import math
import os
import re
import shutil
import statistics
import sys
import time
import traceback
import unicodedata
import uuid
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

SUPPORTED_LANGUAGES = (
    "auto",
    "ar",
    "de",
    "el",
    "en",
    "es",
    "fr",
    "it",
    "ja",
    "ko",
    "nl",
    "pl",
    "pt",
    "vi",
    "zh",
)

MODEL_SPECS: Dict[str, Dict[str, str]] = {
    "nano": {
        "id": "CohereLabs/cohere-transcribe-2.0-nano",
        "label": "Cohere 2.0 nano",
    },
    "full": {
        "id": "CohereLabs/cohere-transcribe-2.0",
        "label": "Cohere 2.0",
    },
}
DEFAULT_MODEL_KEYS: Tuple[str, ...] = ("nano", "full")
MODEL_ID = MODEL_SPECS["nano"]["id"]

# ---------------------------------------------------------------------------
# LRC / lyric token helpers (pure, no model dependencies)
# ---------------------------------------------------------------------------

_LRC_TAG_RE = re.compile(r"\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]")
_LRC_META_RE = re.compile(
    r"^\[(?:ar|ti|al|by|offset|re|ve|length|au|la|id|tool|encoding|lang|language)\s*:.*\]$",
    re.IGNORECASE,
)
_TOKEN_RE = re.compile(r"[^\W_]+(?:['’][^\W_]+)*", re.UNICODE)
_CJK_RE = re.compile(r"[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af]")


def _parse_lrc_fraction(frac: str) -> int:
    if not frac:
        return 0
    if len(frac) == 1:
        return int(frac) * 100
    if len(frac) == 2:
        return int(frac) * 10
    return int(frac[:3])


def parse_reference_lyrics(text: Optional[str]) -> Dict[str, Any]:
    """Parse an online lyrics document into ordered reference lines.

    Timed LRC documents are expanded/sorted by timestamp so repeated chorus
    lines are in song order.  Plain lyrics keep file line breaks.
    """
    raw = str(text or "").strip()
    if not raw:
        return {"timed": False, "lines": [], "text": ""}

    timed_entries: List[Tuple[int, str]] = []
    plain_lines: List[str] = []
    saw_timestamp = False
    for raw_line in raw.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if _LRC_META_RE.match(line):
            continue
        matches = list(_LRC_TAG_RE.finditer(line))
        if matches:
            saw_timestamp = True
            last = matches[-1]
            content = line[last.end():].strip()
            if not content:
                continue
            for match in matches:
                try:
                    mins = int(match.group(1))
                    secs = int(match.group(2))
                    ms = _parse_lrc_fraction(match.group(3) or "")
                except (TypeError, ValueError):
                    continue
                timed_entries.append((mins * 60000 + secs * 1000 + ms, content))
        else:
            plain_lines.append(line)

    if timed_entries:
        timed_entries.sort(key=lambda item: (item[0], item[1]))
        lines = [{"text": text, "time_ms": time_ms} for time_ms, text in timed_entries]
        return {"timed": True, "lines": lines, "text": raw}

    if saw_timestamp and not plain_lines:
        # LRC with only metadata / blank lines.
        return {"timed": False, "lines": [], "text": raw}

    # Remove leading credit lines from plain lyrics (same rough filter as the
    # resolver uses) so they don't become fake timed lines.
    lines = [{"text": line} for line in plain_lines]
    return {"timed": False, "lines": lines, "text": raw}


def format_lrc_timestamp(ms: int) -> str:
    value = max(0, int(round(float(ms or 0) / 10.0)) * 10)
    mins = value // 60000
    secs = (value % 60000) // 1000
    cs = (value % 1000) // 10
    return f"{mins:02d}:{secs:02d}.{cs:02d}"


def format_lrc(lines: Sequence[Dict[str, Any]]) -> str:
    out: List[str] = []
    for line in lines:
        text = str(line.get("text") or "").strip()
        if not text:
            continue
        out.append(f"[{format_lrc_timestamp(int(line.get('time_ms') or 0))}] {text}")
    return "\n".join(out)


def tokenize_text(text: str) -> List[Dict[str, str]]:
    """Tokenize text into matchable word tokens.

    CJK characters are split one per token; Latin/Cyrillic/etc. words keep
    internal apostrophes.  ``norm`` is used for matching, ``raw`` for display.
    """
    tokens: List[Dict[str, str]] = []
    source = unicodedata.normalize("NFKC", str(text or ""))
    for match in _TOKEN_RE.finditer(source):
        raw = match.group(0)
        # Split CJK characters out of mixed tokens and tokenize each char.
        if _CJK_RE.search(raw):
            parts: List[str] = []
            buf = ""
            for ch in raw:
                if _CJK_RE.match(ch):
                    if buf:
                        parts.append(buf)
                        buf = ""
                    parts.append(ch)
                else:
                    buf += ch
            if buf:
                parts.append(buf)
        else:
            parts = [raw]
        for part in parts:
            norm = normalize_token(part)
            if norm:
                tokens.append({"raw": part, "norm": norm})
    return tokens


def normalize_token(token: str) -> str:
    text = unicodedata.normalize("NFKD", str(token or "")).casefold()
    text = "".join(ch for ch in text if not unicodedata.combining(ch))
    text = text.replace("’", "'").replace("'", "")
    return text.strip()


def _token_match_weight(a: str, b: str, cache: Dict[Tuple[str, str], int]) -> int:
    if a == b:
        return 3
    if not a or not b:
        return 0
    key = (a, b)
    cached = cache.get(key)
    if cached is not None:
        return cached
    weight = 0
    if (
        len(a) >= 4
        and len(b) >= 4
        and abs(len(a) - len(b)) <= 2
        and a[0] == b[0]
    ):
        ratio = difflib.SequenceMatcher(None, a, b).ratio()
        if ratio >= 0.84:
            weight = 1
    cache[key] = weight
    return weight


def align_token_sequences(
    ref_norms: Sequence[str],
    asr_norms: Sequence[str],
) -> List[int]:
    """Global monotonic (LCS-style) alignment of reference tokens to ASR tokens.

    Returns a list the length of ``ref_norms`` whose values are ASR token
    indices or -1 for unmatched reference tokens.  Gaps are free; matches are
    scored (exact=3, fuzzy=1).  Ties prefer skipping, which keeps alignments on
    the earliest plausible ASR occurrence for repeated lines.
    """
    n = len(ref_norms)
    m = len(asr_norms)
    if n == 0 or m == 0:
        return [-1] * n
    cols = m + 1
    dirs = bytearray((n + 1) * cols)
    prev = [0] * cols
    cache: Dict[Tuple[str, str], int] = {}
    for i in range(1, n + 1):
        rn = ref_norms[i - 1]
        cur = [0] * cols
        base = i * cols
        for j in range(1, m + 1):
            best = prev[j]
            direction = 1  # skip reference token (up)
            left = cur[j - 1]
            if left > best:
                best = left
                direction = 2  # skip ASR token (left)
            weight = _token_match_weight(rn, asr_norms[j - 1], cache)
            if weight:
                diag = prev[j - 1] + weight
                if diag > best:
                    best = diag
                    direction = 3  # match (diagonal)
            cur[j] = best
            dirs[base + j] = direction
        prev = cur

    mapping = [-1] * n
    i, j = n, m
    while i > 0 and j > 0:
        direction = dirs[i * cols + j]
        if direction == 3:
            mapping[i - 1] = j - 1
            i -= 1
            j -= 1
        elif direction == 2:
            j -= 1
        elif direction == 1:
            i -= 1
        else:
            j -= 1
    return mapping


def _round_10(ms: float) -> int:
    return int(round(float(ms) / 10.0)) * 10


def _join_asr_words(words: Sequence[Dict[str, Any]]) -> str:
    parts = [str(w.get("text") or "").strip() for w in words if str(w.get("text") or "").strip()]
    if not parts:
        return ""
    out = parts[0]
    for part in parts[1:]:
        # No extra space between CJK characters.
        if _CJK_RE.match(out[-1]) and _CJK_RE.match(part[0]):
            out += part
        else:
            out += " " + part
    return out


def split_asr_words_into_lines(
    words: Sequence[Dict[str, Any]],
    max_words: int = 10,
    gap_break_s: float = 0.9,
    hard_pause_s: float = 1.8,
) -> List[Dict[str, Any]]:
    """Fallback line segmentation from ASR words using pauses/punctuation."""
    if not words:
        return []
    groups: List[List[Dict[str, Any]]] = []
    current: List[Dict[str, Any]] = []
    prev_end_ms = None
    for word in words:
        text = str(word.get("text") or "").strip()
        if not text:
            continue
        start_ms = int(word.get("start_ms") or 0)
        gap = (start_ms - prev_end_ms) / 1000.0 if prev_end_ms is not None else 0.0

        def _flush() -> None:
            nonlocal current
            if current:
                groups.append(current)
                current = []

        if current:
            prev_text = str(current[-1].get("text") or "").strip()
            ends_sentence = bool(re.search(r"[.!?。！？]$", prev_text))
            ends_comma = bool(re.search(r"[,;，；、]$", prev_text))
            if gap >= hard_pause_s and len(current) >= 2:
                _flush()
            elif ends_sentence and len(current) >= 3 and gap >= 0.15:
                _flush()
            elif gap >= gap_break_s and len(current) >= 2:
                _flush()
            elif ends_comma and len(current) >= 6 and gap >= 0.35:
                _flush()
            elif len(current) >= max_words:
                _flush()
        current.append(dict(word))
        prev_end_ms = int(word.get("end_ms") or start_ms)

    if current:
        groups.append(current)

    lines: List[Dict[str, Any]] = []
    for group in groups:
        start_ms = int(group[0].get("start_ms") or 0)
        text = _join_asr_words(group)
        if not text:
            continue
        lines.append(
            {
                "time_ms": _round_10(start_ms),
                "text": text,
                "matched_tokens": len(group),
                "total_tokens": len(group),
                "estimated": False,
                "asr_only": True,
                "words": [
                    {
                        "text": str(w.get("text") or ""),
                        "start_ms": int(w.get("start_ms") or 0),
                        "end_ms": int(w.get("end_ms") or 0),
                    }
                    for w in group
                ],
            }
        )
    return lines


def _fit_ref_time_mapping(pairs: Sequence[Tuple[float, float]]) -> Optional[Tuple[float, float]]:
    clean: List[Tuple[float, float]] = []
    for orig, gen in pairs:
        if orig is None or gen is None:
            continue
        try:
            x = float(orig)
            y = float(gen)
        except (TypeError, ValueError):
            continue
        if math.isfinite(x) and math.isfinite(y):
            clean.append((x, y))
    if len(clean) < 2:
        return None
    xs = [x for x, _ in clean]
    if max(xs) - min(xs) < 20.0:
        return None
    mx = sum(x for x, _ in clean) / len(clean)
    my = sum(y for _, y in clean) / len(clean)
    denom = sum((x - mx) ** 2 for x, _ in clean)
    if denom <= 1e-9:
        return None
    slope = sum((x - mx) * (y - my) for x, y in clean) / denom
    intercept = my - slope * mx
    if not math.isfinite(slope) or not math.isfinite(intercept) or slope <= 0:
        return None
    return slope, intercept


def _fill_reference_line_times(
    line_times: List[Optional[int]],
    ref_times: List[Optional[int]],
    duration_ms: int,
) -> None:
    """Fill unmatched reference lines from matched ASR anchors only.

    Never treats the original reference timestamp as a standalone known time:
    unmatched lines follow their original relative position between matched
    ASR anchors (or local context extrapolation / spacing when reference times
    are unavailable).
    """
    n = len(line_times)
    anchors = [i for i, value in enumerate(line_times) if value is not None]
    if not anchors:
        return
    times: List[Optional[float]] = [
        float(value) if value is not None else None for value in line_times
    ]
    refs: List[Optional[float]] = [
        float(value) if value is not None else None for value in ref_times
    ]
    spacings: List[float] = []
    for left, right in zip(anchors, anchors[1:]):
        gap = right - left
        if gap > 0:
            delta = float(times[right]) - float(times[left])
            if delta > 0:
                spacings.append(delta / gap)
    if spacings:
        spacing = float(statistics.median(spacings))
    elif duration_ms and duration_ms > 0:
        spacing = float(duration_ms) / float(max(1, n + 1))
    else:
        spacing = 2000.0
    spacing = max(300.0, min(10000.0, spacing))
    all_pairs = [
        (refs[a], times[a]) for a in anchors
        if refs[a] is not None and times[a] is not None
    ]

    # Interior gaps.
    for pos in range(len(anchors) - 1):
        left = anchors[pos]
        right = anchors[pos + 1]
        span = right - left
        if span <= 1:
            continue
        left_time = float(times[left])
        right_time = float(times[right])
        orig_left = refs[left]
        orig_right = refs[right]
        proportional = (
            orig_left is not None
            and orig_right is not None
            and orig_right - orig_left >= 20.0
        )
        last_fraction: Optional[float] = None
        for i in range(left + 1, right):
            orig_i = refs[i]
            if proportional and orig_i is not None and orig_left is not None and orig_right is not None:
                fraction = max(0.0, min(1.0, (orig_i - orig_left) / (orig_right - orig_left)))
            else:
                fraction = float(i - left) / float(span)
            if last_fraction is not None:
                fraction = max(fraction, last_fraction)
            last_fraction = fraction
            times[i] = left_time + (right_time - left_time) * fraction

    # Head before first matched anchor: use up to 2 anchors forwards.
    first_anchor = anchors[0]
    if first_anchor > 0:
        first_time = float(times[first_anchor])
        head_anchors = anchors[:2]
        head_pairs = [
            (refs[a], times[a]) for a in head_anchors
            if refs[a] is not None and times[a] is not None
        ]
        head_map = _fit_ref_time_mapping(head_pairs) or _fit_ref_time_mapping(all_pairs)
        for i in range(first_anchor):
            value: Optional[float] = None
            if refs[i] is not None and head_map is not None:
                slope, intercept = head_map
                predicted = slope * refs[i] + intercept
                if math.isfinite(predicted):
                    reserve = max(0.0, first_time - 10.0 * float(first_anchor - i))
                    value = max(0.0, min(predicted, reserve))
            if value is None:
                value = max(0.0, first_time - spacing * float(first_anchor - i))
            times[i] = value

    # Tail after last matched anchor: use up to 2 anchors backwards.
    last_anchor = anchors[-1]
    if last_anchor < n - 1:
        last_time = float(times[last_anchor])
        tail_anchors = anchors[-2:]
        tail_pairs = [
            (refs[a], times[a]) for a in tail_anchors
            if refs[a] is not None and times[a] is not None
        ]
        tail_map = _fit_ref_time_mapping(tail_pairs) or _fit_ref_time_mapping(all_pairs)
        for i in range(last_anchor + 1, n):
            value = None
            if refs[i] is not None and tail_map is not None:
                slope, intercept = tail_map
                predicted = slope * refs[i] + intercept
                if math.isfinite(predicted):
                    reserve = last_time + 10.0 * float(i - last_anchor)
                    value = max(reserve, predicted)
                    if duration_ms and duration_ms > reserve:
                        value = min(value, float(duration_ms))
            if value is None:
                value = last_time + spacing * float(i - last_anchor)
            times[i] = value

    for i, value in enumerate(times):
        if value is None:
            value = 0.0
        line_times[i] = _round_10(max(0.0, float(value)))


def align_reference_to_asr_lines(
    reference: Dict[str, Any],
    words: Sequence[Dict[str, Any]],
    duration_ms: int = 0,
) -> Dict[str, Any]:
    """Turn ASR word timestamps into online-reference line timestamps.

    Returns ``{lines, stats, warning, mode}`` where each line has the exact
    reference text and a single start timestamp plus inspection metadata.
    """
    ref_lines_raw = list(reference.get("lines") or [])
    ref_line_objs: List[Dict[str, Any]] = []
    ref_tokens: List[Dict[str, Any]] = []
    for line_index, item in enumerate(ref_lines_raw):
        text = str(item.get("text") or "").strip()
        if not text:
            continue
        tokens = tokenize_text(text)
        line_obj = {
            "line_index": len(ref_line_objs),
            "text": text,
            "ref_time_ms": item.get("time_ms"),
            "token_start": len(ref_tokens),
            "token_count": len(tokens),
        }
        for token in tokens:
            ref_tokens.append(
                {
                    "norm": token["norm"],
                    "raw": token["raw"],
                    "line_index": line_obj["line_index"],
                }
            )
        ref_line_objs.append(line_obj)

    asr_tokens: List[Dict[str, Any]] = []
    for word_index, word in enumerate(words):
        text = str(word.get("text") or "").strip()
        start_ms = int(word.get("start_ms") or 0)
        end_ms = int(word.get("end_ms") or start_ms)
        if not text:
            continue
        tokens = tokenize_text(text)
        if not tokens:
            continue
        for token in tokens:
            asr_tokens.append(
                {
                    "norm": token["norm"],
                    "raw": token["raw"],
                    "word_index": word_index,
                    "start_ms": start_ms,
                    "end_ms": end_ms,
                }
            )

    usable_ref_lines = [line for line in ref_line_objs if line["token_count"] > 0]
    matched_tokens = 0
    matched_lines = 0
    lines: List[Dict[str, Any]] = []
    mode = "reference"
    warning = None

    if not ref_tokens or not asr_tokens:
        mode = "asr_only"
        lines = split_asr_words_into_lines(words)
        warning = (
            "No online reference lyrics were available; lines were split from "
            "ASR pauses/punctuation."
            if not ref_tokens
            else "Online reference lyrics contained no matchable words; using ASR lines."
        )
        return {
            "lines": lines,
            "stats": {
                "asr_words": len(words),
                "asr_tokens": len(asr_tokens),
                "ref_lines": len(ref_line_objs),
                "ref_tokens": len(ref_tokens),
                "matched_lines": len(lines),
                "estimated_lines": 0,
                "matched_tokens": sum(int(l.get("matched_tokens") or 0) for l in lines),
                "coverage": 0.0,
                "matched_line_ratio": 0.0,
                "mode": mode,
            },
            "warning": warning,
            "mode": mode,
        }

    mapping = align_token_sequences(
        [t["norm"] for t in ref_tokens],
        [t["norm"] for t in asr_tokens],
    )
    matched_tokens = sum(1 for value in mapping if value >= 0)
    pre_coverage = float(matched_tokens) / float(max(1, len(ref_tokens)))

    # Fall back to ASR line splitting if the reference essentially didn't
    # match (wrong version / wrong online match / different language).
    if matched_tokens == 0 or (pre_coverage < 0.08 and len(ref_line_objs) > 2):
        lines = split_asr_words_into_lines(words)
        mode = "asr_fallback"
        warning = (
            "Online reference lyrics did not match the transcription "
            f"({pre_coverage * 100:.1f}% of reference words matched); "
            "lines were split from ASR pauses/punctuation instead."
        )
        return {
            "lines": lines,
            "stats": {
                "asr_words": len(words),
                "asr_tokens": len(asr_tokens),
                "ref_lines": len(ref_line_objs),
                "ref_tokens": len(ref_tokens),
                "matched_lines": len(lines),
                "estimated_lines": 0,
                "matched_tokens": sum(int(l.get("matched_tokens") or 0) for l in lines),
                "coverage": 0.0,
                "matched_line_ratio": 0.0,
                "mode": mode,
            },
            "warning": warning,
            "mode": mode,
        }

    # Collect matched ASR token info per reference line.
    line_matches: List[List[int]] = [[] for _ in ref_line_objs]
    for ref_index, asr_index in enumerate(mapping):
        if asr_index < 0:
            continue
        line_idx = ref_tokens[ref_index]["line_index"]
        line_matches[line_idx].append(asr_index)

    # Determine initial times for matched lines.
    line_times: List[Optional[int]] = []
    line_words: List[List[Dict[str, Any]]] = []
    line_matched_counts: List[int] = []
    matched_line_count = 0
    for idx, line_obj in enumerate(ref_line_objs):
        asr_indices = line_matches[idx]
        unique_indices: List[int] = []
        seen = set()
        for asr_index in asr_indices:
            if asr_index not in seen:
                seen.add(asr_index)
                unique_indices.append(asr_index)
        words_for_line: List[Dict[str, Any]] = []
        seen_words = set()
        for asr_index in unique_indices:
            token = asr_tokens[asr_index]
            widx = token["word_index"]
            if widx in seen_words:
                continue
            seen_words.add(widx)
            words_for_line.append(
                {
                    "text": str(words[widx].get("text") or ""),
                    "start_ms": int(words[widx].get("start_ms") or 0),
                    "end_ms": int(words[widx].get("end_ms") or 0),
                }
            )
        line_words.append(words_for_line)
        line_matched_counts.append(len(unique_indices))
        if unique_indices:
            first_token = asr_tokens[unique_indices[0]]
            line_times.append(int(first_token["start_ms"]))
            matched_line_count += 1
        else:
            line_times.append(None)

    # Fill unmatched reference lines from the matched ASR anchors.  Do not use
    # original reference timestamps as standalone anchors (that made lines jump
    # to stale original times when the reference timing was locally shifted).
    known_indices = [i for i, value in enumerate(line_times) if value is not None]
    if not known_indices:
        lines = split_asr_words_into_lines(words)
        return {
            "lines": lines,
            "stats": {
                "asr_words": len(words),
                "asr_tokens": len(asr_tokens),
                "ref_lines": len(ref_line_objs),
                "ref_tokens": len(ref_tokens),
                "matched_lines": len(lines),
                "estimated_lines": 0,
                "matched_tokens": matched_tokens,
                "coverage": 0.0,
                "matched_line_ratio": 0.0,
                "mode": "asr_fallback",
            },
            "warning": "Reference lines had no usable timestamps; using ASR lines.",
            "mode": "asr_fallback",
        }
    ref_times = [line_obj.get("ref_time_ms") for line_obj in ref_line_objs]
    _fill_reference_line_times(line_times, ref_times, duration_ms)

    # Enforce non-negative, strictly increasing timestamps on the 10ms grid.
    prev_time = -10
    for idx, value in enumerate(line_times):
        t = _round_10(value if value is not None else prev_time + 2000)
        if t < 0:
            t = 0
        if t <= prev_time:
            t = prev_time + 10
        line_times[idx] = t
        prev_time = t

    estimated_lines = 0
    for idx, line_obj in enumerate(ref_line_objs):
        asr_indices = line_matches[idx]
        is_estimated = len(asr_indices) == 0
        if is_estimated:
            estimated_lines += 1
        lines.append(
            {
                "time_ms": int(line_times[idx] or 0),
                "text": line_obj["text"],
                "ref_time_ms": line_obj.get("ref_time_ms"),
                "matched_tokens": len(asr_indices),
                "total_tokens": int(line_obj["token_count"]),
                "estimated": is_estimated,
                "words": line_words[idx],
            }
        )

    coverage = float(matched_tokens) / float(max(1, len(ref_tokens)))
    matched_line_ratio = float(matched_line_count) / float(max(1, len(usable_ref_lines)))
    if coverage < 0.35:
        warning = (
            f"Low reference match: {coverage * 100:.0f}% of reference words matched "
            f"the ASR transcript ({matched_line_count}/{len(usable_ref_lines)} lines). "
            "Check estimated lines before saving."
        )
    return {
        "lines": lines,
        "stats": {
            "asr_words": len(words),
            "asr_tokens": len(asr_tokens),
            "ref_lines": len(ref_line_objs),
            "ref_tokens": len(ref_tokens),
            "matched_lines": matched_line_count,
            "estimated_lines": estimated_lines,
            "matched_tokens": matched_tokens,
            "coverage": round(coverage, 4),
            "matched_line_ratio": round(matched_line_ratio, 4),
            "mode": mode,
        },
        "warning": warning,
        "mode": mode,
    }


def build_generation_result(
    task: Dict[str, Any],
    words: Sequence[Dict[str, Any]],
    reference_text: Optional[str],
    reference_source: Optional[str],
    duration_s: float = 0.0,
    language: str = "auto",
    extra_warnings: Optional[List[str]] = None,
) -> Dict[str, Any]:
    reference = parse_reference_lyrics(reference_text)
    aligned = align_reference_to_asr_lines(
        reference,
        words,
        duration_ms=int(round(duration_s * 1000)) if duration_s else int(task.get("duration_ms") or 0),
    )
    warnings: List[str] = []
    if aligned.get("warning"):
        warnings.append(str(aligned["warning"]))
    if extra_warnings:
        warnings.extend(str(w) for w in extra_warnings)
    return {
        "song_id": task.get("song_id"),
        "title": task.get("title") or "",
        "artists": task.get("artists") or "",
        "language": language,
        "duration_s": round(float(duration_s or 0.0), 3),
        "generated_at": int(time.time() * 1000),
        "reference": {
            "source": reference_source,
            "timed": bool(reference.get("timed")),
            "line_count": len(reference.get("lines") or []),
            "text": reference.get("text") or "",
        },
        "words": [
            {
                "text": str(w.get("text") or ""),
                "start_ms": int(w.get("start_ms") or 0),
                "end_ms": int(w.get("end_ms") or 0),
            }
            for w in words
        ],
        "lines": aligned["lines"],
        "lrc": format_lrc(aligned["lines"]),
        "stats": aligned["stats"],
        "warnings": warnings,
    }


# ---------------------------------------------------------------------------
# GPU worker
# ---------------------------------------------------------------------------

class GpuPipeline:
    def __init__(
        self,
        tmp_dir: Path,
        model_keys: Optional[Sequence[str]] = None,
    ) -> None:
        self.tmp_dir = Path(tmp_dir)
        self.stems_dir = self.tmp_dir / "stems"
        self.stems_dir.mkdir(parents=True, exist_ok=True)
        requested = list(model_keys) if model_keys else list(DEFAULT_MODEL_KEYS)
        self.model_keys: List[str] = []
        self.model_specs: Dict[str, Dict[str, str]] = {}
        for key in requested:
            spec = MODEL_SPECS.get(key)
            if spec is None:
                raise ValueError(f"Unknown ASR model key: {key!r}")
            if key not in self.model_specs:
                self.model_specs[key] = dict(spec)
                self.model_keys.append(key)
        if not self.model_keys:
            raise ValueError("At least one ASR model must be selected")
        self.model_id = self.model_specs[self.model_keys[0]]["id"]
        self._separator = None
        self._processors: Dict[str, Any] = {}
        self._models: Dict[str, Any] = {}
        self._torch = None
        self._loaded = False
        self._load_elapsed_s = 0.0

    def unload(self) -> bool:
        """Release GPU models and cached VRAM/RAM held by this pipeline.

        Returns True when anything was loaded.  The next ``load()`` call
        lazily reloads htdemucs + Cohere models, so this is safe to call
        between tasks or from a worker control message.
        """
        was_loaded = bool(
            self._loaded
            or self._separator is not None
            or self._models
            or self._processors
        )
        self._models.clear()
        self._processors.clear()
        self._separator = None
        self._loaded = False
        self._load_elapsed_s = 0.0
        try:
            self._clear_stems()
        except Exception:  # noqa: BLE001
            pass
        gc.collect()
        torch = self._torch
        if torch is not None:
            try:
                if torch.cuda.is_available():
                    torch.cuda.empty_cache()
                    try:
                        torch.cuda.ipc_collect()
                    except Exception:  # noqa: BLE001
                        pass
            except Exception:  # noqa: BLE001
                pass
        gc.collect()
        return was_loaded

    def _load_torch_flags(self) -> None:
        if self._torch is not None:
            return
        import torch

        # Workarounds from the user's scripts for the AMD BC-250 (gfx1013).
        torch.backends.cudnn.enabled = False
        torch.backends.cuda.enable_flash_sdp(False)
        torch.backends.cuda.enable_mem_efficient_sdp(False)
        torch.backends.cuda.enable_math_sdp(True)
        self._torch = torch

    def load(self, emit, needed_keys: Optional[Sequence[str]] = None) -> None:
        """Load htdemucs + only the Cohere model(s) needed for the current task.

        Auto-align tasks request only the full 2.0 model.  Loading both models
        when only one is needed wastes VRAM and makes accelerate offload
        parameters to CPU/disk on unified-memory GPUs (causing constant SSD
        reads and a large slowdown).
        """
        requested = [
            key for key in (needed_keys or self.model_keys)
            if key in self.model_specs
        ]
        if not requested:
            requested = list(self.model_keys)
        missing_models = [
            key for key in requested
            if key not in self._models or key not in self._processors
        ]
        extra_models = [key for key in list(self._models) if key not in requested]
        need_separator = self._separator is None
        if not need_separator and not missing_models and not extra_models:
            self._loaded = True
            return
        t_load0 = time.perf_counter()
        self._load_torch_flags()
        torch = self._torch
        if torch is None:
            raise RuntimeError("Torch is not available")
        # Free cached VRAM before loading/changing models.
        try:
            torch.cuda.empty_cache()
        except Exception:  # noqa: BLE001
            pass
        if need_separator:
            emit("loading_models", 2, "Loading GPU models (htdemucs + Cohere ASR)…")
            from audio_separator.separator import Separator
            self._separator = Separator(
                output_dir=str(self.stems_dir),
                output_format="WAV",
                demucs_params={"shifts": 0, "overlap": 0.25},
                log_level=30,
            )
            self._separator.load_model(model_filename="htdemucs.yaml")
        if extra_models:
            for key in extra_models:
                self._models.pop(key, None)
                self._processors.pop(key, None)
            gc.collect()
            try:
                torch.cuda.empty_cache()
            except Exception:  # noqa: BLE001
                pass
        if missing_models:
            from transformers import AutoModelForSpeechSeq2Seq, AutoProcessor
            for index, key in enumerate(requested):
                if key not in missing_models:
                    continue
                spec = self.model_specs[key]
                progress = min(14, 4 + index * 5)
                emit(
                    "loading_models",
                    progress,
                    f"Loading {spec['label']} ({spec['id']})…",
                )
                processor = AutoProcessor.from_pretrained(spec["id"])
                # Explicit single-GPU placement: device_map="auto" can silently
                # offload parameters to CPU/disk (meta device) on the BC-250
                # unified-memory GPU, causing constant SSD reads and huge
                # generation slowdowns.  Fail loudly instead of offloading.
                model = AutoModelForSpeechSeq2Seq.from_pretrained(
                    spec["id"],
                    dtype=torch.float16,
                    device_map={"": "cuda:0"},
                    use_kernels=False,
                )
                meta_names = [
                    name for name, param in model.named_parameters()
                    if getattr(param, "device", None) is not None and param.device.type == "meta"
                ]
                if meta_names:
                    raise RuntimeError(
                        f"{spec['label']} has {len(meta_names)} parameters on meta/offloaded device; "
                        "refusing slow CPU/disk offload"
                    )
                self._processors[key] = processor
                self._models[key] = model
                gc.collect()
        self._load_elapsed_s = time.perf_counter() - t_load0
        self._loaded = True

    def _clear_stems(self) -> None:
        self.stems_dir.mkdir(parents=True, exist_ok=True)
        for child in self.stems_dir.iterdir():
            try:
                if child.is_dir():
                    shutil.rmtree(child, ignore_errors=True)
                else:
                    child.unlink(missing_ok=True)
            except OSError:
                pass

    def separate_vocals(self, audio_path: str) -> Path:
        self._clear_stems()
        output_files = self._separator.separate(audio_path)
        candidates: List[Path] = []
        for name in output_files:
            path = Path(name)
            if not path.is_absolute():
                path = self.stems_dir / path
            if path.is_file():
                candidates.append(path)
        if not candidates:
            candidates = [p for p in self.stems_dir.iterdir() if p.is_file()]
        vocals = None
        for path in candidates:
            lower = path.name.lower()
            if "vocal" in lower and "instrumental" not in lower:
                vocals = path
                break
        if vocals is None:
            raise RuntimeError(
                "Vocal separation did not produce a vocal stem. Outputs: "
                + ", ".join(p.name for p in candidates)
            )
        # Remove other stems right away to keep disk usage bounded.
        for path in candidates:
            if path != vocals:
                try:
                    path.unlink(missing_ok=True)
                except OSError:
                    pass
        return vocals

    def transcribe(
        self,
        model_key: str,
        vocals_path: str,
        language: str = "auto",
    ) -> Tuple[List[Dict[str, Any]], float, str, Dict[str, Any]]:
        import torch

        processor = self._processors[model_key]
        model = self._models[model_key]
        lang_param = None if not language or language == "auto" else language

        t0 = time.perf_counter()
        inputs = processor.apply_transcription_request(
            str(vocals_path),
            language=lang_param,
        ).to(model.device, dtype=model.dtype)
        t_pre = time.perf_counter()
        with torch.inference_mode():
            result = model.generate(**inputs, return_alignment_logits=True)
        t_gen = time.perf_counter()
        transcript = processor.decode(
            result.sequences,
            skip_special_tokens=True,
            audio_chunk_index=inputs["audio_chunk_index"],
        )[0]
        # Align each generated audio chunk separately so every chunk's CTC /
        # boundary head is mapped with its exact chunk offset.  Passing one
        # joined transcript makes the processor force-align across chunks,
        # which can misplace repeated phrases and trigger boundary fallbacks.
        try:
            chunk_texts = processor.decode(
                result.sequences,
                skip_special_tokens=True,
            )
            if isinstance(chunk_texts, str):
                chunk_texts = [chunk_texts]
        except Exception:  # noqa: BLE001
            chunk_texts = []
        chunk_rows = len(getattr(result.alignment_logits, "word_timestamp_logits", []))
        if chunk_texts and len(chunk_texts) == chunk_rows:
            timing = processor.align_word_timestamps(
                chunk_texts,
                result.alignment_logits,
                inputs["attention_mask"],
                language=lang_param,
                audio_chunk_index=inputs["audio_chunk_index"],
            )[0]
        else:
            timing = processor.align_word_timestamps(
                [transcript],
                result.alignment_logits,
                inputs["attention_mask"],
                language=lang_param,
                audio_chunk_index=inputs["audio_chunk_index"],
            )[0]
        t_done = time.perf_counter()
        chunks = timing.get("chunks") or []
        words: List[Dict[str, Any]] = []
        for chunk in chunks:
            text = str(chunk.get("text") or "").strip()
            ts = chunk.get("timestamp")
            if not text or not isinstance(ts, (list, tuple)) or len(ts) < 2:
                continue
            try:
                start_s = float(ts[0])
                end_s = float(ts[1])
            except (TypeError, ValueError):
                continue
            if not (math.isfinite(start_s) and math.isfinite(end_s)):
                continue
            words.append(
                {
                    "text": text,
                    "start_ms": max(0, int(round(start_s * 1000))),
                    "end_ms": max(0, int(round(end_s * 1000))),
                }
            )
        words.sort(key=lambda w: (w["start_ms"], w["end_ms"]))
        # Deduplicate identical overlapping chunk-boundary repeats.
        cleaned: List[Dict[str, Any]] = []
        for word in words:
            if cleaned:
                prev = cleaned[-1]
                if (
                    prev["text"].casefold() == word["text"].casefold()
                    and abs(prev["start_ms"] - word["start_ms"]) <= 40
                    and abs(prev["end_ms"] - word["end_ms"]) <= 80
                ):
                    continue
            cleaned.append(word)

        # Estimate audio duration from the vocal stem via soundfile.
        duration_s = 0.0
        try:
            import soundfile as sf

            info = sf.info(str(vocals_path))
            duration_s = float(info.frames) / float(info.samplerate or 1)
        except Exception:
            pass
        warnings: List[str] = []
        if timing.get("alignment_error"):
            warnings.append(f"Alignment head warning: {timing.get('alignment_error')}")
        unaligned = timing.get("unaligned_words") or []
        if unaligned:
            warnings.append(f"{len(unaligned)} ASR word(s) had no timing and were skipped.")
        if not cleaned:
            raise RuntimeError(
                f"No speech/words were detected in the vocals stem ({self.model_specs[model_key]['label']})."
            )
        model_timing = {
            "preprocess_s": round(t_pre - t0, 3),
            "generate_s": round(t_gen - t_pre, 3),
            "decode_align_s": round(t_done - t_gen, 3),
            "transcribe_s": round(t_done - t0, 3),
        }
        return cleaned, duration_s, transcript, {"warnings": warnings, "timing": model_timing}

    @staticmethod
    def _build_comparison(
        model_keys: Sequence[str],
        model_timings: Dict[str, Dict[str, float]],
        separation_s: float,
    ) -> Optional[Dict[str, Any]]:
        if "nano" not in model_keys or "full" not in model_keys:
            return None
        nano = model_timings.get("nano") or {}
        full = model_timings.get("full") or {}
        nano_t = float(nano.get("transcribe_s") or 0.0)
        full_t = float(full.get("transcribe_s") or 0.0)
        nano_pipe = float(nano.get("pipeline_total_s") or (separation_s + nano_t))
        full_pipe = float(full.get("pipeline_total_s") or (separation_s + full_t))
        return {
            "baseline": "nano",
            "model": "full",
            "transcribe_nano_s": round(nano_t, 3),
            "transcribe_full_s": round(full_t, 3),
            "transcribe_delta_s": round(full_t - nano_t, 3),
            "transcribe_ratio": round(full_t / nano_t, 3) if nano_t > 0 else None,
            "pipeline_nano_s": round(nano_pipe, 3),
            "pipeline_full_s": round(full_pipe, 3),
            "pipeline_delta_s": round(full_pipe - nano_pipe, 3),
            "pipeline_ratio": round(full_pipe / nano_pipe, 3) if nano_pipe > 0 else None,
        }

    def process_task(self, task: Dict[str, Any], emit) -> Dict[str, Any]:
        audio_path = str(task.get("audio_path") or "")
        if not Path(audio_path).is_file():
            raise RuntimeError(f"Audio file not found: {audio_path}")
        language = str(task.get("language") or "auto")
        requested_keys = task.get("models")
        model_keys = [
            key for key in self.model_keys
            if not requested_keys or key in requested_keys
        ]
        if not model_keys:
            model_keys = list(self.model_keys)
        self.load(emit, needed_keys=model_keys)
        self._load_torch_flags()

        emit("separating", 15, "Separating vocals (htdemucs on GPU)…")
        t_sep0 = time.perf_counter()
        vocals_path = self.separate_vocals(audio_path)
        separation_s = time.perf_counter() - t_sep0
        try:
            model_results: Dict[str, Dict[str, Any]] = {}
            model_timings: Dict[str, Dict[str, Any]] = {}
            reference_payload: Optional[Dict[str, Any]] = None
            duration_s = 0.0
            step = 55 // max(1, len(model_keys))
            for index, key in enumerate(model_keys):
                spec = self.model_specs[key]
                base_progress = 30 + index * step
                emit(
                    "transcribing",
                    min(80, base_progress),
                    f"Transcribing vocals + word timestamps ({spec['label']})…",
                )
                t0 = time.perf_counter()
                words, model_duration_s, transcript, extra = self.transcribe(
                    key, str(vocals_path), language=language
                )
                transcribe_s = time.perf_counter() - t0
                if model_duration_s:
                    duration_s = max(duration_s, float(model_duration_s))
                emit(
                    "aligning",
                    min(92, base_progress + max(1, step // 2)),
                    f"Aligning {spec['label']} words to online lyric lines…",
                )
                t_align0 = time.perf_counter()
                aligned = build_generation_result(
                    task,
                    words,
                    reference_text=task.get("reference_text"),
                    reference_source=task.get("reference_source"),
                    duration_s=duration_s,
                    language=language,
                    extra_warnings=(extra.get("warnings") or []),
                )
                align_s = time.perf_counter() - t_align0
                if reference_payload is None:
                    reference_payload = aligned["reference"]
                internal_timing = dict(extra.get("timing") or {})
                model_timings[key] = {
                    "transcribe_s": round(transcribe_s, 3),
                    "align_s": round(align_s, 3),
                    "total_s": round(transcribe_s + align_s, 3),
                    "pipeline_total_s": round(separation_s + transcribe_s + align_s, 3),
                    "preprocess_s": internal_timing.get("preprocess_s"),
                    "generate_s": internal_timing.get("generate_s"),
                    "decode_align_s": internal_timing.get("decode_align_s"),
                }
                model_results[key] = {
                    "key": key,
                    "model_id": spec["id"],
                    "label": spec["label"],
                    "transcript": transcript,
                    "words": aligned["words"],
                    "lines": aligned["lines"],
                    "lrc": aligned["lrc"],
                    "stats": aligned["stats"],
                    "warnings": aligned["warnings"],
                    "mode": (aligned.get("stats") or {}).get("mode") or "reference",
                    "timings": model_timings[key],
                }

            comparison = self._build_comparison(model_keys, model_timings, separation_s)
            primary_key = model_keys[0]
            primary = model_results[primary_key]
            total_s = separation_s + sum(
                float(model_timings[key]["total_s"]) for key in model_keys
            )
            result = {
                "song_id": task.get("song_id"),
                "title": task.get("title") or "",
                "artists": task.get("artists") or "",
                "language": language,
                "duration_s": round(float(duration_s or 0.0), 3),
                "generated_at": int(time.time() * 1000),
                "model_id": primary["model_id"],
                "primary_model": primary_key,
                "reference": reference_payload or {
                    "source": task.get("reference_source"),
                    "timed": False,
                    "line_count": 0,
                    "text": str(task.get("reference_text") or ""),
                },
                # Backwards-compatible top-level fields = primary model (nano).
                "words": primary["words"],
                "lines": primary["lines"],
                "lrc": primary["lrc"],
                "stats": primary["stats"],
                "warnings": primary["warnings"],
                "models": model_results,
                "timings": {
                    "separation_s": round(separation_s, 3),
                    "total_s": round(total_s, 3),
                    "model_load_s": round(self._load_elapsed_s, 3),
                    "models": model_timings,
                    "comparison": comparison,
                },
            }
            return result
        finally:
            self._clear_stems()


def _emit(proto, payload: Dict[str, Any]) -> None:
    proto.write(json.dumps(payload, ensure_ascii=False) + "\n")
    proto.flush()


def worker_main(args: argparse.Namespace) -> int:
    # Preserve stdout for the JSON-lines protocol and send all other output to
    # stderr (which the server redirects to a log file).
    proto = os.fdopen(os.dup(1), "w", encoding="utf-8", buffering=1)
    os.dup2(2, 1)
    sys.stdout = sys.stderr

    model_keys = [part.strip() for part in str(args.models or "").split(",") if part.strip()]
    pipeline = GpuPipeline(Path(args.tmp_dir), model_keys=model_keys or None)
    _emit(
        proto,
        {"type": "ready", "pid": os.getpid(), "models": pipeline.model_keys},
    )
    try:
      for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        task: Optional[Dict[str, Any]] = None
        try:
            task = json.loads(line)
            message_type = str(task.get("type") or "")
            if message_type in ("shutdown", "unload"):
                loaded = pipeline.unload()
                print(
                    f"[ghostify-asr] model unload ({message_type}): loaded_before={loaded}",
                    file=sys.stderr,
                    flush=True,
                )
                _emit(
                    proto,
                    {
                        "type": "unloaded",
                        "reason": message_type,
                        "loaded_before": loaded,
                        "pid": os.getpid(),
                    },
                )
                if message_type == "shutdown":
                    break
                continue
            song_id = str(task.get("song_id") or "")

            def emit(stage: str, progress: int, message: str, _song_id=song_id) -> None:
                _emit(
                    proto,
                    {
                        "type": "event",
                        "song_id": _song_id,
                        "stage": stage,
                        "progress": int(progress),
                        "message": message,
                    },
                )

            result = pipeline.process_task(task, emit)
            result_path = str(task.get("result_path") or "")
            if not result_path:
                raise RuntimeError("Task is missing result_path")
            out_path = Path(result_path)
            out_path.parent.mkdir(parents=True, exist_ok=True)
            tmp_path = out_path.with_name(out_path.name + f".{uuid.uuid4().hex[:8]}.tmp")
            tmp_path.write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp_path, out_path)
            _emit(
                proto,
                {
                    "type": "result",
                    "song_id": song_id,
                    "result_path": str(out_path),
                    "reference_source": task.get("reference_source"),
                    "stats": result.get("stats"),
                    "warnings": result.get("warnings"),
                },
            )
        except Exception as exc:  # noqa: BLE001
            song_id = str((task or {}).get("song_id") or "")
            if isinstance(task, dict) and str(task.get("type") or "") in ("unload", "shutdown"):
                # Never turn a control-message failure into a task error.
                print(
                    f"[ghostify-asr] control message failed: {type(exc).__name__}: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
                continue
            traceback.print_exc(file=sys.stderr)
            _emit(
                proto,
                {
                    "type": "error",
                    "song_id": song_id,
                    "error": f"{type(exc).__name__}: {exc}",
                },
            )
    finally:
        # Process exit releases the CUDA context and all Python/C++ RAM too.
        try:
            pipeline.unload()
        except Exception:  # noqa: BLE001
            pass
    return 0


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Ghostify GPU lyric timing worker")
    parser.add_argument("--worker", action="store_true", help="Run JSON-lines worker loop")
    parser.add_argument("--tmp-dir", default="/tmp/ghostify-asr", help="Directory for temporary vocal stems")
    parser.add_argument(
        "--models",
        default=",".join(DEFAULT_MODEL_KEYS),
        help="Comma-separated model keys to run (nano, full)",
    )
    args = parser.parse_args(argv)
    if args.worker:
        return worker_main(args)
    parser.print_help()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
