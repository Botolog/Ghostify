"""Rigid alignment of original internet lyrics to Cohere 2.0 word timings.

The auto-alignment dataset flow is intentionally different from the regular
ASR lyric generator:

  * The *generated* lyrics are the line segmentation of Cohere 2.0's raw ASR
    words, with word-level timestamps from the model.
  * The *original* lyrics are the timed lyrics fetched from the internet
    (LRCLIB / lrclib.net).
  * We test whether the original lyric lines can be placed on top of the
    generated lyrics with ONE global offset (delta t), never retiming lines
    individually.

A high-confidence match approves the original lyrics + delta t + audio file.
A low-confidence match is kept for manual review with all evidence attached.

This module is pure Python (standard library only) so it can be imported by
the web server process without GPU dependencies.
"""

from __future__ import annotations

import difflib
import math
import statistics
from typing import Any, Dict, List, Optional, Sequence, Tuple

from asr_pipeline import (
    _join_asr_words,
    _token_match_weight,
    align_token_sequences,
    format_lrc,
    parse_reference_lyrics,
    split_asr_words_into_lines,
    tokenize_text,
)

# Thresholds for automatic approval.  Kept in the result JSON so the dashboard
# and rejected-song inspector can explain why a song was rejected.
AUTO_ALIGN_THRESHOLDS: Dict[str, Any] = {
    "min_success_score": 0.72,
    "min_token_coverage": 0.55,
    "min_line_ratio": 0.55,
    "min_timing_inlier_ratio": 0.75,
    "min_timing_inlier_lines": 2,
    "timing_tolerance_ms": 1500,
}

# Thresholds for the non-rigid (per-line first-word) mode.  This mode does not
# use a global delta t: every reliable line gets its own first-word timestamp
# from the Cohere 2.0 transcript, and unreliable lines are estimated from the
# nearest reliable lines before and after.
NONRIGID_ALIGN_THRESHOLDS: Dict[str, Any] = {
    "min_success_score": 0.65,
    "min_token_coverage": 0.55,
    "min_reliable_line_ratio": 0.55,
    "min_reliable_lines": 2,
    "min_line_token_coverage": 0.5,
    "fuzzy_first_word_min_line_coverage": 0.75,
}

ALIGN_MODES = ("rigid", "nonrigid")


def normalize_align_mode(value: Optional[str]) -> str:
    raw = str(value or "rigid").strip().lower().replace("_", "-")
    if raw in ("nonrigid", "non-rigid", "per-line", "perline", "individual"):
        return "nonrigid"
    if raw in ("rigid", "global", ""):
        return "rigid"
    raise ValueError(f"Unknown auto-align mode: {value!r}")


def _round_10(value: float) -> int:
    return int(round(float(value) / 10.0)) * 10


def _weighted_median(values: Sequence[Tuple[float, float]]) -> float:
    if not values:
        return 0.0
    ordered = sorted(values, key=lambda item: item[0])
    total = sum(max(0.0, float(weight)) for _value, weight in ordered)
    if total <= 0:
        return float(ordered[len(ordered) // 2][0])
    acc = 0.0
    for value, weight in ordered:
        acc += max(0.0, float(weight))
        if acc >= total / 2.0:
            return float(value)
    return float(ordered[-1][0])


def _quantile(values: Sequence[float], fraction: float) -> Optional[float]:
    if not values:
        return None
    ordered = sorted(float(v) for v in values)
    if len(ordered) == 1:
        return ordered[0]
    pos = max(0.0, min(1.0, fraction)) * (len(ordered) - 1)
    lo = int(pos)
    hi = min(len(ordered) - 1, lo + 1)
    if lo == hi:
        return ordered[lo]
    frac = pos - lo
    return ordered[lo] * (1.0 - frac) + ordered[hi] * frac


def _tokenize_asr_words(words: Sequence[Dict[str, Any]]) -> List[Dict[str, Any]]:
    tokens: List[Dict[str, Any]] = []
    for word_index, word in enumerate(words):
        text = str(word.get("text") or "").strip()
        start_ms = int(word.get("start_ms") or 0)
        end_ms = int(word.get("end_ms") or start_ms)
        if not text:
            continue
        for token in tokenize_text(text):
            tokens.append(
                {
                    "norm": token["norm"],
                    "raw": token["raw"],
                    "word_index": word_index,
                    "start_ms": start_ms,
                    "end_ms": end_ms,
                }
            )
    return tokens


def _generated_lines_from_words(
    words: Sequence[Dict[str, Any]],
) -> List[Dict[str, Any]]:
    """Build the 2.0-generated timed lines from raw ASR words."""
    lines = split_asr_words_into_lines(words)
    # Mark provenance explicitly for the UI.
    for line in lines:
        line["source"] = "asr_2.0"
    return lines


def _early_result(
    reference_text: str,
    reference_source: Optional[str],
    generated_words: Sequence[Dict[str, Any]],
    reason: str,
    message: str,
) -> Dict[str, Any]:
    reference = parse_reference_lyrics(reference_text)
    original_lines = []
    for idx, item in enumerate(reference.get("lines") or []):
        text = str(item.get("text") or "").strip()
        if not text:
            continue
        tokens = tokenize_text(text)
        original_lines.append(
            {
                "line_index": len(original_lines),
                "text": text,
                "time_ms": item.get("time_ms"),
                "total_tokens": len(tokens),
                "matched_tokens": 0,
                "matched": False,
                "timing_inlier": False,
                "residual_ms": None,
                "asr_time_ms": None,
                "shifted_time_ms": item.get("time_ms"),
                "words": [],
            }
        )
    generated_lines = _generated_lines_from_words(generated_words)
    zero_metrics = {
        "asr_words": len(generated_words),
        "asr_tokens": 0,
        "total_ref_tokens": sum(int(line["total_tokens"]) for line in original_lines),
        "matched_tokens": 0,
        "exact_matched_tokens": 0,
        "token_coverage": 0.0,
        "exact_token_coverage": 0.0,
        "total_ref_lines": len(original_lines),
        "matched_lines": 0,
        "timing_inlier_lines": 0,
        "matched_line_ratio": 0.0,
        "timing_inlier_ratio": 0.0,
        "line_success_rate": 0.0,
        "timing_tolerance_ms": int(AUTO_ALIGN_THRESHOLDS["timing_tolerance_ms"]),
        "median_abs_residual_ms": None,
        "p90_abs_residual_ms": None,
        "success_score": 0.0,
    }
    return {
        "mode": "rigid",
        "approved": False,
        "reason": reason,
        "message": message,
        "delta_ms": None,
        "success_score": 0.0,
        "thresholds": dict(AUTO_ALIGN_THRESHOLDS),
        "metrics": zero_metrics,
        "reference": {
            "source": reference_source,
            "timed": bool(reference.get("timed")),
            "line_count": len(original_lines),
            "text": str(reference_text or ""),
        },
        "original_lyrics": str(reference_text or ""),
        "original_lines": original_lines,
        "generated_lines": generated_lines,
        "generated_lrc": format_lrc(generated_lines),
        "lines": original_lines,
        "shifted_lrc": None,
        "warnings": [message],
    }


def rigid_align_original_to_generated(
    reference_text: str,
    generated_words: Sequence[Dict[str, Any]],
    reference_source: Optional[str] = None,
    duration_ms: int = 0,
) -> Dict[str, Any]:
    """Rigidly align original timed lyrics to Cohere 2.0 generated word timings.

    The returned dict contains the verdict, one global ``delta_ms``, detailed
    metrics, per-line inspection data and the shifted LRC output.
    """
    text = str(reference_text or "").strip()
    reference = parse_reference_lyrics(text)
    if not text:
        return _early_result(
            reference_text,
            reference_source,
            generated_words,
            "no_online_lyrics",
            "No original lyrics were found for this song.",
        )

    raw_lines = list(reference.get("lines") or [])
    if not raw_lines:
        return _early_result(
            reference_text,
            reference_source,
            generated_words,
            "empty_lyrics",
            "Original lyrics contained no usable lines.",
        )
    if not reference.get("timed"):
        return _early_result(
            reference_text,
            reference_source,
            generated_words,
            "plain_lyrics",
            "Original internet lyrics are plain text (no timestamps); a rigid Δt cannot be applied.",
        )
    if not generated_words:
        return _early_result(
            reference_text,
            reference_source,
            generated_words,
            "no_asr_words",
            "Cohere 2.0 returned no word timestamps for this song.",
        )

    # -- Reference tokens/lines ------------------------------------------
    ref_lines: List[Dict[str, Any]] = []
    ref_tokens: List[Dict[str, Any]] = []
    for item in raw_lines:
        line_text = str(item.get("text") or "").strip()
        if not line_text:
            continue
        tokens = tokenize_text(line_text)
        line_obj = {
            "line_index": len(ref_lines),
            "text": line_text,
            "time_ms": item.get("time_ms"),
            "token_start": len(ref_tokens),
            "token_count": len(tokens),
        }
        for tok in tokens:
            ref_tokens.append(
                {
                    "norm": tok["norm"],
                    "raw": tok["raw"],
                    "line_index": line_obj["line_index"],
                }
            )
        ref_lines.append(line_obj)

    if not ref_lines or not ref_tokens:
        return _early_result(
            reference_text,
            reference_source,
            generated_words,
            "empty_lyrics",
            "Original lyrics contained no matchable words.",
        )

    # -- ASR word/tokens --------------------------------------------------
    asr_tokens = _tokenize_asr_words(generated_words)
    generated_lines = _generated_lines_from_words(generated_words)
    generated_lrc = format_lrc(generated_lines)
    if not asr_tokens:
        return _early_result(
            reference_text,
            reference_source,
            generated_words,
            "no_asr_words",
            "Cohere 2.0 words contained no matchable tokens.",
        )

    mapping = align_token_sequences(
        [tok["norm"] for tok in ref_tokens],
        [tok["norm"] for tok in asr_tokens],
    )

    matched_tokens = 0
    exact_matched_tokens = 0
    line_matches: List[List[int]] = [[] for _ in ref_lines]
    for ref_index, asr_index in enumerate(mapping):
        if asr_index < 0:
            continue
        matched_tokens += 1
        if ref_tokens[ref_index]["norm"] == asr_tokens[asr_index]["norm"]:
            exact_matched_tokens += 1
        line_matches[ref_tokens[ref_index]["line_index"]].append(asr_index)

    # -- Per-line first matched word and delta candidates -----------------
    line_info: List[Dict[str, Any]] = []
    delta_candidates: List[Tuple[float, float]] = []
    for idx, line_obj in enumerate(ref_lines):
        unique_indices: List[int] = []
        seen_tokens = set()
        for asr_index in line_matches[idx]:
            if asr_index not in seen_tokens:
                seen_tokens.add(asr_index)
                unique_indices.append(asr_index)
        matched_word_indices: List[int] = []
        seen_words = set()
        matched_words: List[Dict[str, Any]] = []
        for asr_index in unique_indices:
            token = asr_tokens[asr_index]
            widx = int(token["word_index"])
            if widx in seen_words:
                continue
            seen_words.add(widx)
            matched_word_indices.append(widx)
            word = generated_words[widx]
            matched_words.append(
                {
                    "text": str(word.get("text") or ""),
                    "start_ms": int(word.get("start_ms") or 0),
                    "end_ms": int(word.get("end_ms") or word.get("start_ms") or 0),
                }
            )

        orig_time = line_obj.get("time_ms")
        matched = bool(unique_indices)
        asr_time_ms = None
        delta_i = None
        if matched:
            asr_time_ms = int(asr_tokens[unique_indices[0]]["start_ms"])
            if orig_time is not None:
                delta_i = float(asr_time_ms - int(orig_time))
                delta_candidates.append((delta_i, float(max(1, len(unique_indices)))))

        line_info.append(
            {
                "line_index": idx,
                "text": line_obj["text"],
                "time_ms": orig_time,
                "total_tokens": int(line_obj["token_count"]),
                "matched_tokens": len(unique_indices),
                "matched": matched,
                "asr_time_ms": asr_time_ms,
                "delta_candidate_ms": delta_i,
                "matched_words": matched_words,
            }
        )

    tolerance = int(AUTO_ALIGN_THRESHOLDS["timing_tolerance_ms"])
    delta_ms: Optional[int] = None
    if delta_candidates:
        # Find the global offset with the largest weighted support within the
        # timing tolerance.  This is robust to a handful of misheard lines or
        # repeated chorus lines that matched a different occurrence.
        best_score = -1.0
        best_candidate = delta_candidates[0][0]
        for cand, _weight in delta_candidates:
            support = sum(
                weight
                for value, weight in delta_candidates
                if abs(value - cand) <= tolerance
            )
            if support > best_score:
                best_score = support
                best_candidate = cand
        inlier_values = [
            (value, weight)
            for value, weight in delta_candidates
            if abs(value - best_candidate) <= tolerance
        ]
        refined = _weighted_median(inlier_values)
        # Recompute inliers around the refined offset, then take one more
        # weighted median so the reported delta sits in the centre.
        inlier_values = [
            (value, weight)
            for value, weight in delta_candidates
            if abs(value - refined) <= tolerance
        ]
        refined = _weighted_median(inlier_values if inlier_values else [(refined, 1.0)])
        delta_ms = _round_10(refined)

    # -- Residual / consistency metrics ----------------------------------
    matched_lines = 0
    timing_inlier_lines = 0
    residuals: List[float] = []
    for info in line_info:
        info["shifted_time_ms"] = None
        info["residual_ms"] = None
        info["timing_inlier"] = False
        if info["matched"]:
            matched_lines += 1
        if info["matched"] and delta_ms is not None and info["delta_candidate_ms"] is not None:
            residual = float(info["delta_candidate_ms"]) - float(delta_ms)
            info["residual_ms"] = int(round(residual))
            residuals.append(abs(residual))
            if abs(residual) <= tolerance:
                timing_inlier_lines += 1
                info["timing_inlier"] = True

    total_ref_tokens = len(ref_tokens)
    total_ref_lines = len(ref_lines)
    coverage = float(matched_tokens) / float(max(1, total_ref_tokens))
    exact_coverage = float(exact_matched_tokens) / float(max(1, total_ref_tokens))
    line_ratio = float(matched_lines) / float(max(1, total_ref_lines))
    timing_ratio = (
        float(timing_inlier_lines) / float(matched_lines) if matched_lines > 0 else 0.0
    )
    line_success_rate = float(timing_inlier_lines) / float(max(1, total_ref_lines))
    success_score = (
        0.45 * coverage
        + 0.25 * line_success_rate
        + 0.15 * line_ratio
        + 0.15 * timing_ratio
    )

    checks = {
        "success_score": success_score >= float(AUTO_ALIGN_THRESHOLDS["min_success_score"]),
        "token_coverage": coverage >= float(AUTO_ALIGN_THRESHOLDS["min_token_coverage"]),
        "line_ratio": line_ratio >= float(AUTO_ALIGN_THRESHOLDS["min_line_ratio"]),
        "timing_inlier_ratio": timing_ratio
        >= float(AUTO_ALIGN_THRESHOLDS["min_timing_inlier_ratio"]),
        "timing_inlier_lines": timing_inlier_lines
        >= int(AUTO_ALIGN_THRESHOLDS["min_timing_inlier_lines"]),
    }
    approved = all(checks.values()) and delta_ms is not None
    if approved:
        reason = None
        message = (
            f"Auto-approved · Δt {delta_ms:+d} ms · success {success_score * 100:.0f}% "
            f"({matched_lines}/{total_ref_lines} lines, {timing_inlier_lines} timing inliers)"
        )
    elif matched_tokens == 0 or matched_lines == 0:
        reason = "no_match"
        message = "No original lyric lines matched the Cohere 2.0 transcript."
    else:
        reason = "low_success"
        reasons_failed = [name for name, ok in checks.items() if not ok]
        message = (
            f"Needs review: success {success_score * 100:.0f}% · "
            f"coverage {coverage * 100:.0f}% · lines {matched_lines}/{total_ref_lines} · "
            f"timing inliers {timing_inlier_lines}/{max(1, matched_lines)} "
            f"(failed: {', '.join(reasons_failed) or 'threshold'})"
        )

    # Apply the same single delta to every original line, clamp to a valid
    # monotonic LRC grid for the approved output.
    shifted_times: List[int] = []
    prev = -10
    for info in line_info:
        orig = info.get("time_ms")
        base = int(orig) if orig is not None else 0
        if delta_ms is not None:
            candidate = _round_10(base + delta_ms)
        else:
            candidate = _round_10(base)
        candidate = max(0, candidate)
        if candidate <= prev:
            candidate = prev + 10
        prev = candidate
        info["shifted_time_ms"] = candidate
        shifted_times.append(candidate)

    shifted_lines = [
        {"time_ms": shifted_times[idx], "text": info["text"]}
        for idx, info in enumerate(line_info)
    ]
    shifted_lrc = format_lrc(shifted_lines)

    warnings: List[str] = []
    if not approved:
        warnings.append(message)
    if matched_lines > 0 and timing_ratio < 0.75:
        warnings.append(
            f"Timing is inconsistent under a single offset: only {timing_inlier_lines}/{matched_lines} "
            f"matched lines fall within ±{tolerance} ms of the chosen Δt."
        )

    median_abs = (
        _round_10(statistics.median(residuals)) if residuals else None
    )
    p90_abs = _round_10(_quantile(residuals, 0.9) or 0.0) if residuals else None

    metrics = {
        "asr_words": len(generated_words),
        "asr_tokens": len(asr_tokens),
        "total_ref_tokens": total_ref_tokens,
        "matched_tokens": matched_tokens,
        "exact_matched_tokens": exact_matched_tokens,
        "token_coverage": round(coverage, 4),
        "exact_token_coverage": round(exact_coverage, 4),
        "total_ref_lines": total_ref_lines,
        "matched_lines": matched_lines,
        "timing_inlier_lines": timing_inlier_lines,
        "matched_line_ratio": round(line_ratio, 4),
        "timing_inlier_ratio": round(timing_ratio, 4),
        "line_success_rate": round(line_success_rate, 4),
        "timing_tolerance_ms": tolerance,
        "median_abs_residual_ms": median_abs,
        "p90_abs_residual_ms": p90_abs,
        "success_score": round(success_score, 4),
    }

    return {
        "mode": "rigid",
        "approved": approved,
        "reason": reason,
        "message": message,
        "checks": checks,
        "delta_ms": delta_ms,
        "success_score": round(success_score, 4),
        "thresholds": dict(AUTO_ALIGN_THRESHOLDS),
        "metrics": metrics,
        "reference": {
            "source": reference_source,
            "timed": True,
            "line_count": total_ref_lines,
            "text": text,
        },
        "original_lyrics": text,
        "original_lines": line_info,
        "generated_lines": generated_lines,
        "generated_lrc": generated_lrc,
        "lines": line_info,
        "shifted_lrc": shifted_lrc,
        "warnings": warnings,
        "duration_ms": int(duration_ms or 0),
    }

# ---------------------------------------------------------------------------
# Non-rigid (per-line first-word) alignment
# ---------------------------------------------------------------------------


def _nonrigid_early_result(
    reference_text: str,
    reference_source: Optional[str],
    generated_words: Sequence[Dict[str, Any]],
    reason: str,
    message: str,
    duration_ms: int = 0,
) -> Dict[str, Any]:
    """Result skeleton for a non-rigid run that could not be aligned."""
    reference = parse_reference_lyrics(reference_text)
    original_lines: List[Dict[str, Any]] = []
    for item in reference.get("lines") or []:
        text = str(item.get("text") or "").strip()
        if not text:
            continue
        tokens = tokenize_text(text)
        first_raw = tokens[0]["raw"] if tokens else ""
        original_lines.append(
            {
                "line_index": len(original_lines),
                "text": text,
                "time_ms": item.get("time_ms"),
                "original_time_ms": item.get("time_ms"),
                "total_tokens": len(tokens),
                "matched_tokens": 0,
                "matched": False,
                "reliable": False,
                "estimated": True,
                "status": "unmatched",
                "source": "estimated",
                "first_word_text": first_raw,
                "first_word": {
                    "text": first_raw,
                    "matched": False,
                    "match": None,
                    "weight": 0,
                },
                "match_confidence": 0.0,
                "asr_time_ms": None,
                "calculated_time_ms": None,
                "shifted_time_ms": None,
                "delta_candidate_ms": None,
                "residual_ms": None,
                "timing_inlier": False,
                "estimated_from": None,
                "matched_words": [],
                "words": [],
            }
        )
    generated_lines = _generated_lines_from_words(generated_words)
    total_lines = len(original_lines)
    zero_metrics = {
        "asr_words": len(generated_words),
        "asr_tokens": 0,
        "total_ref_tokens": sum(int(line["total_tokens"]) for line in original_lines),
        "matched_tokens": 0,
        "exact_matched_tokens": 0,
        "token_coverage": 0.0,
        "exact_token_coverage": 0.0,
        "total_ref_lines": total_lines,
        "matched_lines": 0,
        "token_matched_lines": 0,
        "reliable_lines": 0,
        "estimated_lines": total_lines,
        "uncertain_lines": 0,
        "unmatched_lines": total_lines,
        "first_word_matched_lines": 0,
        "exact_first_word_lines": 0,
        "matched_line_ratio": 0.0,
        "reliable_line_ratio": 0.0,
        "estimated_line_ratio": 1.0 if total_lines else 0.0,
        "first_word_ratio": 0.0,
        "exact_first_word_ratio": 0.0,
        "line_success_rate": 0.0,
        "success_score": 0.0,
    }
    return {
        "mode": "nonrigid",
        "approved": False,
        "reason": reason,
        "message": message,
        "checks": {},
        "delta_ms": None,
        "success_score": 0.0,
        "thresholds": dict(NONRIGID_ALIGN_THRESHOLDS),
        "metrics": zero_metrics,
        "reference": {
            "source": reference_source,
            "timed": bool(reference.get("timed")),
            "line_count": total_lines,
            "text": str(reference_text or ""),
        },
        "original_lyrics": str(reference_text or ""),
        "original_lines": original_lines,
        "generated_lines": generated_lines,
        "generated_lrc": format_lrc(generated_lines),
        "lines": original_lines,
        "calculated_lrc": None,
        "shifted_lrc": None,
        "warnings": [message],
        "duration_ms": int(duration_ms or 0),
    }


def _line_original_ms(line: Dict[str, Any]) -> Optional[float]:
    for key in ("original_time_ms", "time_ms"):
        raw = line.get(key)
        if raw is None:
            continue
        try:
            value = float(raw)
        except (TypeError, ValueError):
            continue
        if math.isfinite(value):
            return value
    return None


def _fit_original_to_generated(
    pairs: Sequence[Tuple[float, float]],
) -> Optional[Tuple[float, float]]:
    """Fit generated_ms = slope * original_ms + intercept from anchor pairs."""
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
    xs = [p[0] for p in clean]
    if max(xs) - min(xs) < 20.0:
        return None
    mx = sum(x for x, _ in clean) / len(clean)
    my = sum(y for _, y in clean) / len(clean)
    denom = sum((x - mx) ** 2 for x, _ in clean)
    if denom <= 1e-9:
        return None
    slope = sum((x - mx) * (y - my) for x, y in clean) / denom
    intercept = my - slope * mx
    if not math.isfinite(slope) or not math.isfinite(intercept) or slope <= 0.0:
        return None
    return slope, intercept


def _apply_nonrigid_times(
    line_info: List[Dict[str, Any]],
    duration_ms: int = 0,
) -> None:
    """Fill per-line calculated times from reliable anchors.

    Reliable lines keep their own first-word Cohere timestamp.  Missing or
    low-confidence lines are estimated from surrounding reliable lines:

    * When the fetched LRCLIB lyrics carry original timestamps, each missing
      line keeps its **original relative position** between the surrounding
      reliable lines (e.g. if line B was 1/3 of the way from A to C in the
      LRCLIB timing, it is placed 1/3 of the way from A's to C's generated
      timing).  This works for runs with multiple missing lines too.
    * Up to 2 reliable anchors before and 2 after the missing block provide
      local context for head/tail extrapolation and for the rare case where
      immediate anchor original timings are unavailable; a local linear
      original-time -> generated-time mapping is fitted from those anchors.
    * If original timing is unavailable (plain lyrics), fall back to the old
      line-position average/interpolation and spacing-based extrapolation.

    Timestamps are then snapped to a strictly increasing 10 ms grid without
    using any global delta t.
    """
    n = len(line_info)
    anchors = [
        i
        for i, line in enumerate(line_info)
        if line.get("reliable") and line.get("asr_time_ms") is not None
    ]
    if not anchors:
        for line in line_info:
            line["calculated_time_ms"] = None
            line["shifted_time_ms"] = None
            line["estimated_from"] = None
        return

    times: List[Optional[float]] = [None] * n
    original_times: List[Optional[float]] = [_line_original_ms(line) for line in line_info]
    for i in anchors:
        times[i] = float(line_info[i]["asr_time_ms"])

    # Fallback spacing from reliable anchors (ms of generated time per line).
    spacings: List[float] = []
    for left, right in zip(anchors, anchors[1:]):
        gap = right - left
        delta = float(times[right]) - float(times[left])
        if gap > 0 and delta > 0:
            spacings.append(delta / float(gap))
    if spacings:
        spacing = float(statistics.median(spacings))
    elif duration_ms and duration_ms > 0:
        spacing = float(duration_ms) / float(max(1, n + 1))
    else:
        spacing = 2000.0
    spacing = max(300.0, min(10000.0, spacing))

    all_anchor_pairs = [
        (original_times[a], float(times[a]))
        for a in anchors
        if original_times[a] is not None and times[a] is not None
    ]

    # -- Interior gaps between reliable anchors ---------------------------
    for pos in range(len(anchors) - 1):
        left = anchors[pos]
        right = anchors[pos + 1]
        span = right - left
        if span <= 1:
            continue
        left_time = float(times[left])
        right_time = float(times[right])
        orig_left = original_times[left]
        orig_right = original_times[right]
        proportional = (
            orig_left is not None
            and orig_right is not None
            and orig_right - orig_left >= 20.0
        )

        # Up to 2 reliable anchors backwards (incl. left) and 2 forwards
        # (incl. right) for local context / fallback mapping.
        pre_context = [a for a in anchors if a <= left][-2:]
        post_context = [a for a in anchors if a >= right][:2]
        context_indices: List[int] = []
        for idx in pre_context + post_context:
            if idx not in context_indices:
                context_indices.append(idx)
        context_pairs = [
            (original_times[a], float(times[a]))
            for a in context_indices
            if original_times[a] is not None and times[a] is not None
        ]
        context_map = _fit_original_to_generated(context_pairs)
        if context_map is None:
            context_map = _fit_original_to_generated(all_anchor_pairs)

        last_fraction: Optional[float] = None
        for i in range(left + 1, right):
            orig_i = original_times[i]
            if proportional and orig_i is not None and orig_left is not None and orig_right is not None:
                raw_fraction = (orig_i - orig_left) / (orig_right - orig_left)
                fraction = max(0.0, min(1.0, raw_fraction))
                if last_fraction is not None:
                    fraction = max(fraction, last_fraction)
                last_fraction = fraction
                times[i] = left_time + (right_time - left_time) * fraction
                estimate: Dict[str, Any] = {
                    "method": "lrclib_proportional_interpolation",
                    "before_line_index": left,
                    "after_line_index": right,
                    "before_time_ms": int(line_info[left]["asr_time_ms"]),
                    "after_time_ms": int(line_info[right]["asr_time_ms"]),
                    "before_original_time_ms": int(round(orig_left)),
                    "after_original_time_ms": int(round(orig_right)),
                    "line_original_time_ms": int(round(orig_i)),
                    "original_fraction": round(fraction, 6),
                    "context_line_indices": context_indices,
                    "context_anchor_count": len(context_pairs),
                    "missing_run_length": span - 1,
                }
                if raw_fraction < 0.0 or raw_fraction > 1.0:
                    estimate["fraction_clamped"] = True
                line_info[i]["estimated_from"] = estimate
                continue

            # Immediate anchors lack original timing: use the local context
            # mapping if possible before falling back to line position.
            mapped_time: Optional[float] = None
            if orig_i is not None and context_map is not None:
                slope, intercept = context_map
                predicted = slope * orig_i + intercept
                if math.isfinite(predicted):
                    mapped_time = max(left_time, min(right_time, predicted))
            if mapped_time is not None:
                times[i] = mapped_time
                frac_mapped = (
                    (mapped_time - left_time) / (right_time - left_time)
                    if right_time > left_time
                    else 0.0
                )
                if last_fraction is not None:
                    frac_mapped = max(frac_mapped, last_fraction)
                last_fraction = frac_mapped
                line_info[i]["estimated_from"] = {
                    "method": "lrclib_context_linear_interpolation",
                    "before_line_index": left,
                    "after_line_index": right,
                    "before_time_ms": int(line_info[left]["asr_time_ms"]),
                    "after_time_ms": int(line_info[right]["asr_time_ms"]),
                    "line_original_time_ms": int(round(orig_i)),
                    "context_line_indices": context_indices,
                    "context_anchor_count": len(context_pairs),
                    "missing_run_length": span - 1,
                }
                continue

            fraction = float(i - left) / float(span)
            if last_fraction is not None:
                fraction = max(fraction, last_fraction)
            last_fraction = fraction
            times[i] = left_time + (right_time - left_time) * fraction
            method = (
                "before_after_average"
                if span == 2
                else "before_after_interpolation"
            )
            line_info[i]["estimated_from"] = {
                "method": method,
                "before_line_index": left,
                "after_line_index": right,
                "before_time_ms": int(line_info[left]["asr_time_ms"]),
                "after_time_ms": int(line_info[right]["asr_time_ms"]),
                "fallback": "original_timing_unavailable",
                "missing_run_length": span - 1,
            }

    # -- Head: missing lines before the first reliable anchor --------------
    first_anchor = anchors[0]
    if first_anchor > 0:
        first_time = float(times[first_anchor])
        head_context = anchors[:2]  # up to 2 reliable lines forwards
        head_pairs = [
            (original_times[a], float(times[a]))
            for a in head_context
            if original_times[a] is not None and times[a] is not None
        ]
        head_map = _fit_original_to_generated(head_pairs)
        if head_map is None:
            head_map = _fit_original_to_generated(all_anchor_pairs)
        for i in range(first_anchor):
            orig_i = original_times[i]
            mapped_time: Optional[float] = None
            if orig_i is not None and head_map is not None:
                slope, intercept = head_map
                predicted = slope * orig_i + intercept
                if math.isfinite(predicted):
                    reserve = max(0.0, first_time - 10.0 * float(first_anchor - i))
                    mapped_time = max(0.0, min(predicted, reserve))
            if mapped_time is not None:
                times[i] = mapped_time
                line_info[i]["estimated_from"] = {
                    "method": "lrclib_proportional_extrapolation",
                    "extrapolated": "before",
                    "after_line_index": first_anchor,
                    "after_time_ms": int(line_info[first_anchor]["asr_time_ms"]),
                    "line_original_time_ms": int(round(orig_i)),
                    "context_line_indices": head_context,
                    "context_anchor_count": len(head_pairs),
                    "missing_run_length": first_anchor,
                }
            else:
                times[i] = max(0.0, first_time - spacing * float(first_anchor - i))
                line_info[i]["estimated_from"] = {
                    "method": "after_extrapolated",
                    "after_line_index": first_anchor,
                    "after_time_ms": int(line_info[first_anchor]["asr_time_ms"]),
                    "spacing_ms": _round_10(spacing),
                    "fallback": "original_timing_unavailable",
                    "missing_run_length": first_anchor,
                }

    # -- Tail: missing lines after the last reliable anchor ----------------
    last_anchor = anchors[-1]
    if last_anchor < n - 1:
        last_time = float(times[last_anchor])
        tail_context = anchors[-2:]  # up to 2 reliable lines backwards
        tail_pairs = [
            (original_times[a], float(times[a]))
            for a in tail_context
            if original_times[a] is not None and times[a] is not None
        ]
        tail_map = _fit_original_to_generated(tail_pairs)
        if tail_map is None:
            tail_map = _fit_original_to_generated(all_anchor_pairs)
        for i in range(last_anchor + 1, n):
            orig_i = original_times[i]
            mapped_time: Optional[float] = None
            if orig_i is not None and tail_map is not None:
                slope, intercept = tail_map
                predicted = slope * orig_i + intercept
                if math.isfinite(predicted):
                    reserve = last_time + 10.0 * float(i - last_anchor)
                    upper = float(duration_ms) if duration_ms and duration_ms > reserve else None
                    mapped_time = max(reserve, predicted)
                    if upper is not None:
                        mapped_time = min(mapped_time, upper)
            if mapped_time is not None:
                times[i] = mapped_time
                line_info[i]["estimated_from"] = {
                    "method": "lrclib_proportional_extrapolation",
                    "extrapolated": "after",
                    "before_line_index": last_anchor,
                    "before_time_ms": int(line_info[last_anchor]["asr_time_ms"]),
                    "line_original_time_ms": int(round(orig_i)),
                    "context_line_indices": tail_context,
                    "context_anchor_count": len(tail_pairs),
                    "missing_run_length": n - 1 - last_anchor,
                }
            else:
                times[i] = last_time + spacing * float(i - last_anchor)
                line_info[i]["estimated_from"] = {
                    "method": "before_extrapolated",
                    "before_line_index": last_anchor,
                    "before_time_ms": int(line_info[last_anchor]["asr_time_ms"]),
                    "spacing_ms": _round_10(spacing),
                    "fallback": "original_timing_unavailable",
                    "missing_run_length": n - 1 - last_anchor,
                }

    prev = -10
    for i, line in enumerate(line_info):
        value = times[i]
        if value is None:
            value = float(prev + 10)
        snapped = _round_10(max(0.0, value))
        if snapped <= prev:
            snapped = prev + 10
        prev = snapped
        line["calculated_time_ms"] = snapped
        line["shifted_time_ms"] = snapped


def nonrigid_align_original_to_generated(
    reference_text: str,
    generated_words: Sequence[Dict[str, Any]],
    reference_source: Optional[str] = None,
    duration_ms: int = 0,
) -> Dict[str, Any]:
    """Align original lyrics per line using each line's first ASR word time.

    Unlike the rigid aligner, there is no global delta t and the original
    lyric timestamps are not required (plain internet lyrics work too).
    Instead, the calculated LRC always uses the original lyric text with new
    per-line timestamps.  A line is reliable when its first word maps to a
    Cohere 2.0 word and the line has enough matched token coverage; otherwise
    its start time is estimated from the closest reliable lines before/after.
    """
    text = str(reference_text or "").strip()
    reference = parse_reference_lyrics(text)
    if not text:
        return _nonrigid_early_result(
            reference_text,
            reference_source,
            generated_words,
            "no_online_lyrics",
            "No original lyrics were found for this song.",
            duration_ms=duration_ms,
        )

    raw_lines = list(reference.get("lines") or [])
    if not raw_lines:
        return _nonrigid_early_result(
            reference_text,
            reference_source,
            generated_words,
            "empty_lyrics",
            "Original lyrics contained no usable lines.",
            duration_ms=duration_ms,
        )
    if not generated_words:
        return _nonrigid_early_result(
            reference_text,
            reference_source,
            generated_words,
            "no_asr_words",
            "Cohere 2.0 returned no word timestamps for this song.",
            duration_ms=duration_ms,
        )

    # -- Reference tokens/lines ------------------------------------------
    ref_lines: List[Dict[str, Any]] = []
    ref_tokens: List[Dict[str, Any]] = []
    for item in raw_lines:
        line_text = str(item.get("text") or "").strip()
        if not line_text:
            continue
        tokens = tokenize_text(line_text)
        line_obj = {
            "line_index": len(ref_lines),
            "text": line_text,
            "time_ms": item.get("time_ms"),
            "token_start": len(ref_tokens),
            "token_count": len(tokens),
        }
        for tok in tokens:
            ref_tokens.append(
                {
                    "norm": tok["norm"],
                    "raw": tok["raw"],
                    "line_index": line_obj["line_index"],
                }
            )
        ref_lines.append(line_obj)

    if not ref_lines:
        return _nonrigid_early_result(
            reference_text,
            reference_source,
            generated_words,
            "empty_lyrics",
            "Original lyrics contained no usable lines.",
            duration_ms=duration_ms,
        )
    if not ref_tokens:
        return _nonrigid_early_result(
            reference_text,
            reference_source,
            generated_words,
            "empty_lyrics",
            "Original lyrics contained no matchable words.",
            duration_ms=duration_ms,
        )

    # -- ASR word/tokens --------------------------------------------------
    asr_tokens = _tokenize_asr_words(generated_words)
    generated_lines = _generated_lines_from_words(generated_words)
    generated_lrc = format_lrc(generated_lines)
    if not asr_tokens:
        return _nonrigid_early_result(
            reference_text,
            reference_source,
            generated_words,
            "no_asr_words",
            "Cohere 2.0 words contained no matchable tokens.",
            duration_ms=duration_ms,
        )

    # Global monotonic LCS alignment keeps every reference line on its own
    # ordered ASR occurrence, including repeated chorus lines.
    mapping = align_token_sequences(
        [tok["norm"] for tok in ref_tokens],
        [tok["norm"] for tok in asr_tokens],
    )

    matched_tokens = 0
    exact_matched_tokens = 0
    line_matches: List[List[int]] = [[] for _ in ref_lines]
    for ref_index, asr_index in enumerate(mapping):
        if asr_index < 0:
            continue
        matched_tokens += 1
        if ref_tokens[ref_index]["norm"] == asr_tokens[asr_index]["norm"]:
            exact_matched_tokens += 1
        line_matches[ref_tokens[ref_index]["line_index"]].append(asr_index)

    min_line_cov = float(NONRIGID_ALIGN_THRESHOLDS["min_line_token_coverage"])
    fuzzy_min_cov = float(
        NONRIGID_ALIGN_THRESHOLDS["fuzzy_first_word_min_line_coverage"]
    )

    line_info: List[Dict[str, Any]] = []
    token_matched_lines = 0
    reliable_lines = 0
    first_word_matched_lines = 0
    exact_first_word_lines = 0
    for idx, line_obj in enumerate(ref_lines):
        unique_indices: List[int] = []
        seen_indices = set()
        for asr_index in line_matches[idx]:
            if asr_index not in seen_indices:
                seen_indices.add(asr_index)
                unique_indices.append(asr_index)

        matched_words: List[Dict[str, Any]] = []
        seen_words = set()
        for asr_index in unique_indices:
            token = asr_tokens[asr_index]
            widx = int(token["word_index"])
            if widx in seen_words:
                continue
            seen_words.add(widx)
            word = generated_words[widx]
            matched_words.append(
                {
                    "text": str(word.get("text") or ""),
                    "start_ms": int(word.get("start_ms") or 0),
                    "end_ms": int(word.get("end_ms") or word.get("start_ms") or 0),
                }
            )

        token_count = int(line_obj["token_count"])
        matched_count = len(unique_indices)
        line_cov = float(matched_count) / float(max(1, token_count))
        first_ref = (
            ref_tokens[line_obj["token_start"]] if token_count > 0 else None
        )
        first_asr_index = (
            mapping[line_obj["token_start"]] if token_count > 0 else -1
        )
        first_matched = first_asr_index >= 0
        first_weight = 0
        first_asr_text = ""
        first_asr_start = None
        if first_matched and first_ref is not None:
            first_asr_tok = asr_tokens[first_asr_index]
            first_weight = _token_match_weight(
                first_ref["norm"], first_asr_tok["norm"], {}
            )
            first_asr_text = str(first_asr_tok["raw"])
            first_asr_start = int(first_asr_tok["start_ms"])

        if first_matched and first_weight >= 3:
            reliable = line_cov >= min_line_cov
        elif first_matched and first_weight > 0:
            # A fuzzy first-word match is only trusted when the rest of the
            # line lines up well too.
            reliable = line_cov >= fuzzy_min_cov
        else:
            reliable = False

        if first_matched:
            first_word_matched_lines += 1
            if first_weight >= 3:
                exact_first_word_lines += 1
        if matched_count > 0:
            token_matched_lines += 1
        if reliable:
            reliable_lines += 1

        if reliable:
            status = "matched"
            source = "matched"
        elif first_matched or matched_count > 0:
            status = "uncertain"
            source = "estimated"
        else:
            status = "unmatched"
            source = "estimated"

        if first_matched:
            confidence = line_cov * (1.0 if first_weight >= 3 else 0.7)
        else:
            confidence = 0.0

        first_text = str(first_ref["raw"]) if first_ref is not None else ""
        line_info.append(
            {
                "line_index": idx,
                "text": line_obj["text"],
                "time_ms": line_obj.get("time_ms"),
                "original_time_ms": line_obj.get("time_ms"),
                "total_tokens": token_count,
                "matched_tokens": matched_count,
                "matched": bool(matched_count),
                "reliable": reliable,
                "estimated": not reliable,
                "status": status,
                "source": source,
                "first_word_text": first_text,
                "first_word": {
                    "text": first_text,
                    "matched": bool(first_matched),
                    "match": (
                        "exact"
                        if first_matched and first_weight >= 3
                        else ("fuzzy" if first_matched and first_weight > 0 else None)
                    ),
                    "weight": int(first_weight),
                    "asr_text": first_asr_text,
                    "asr_start_ms": first_asr_start,
                },
                "match_confidence": round(max(0.0, min(1.0, confidence)), 4),
                "asr_time_ms": first_asr_start,
                "calculated_time_ms": None,
                "shifted_time_ms": None,
                "delta_candidate_ms": None,
                "residual_ms": None,
                "timing_inlier": False,
                "estimated_from": None,
                "matched_words": matched_words,
                "words": matched_words,
            }
        )

    _apply_nonrigid_times(line_info, duration_ms=duration_ms)

    total_ref_tokens = len(ref_tokens)
    total_ref_lines = len(line_info)
    coverage = float(matched_tokens) / float(max(1, total_ref_tokens))
    exact_coverage = float(exact_matched_tokens) / float(max(1, total_ref_tokens))
    reliable_ratio = float(reliable_lines) / float(max(1, total_ref_lines))
    estimated_ratio = 1.0 - reliable_ratio if total_ref_lines else 0.0
    first_word_ratio = float(first_word_matched_lines) / float(max(1, total_ref_lines))
    exact_first_ratio = float(exact_first_word_lines) / float(max(1, total_ref_lines))
    success_score = (
        0.45 * coverage
        + 0.30 * reliable_ratio
        + 0.25 * exact_first_ratio
    )

    checks = {
        "success_score": success_score
        >= float(NONRIGID_ALIGN_THRESHOLDS["min_success_score"]),
        "token_coverage": coverage
        >= float(NONRIGID_ALIGN_THRESHOLDS["min_token_coverage"]),
        "reliable_line_ratio": reliable_ratio
        >= float(NONRIGID_ALIGN_THRESHOLDS["min_reliable_line_ratio"]),
        "reliable_lines": reliable_lines
        >= int(NONRIGID_ALIGN_THRESHOLDS["min_reliable_lines"]),
    }
    approved = bool(all(checks.values()) and reliable_lines > 0)
    estimated_lines = total_ref_lines - reliable_lines
    uncertain_lines = sum(1 for line in line_info if line["status"] == "uncertain")
    unmatched_lines = sum(1 for line in line_info if line["status"] == "unmatched")

    if approved:
        reason = None
        message = (
            f"Auto-approved · per-line timing · score {success_score * 100:.0f}% · "
            f"{reliable_lines}/{total_ref_lines} reliable lines, "
            f"{estimated_lines} estimated"
        )
    elif matched_tokens == 0 or reliable_lines == 0:
        reason = "no_match"
        message = (
            "No reliable original lyric lines matched the Cohere 2.0 transcript."
        )
    else:
        reason = "low_success"
        failed = [name for name, ok in checks.items() if not ok]
        message = (
            f"Needs review: score {success_score * 100:.0f}% · "
            f"coverage {coverage * 100:.0f}% · reliable lines "
            f"{reliable_lines}/{total_ref_lines} · estimated {estimated_lines} "
            f"(failed: {', '.join(failed) or 'threshold'})"
        )

    calculated_lrc = None
    if reliable_lines > 0:
        calculated_lines = [
            {"time_ms": int(line["calculated_time_ms"]), "text": line["text"]}
            for line in line_info
            if line.get("calculated_time_ms") is not None
        ]
        calculated_lrc = format_lrc(calculated_lines)

    warnings: List[str] = []
    if not approved:
        warnings.append(message)
    if matched_tokens > 0 and coverage < 0.35:
        warnings.append(
            f"Low reference match: only {coverage * 100:.0f}% of original lyric words "
            "matched the Cohere 2.0 transcript."
        )
    if estimated_lines > 0:
        warnings.append(
            f"{estimated_lines} line(s) had a missing or low-confidence first word; "
            "their timestamps were estimated from surrounding reliable lines using "
            "LRCLIB original timing proportions when available."
        )

    metrics = {
        "asr_words": len(generated_words),
        "asr_tokens": len(asr_tokens),
        "total_ref_tokens": total_ref_tokens,
        "matched_tokens": matched_tokens,
        "exact_matched_tokens": exact_matched_tokens,
        "token_coverage": round(coverage, 4),
        "exact_token_coverage": round(exact_coverage, 4),
        "total_ref_lines": total_ref_lines,
        "matched_lines": reliable_lines,
        "token_matched_lines": token_matched_lines,
        "reliable_lines": reliable_lines,
        "estimated_lines": estimated_lines,
        "uncertain_lines": uncertain_lines,
        "unmatched_lines": unmatched_lines,
        "first_word_matched_lines": first_word_matched_lines,
        "exact_first_word_lines": exact_first_word_lines,
        "matched_line_ratio": round(reliable_ratio, 4),
        "reliable_line_ratio": round(reliable_ratio, 4),
        "estimated_line_ratio": round(estimated_ratio, 4),
        "first_word_ratio": round(first_word_ratio, 4),
        "exact_first_word_ratio": round(exact_first_ratio, 4),
        "line_success_rate": round(reliable_ratio, 4),
        "success_score": round(success_score, 4),
    }

    return {
        "mode": "nonrigid",
        "approved": approved,
        "reason": reason,
        "message": message,
        "checks": checks,
        "delta_ms": None,
        "success_score": round(success_score, 4),
        "thresholds": dict(NONRIGID_ALIGN_THRESHOLDS),
        "metrics": metrics,
        "reference": {
            "source": reference_source,
            "timed": bool(reference.get("timed")),
            "line_count": total_ref_lines,
            "text": text,
        },
        "original_lyrics": text,
        "original_lines": line_info,
        "generated_lines": generated_lines,
        "generated_lrc": generated_lrc,
        "lines": line_info,
        "calculated_lrc": calculated_lrc,
        "shifted_lrc": calculated_lrc,
        "warnings": warnings,
        "duration_ms": int(duration_ms or 0),
    }

