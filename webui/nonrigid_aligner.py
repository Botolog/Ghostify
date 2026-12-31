"""Non-rigid lyric aligner inference bridge for the web UI.

Uses the non-rigid ONNX exports from the user's
``rigid-aligner/rigid-lyric-aligner`` project:

  * ``export/nonrigid_encoder_fp32.onnx`` (frozen rigid encoder + 25 Hz mel)
  * ``export/nonrigid_refiner_ensemble_fp32.onnx`` (logit ensemble of
    ``checkpoints/nonrigid_best/best_model.pt`` and
    ``checkpoints/nonrigid_best_b/best_model.pt``)
  * ``export/nonrigid_meta.json`` (vocab / feature config / checkpoints)

Input contract: audio + rough absolute line timestamps + line texts only.
The model predicts per-line local offsets and decodes them with dual-anchor
confidence selection (rigid first-line placement ``p0`` vs. raw rough) and
Viterbi + mode-centroid refinement with a hard monotonic-order guarantee.

This bridge runs entirely in-process with numpy + onnxruntime (no torch).
"""

from __future__ import annotations

import json
import os
import sys
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

MAX_CHARS = 72
FPS = 25.0


class NonRigidAlignerError(Exception):
    pass


def _candidate_project_dirs() -> List[Path]:
    dirs: List[Path] = []
    env_dir = os.environ.get("GHOSTIFY_RIGID_ALIGNER_DIR")
    if env_dir:
        dirs.append(Path(env_dir).expanduser())
    dirs.append(Path.home() / "Documents" / "rigid-aligner" / "rigid-lyric-aligner")
    return dirs


def encode_texts(texts: Sequence[str], vocab: Dict[str, int], max_chars: int = MAX_CHARS):
    """Character ids + mask matching nonrigid_dataset.encode_texts."""
    n = len(texts)
    ids = np.zeros((n, max_chars), dtype=np.int64)
    mask = np.zeros((n, max_chars), dtype=np.float32)
    for i, text in enumerate(texts):
        s = str(text).lower().replace("\n", " ").replace("\r", " ").replace("\t", " ")[:max_chars]
        for j, ch in enumerate(s):
            ids[i, j] = vocab.get(ch, 1)
            mask[i, j] = 1.0
        if mask[i].sum() == 0:
            mask[i, 0] = 1.0
    return ids, mask


def build_line_numeric(
    r_rel: np.ndarray,
    texts: Sequence[str],
    centers: np.ndarray,
    duration: float,
    extended: bool = False,
) -> np.ndarray:
    """Rough/text-only per-line numeric features (matching nonrigid_dataset)."""
    r_rel = np.asarray(r_rel, dtype=np.float32)
    centers = np.asarray(centers, dtype=np.float32)
    n = len(texts)
    rough_gap_prev = np.zeros(n, dtype=np.float32)
    rough_gap_next = np.zeros(n, dtype=np.float32)
    if n > 1:
        rough_gap_prev[1:] = np.maximum(0.0, r_rel[1:] - r_rel[:-1])
        rough_gap_next[:-1] = np.maximum(0.0, r_rel[1:] - r_rel[:-1])
    words = np.array([max(1, len(str(x).split())) for x in texts], dtype=np.float32)
    chars = np.array([len(str(x)) for x in texts], dtype=np.float32)
    idx = np.arange(n, dtype=np.float32)
    est_dur = np.clip(0.75 + 0.35 * words, 0.75, 10.0)
    num = np.stack(
        [
            np.clip(r_rel / 20.0, -4, 4),
            np.clip(rough_gap_prev / 5.0, -4, 4),
            np.clip(rough_gap_next / 5.0, -4, 4),
            np.clip(words / 10.0, 0, 5),
            np.clip(chars / 50.0, 0, 6),
            idx / max(1.0, n - 1.0),
            np.full(n, n / 100.0, dtype=np.float32),
            np.clip(r_rel / duration, -2, 3),
            np.clip(est_dur / 5.0, 0, 3),
            np.clip(centers / duration, -2, 3),
            np.full(n, min(3.0, duration / 300.0), dtype=np.float32),
            (idx == 0).astype(np.float32),
            (idx == n - 1).astype(np.float32),
            np.clip((rough_gap_prev - np.concatenate([[est_dur[0]], est_dur[:-1]])) / 5.0, -2, 4),
            np.clip((rough_gap_prev - rough_gap_next) / 10.0, -3, 3),
        ],
        axis=1,
    ).astype(np.float32)
    if extended:
        pos_gaps = rough_gap_prev[rough_gap_prev > 0]
        med_gap = float(np.median(pos_gaps)) if pos_gaps.size else 3.0
        med_gap = max(med_gap, 0.5)
        est_dur_prev = np.concatenate([[est_dur[0]], est_dur[:-1]])
        extra = np.stack(
            [
                np.clip((rough_gap_next - est_dur) / 5.0, -2, 4),
                np.clip((rough_gap_prev - med_gap) / med_gap, -3, 3),
                np.clip((rough_gap_next - med_gap) / med_gap, -3, 3),
                np.clip(rough_gap_prev / np.maximum(est_dur_prev, 0.5), 0, 6) / 3.0,
                np.clip(rough_gap_next / np.maximum(est_dur, 0.5), 0, 6) / 3.0,
            ],
            axis=1,
        ).astype(np.float32)
        num = np.concatenate([num, extra], axis=1)
    return num


class NonRigidAligner:
    def __init__(
        self,
        project_dir: Optional[Path] = None,
        encoder_path: Optional[Path] = None,
        refiner_path: Optional[Path] = None,
        meta_path: Optional[Path] = None,
        threads: int = 8,
    ) -> None:
        self._project_dir_env = project_dir
        self._encoder_path_env = encoder_path
        self._refiner_path_env = refiner_path
        self._meta_path_env = meta_path
        self._threads = int(threads or 8)
        self._lock = threading.Lock()
        self._loaded = False
        self._project_dir: Optional[Path] = None
        self._encoder_path: Optional[Path] = None
        self._refiner_path: Optional[Path] = None
        self._meta_path: Optional[Path] = None
        self._encoder_session = None
        self._refiner_session = None
        self._meta: Dict[str, Any] = {}
        self._mtimes: Tuple[int, int, int] = (-1, -1, -1)
        self._vocab: Dict[str, int] = {}
        self._window_sec = 25.0
        self._half_w = 625
        self._offs_sec = np.arange(-self._half_w, self._half_w + 1, dtype=np.float32) / FPS
        self._np = None
        self._FRAME_SEC = 0.02
        self._load_audio = None
        self._waveform_to_logmel = None
        self._median_filter_logmel = None
        self._normalize_mel = None
        self._build_lyric_mask = None
        self._estimate_segments_from_starts = None
        self._local_viterbi = None

    # -- setup ------------------------------------------------------------

    def _resolve_project_dir(self) -> Path:
        if self._project_dir_env is not None:
            candidates = [Path(self._project_dir_env).expanduser()]
        else:
            candidates = _candidate_project_dirs()
        for candidate in candidates:
            if (candidate / "audio_frontend.py").is_file() and (candidate / "lrc_utils.py").is_file():
                return candidate.resolve()
        raise NonRigidAlignerError(
            "Rigid aligner project not found. Set GHOSTIFY_RIGID_ALIGNER_DIR to the "
            "rigid-lyric-aligner directory."
        )

    def _resolve_artifacts(self, project_dir: Path) -> Tuple[Path, Path, Path]:
        export_dir = project_dir / "export"
        if self._encoder_path_env is not None:
            enc = Path(self._encoder_path_env).expanduser()
        else:
            enc_env = os.environ.get("GHOSTIFY_NONRIGID_ENCODER")
            enc = Path(enc_env).expanduser() if enc_env else export_dir / "nonrigid_encoder_fp32.onnx"
        if self._refiner_path_env is not None:
            ref = Path(self._refiner_path_env).expanduser()
        else:
            ref_env = os.environ.get("GHOSTIFY_NONRIGID_REFINER") or os.environ.get("GHOSTIFY_NONRIGID_MODEL")
            if ref_env:
                ref = Path(ref_env).expanduser()
            else:
                ref = export_dir / "nonrigid_refiner_ensemble_fp32.onnx"
                if not ref.is_file() and (export_dir / "nonrigid_refiner_fp32.onnx").is_file():
                    ref = export_dir / "nonrigid_refiner_fp32.onnx"
        if self._meta_path_env is not None:
            meta = Path(self._meta_path_env).expanduser()
        else:
            meta_env = os.environ.get("GHOSTIFY_NONRIGID_META")
            meta = Path(meta_env).expanduser() if meta_env else export_dir / "nonrigid_meta.json"
        for label, path in (
            ("Non-rigid encoder ONNX", enc),
            ("Non-rigid refiner ONNX", ref),
            ("Non-rigid meta JSON", meta),
        ):
            if not path.is_file():
                raise NonRigidAlignerError(f"{label} not found: {path}")
        return enc.resolve(), ref.resolve(), meta.resolve()

    def _ensure_loaded(self) -> None:
        if self._loaded and self._encoder_session is not None and self._refiner_session is not None:
            return
        try:
            import onnxruntime as ort
        except Exception as exc:  # noqa: BLE001
            raise NonRigidAlignerError(
                f"Non-rigid aligner dependencies are missing (need numpy, scipy, librosa, soundfile, onnxruntime): {exc}"
            ) from exc

        project_dir = self._resolve_project_dir()
        project_str = str(project_dir)
        if project_str not in sys.path:
            sys.path.insert(0, project_str)

        try:
            from audio_frontend import (  # type: ignore
                FRAME_SEC,
                build_lyric_mask,
                load_audio,
                median_filter_logmel,
                normalize_mel,
                waveform_to_logmel,
            )
            from lrc_utils import estimate_segments_from_starts  # type: ignore
            from nonrigid_decode import local_viterbi  # type: ignore
        except Exception as exc:  # noqa: BLE001
            raise NonRigidAlignerError(f"Could not import non-rigid aligner helpers: {exc}") from exc

        encoder_path, refiner_path, meta_path = self._resolve_artifacts(project_dir)
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            if not isinstance(meta, dict) or not isinstance(meta.get("vocab"), dict):
                raise ValueError("missing vocab")
        except Exception as exc:  # noqa: BLE001
            raise NonRigidAlignerError(f"Could not read non-rigid metadata {meta_path}: {exc}") from exc

        try:
            session_options = ort.SessionOptions()
            session_options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
            session_options.intra_op_num_threads = self._threads
            encoder_session = ort.InferenceSession(
                str(encoder_path), session_options, providers=["CPUExecutionProvider"]
            )
            refiner_session = ort.InferenceSession(
                str(refiner_path), session_options, providers=["CPUExecutionProvider"]
            )
        except Exception as exc:  # noqa: BLE001
            raise NonRigidAlignerError(f"Could not load non-rigid ONNX models: {exc}") from exc

        self._np = np
        self._FRAME_SEC = FRAME_SEC
        self._load_audio = load_audio
        self._waveform_to_logmel = waveform_to_logmel
        self._median_filter_logmel = median_filter_logmel
        self._normalize_mel = normalize_mel
        self._build_lyric_mask = build_lyric_mask
        self._estimate_segments_from_starts = estimate_segments_from_starts
        self._local_viterbi = local_viterbi
        self._project_dir = project_dir
        self._encoder_path = encoder_path
        self._refiner_path = refiner_path
        self._meta_path = meta_path
        self._meta = meta
        self._vocab = {str(k): int(v) for k, v in meta["vocab"].items()}
        self._window_sec = float(meta.get("window_sec", 25.0))
        self._half_w = int(round(self._window_sec * FPS))
        self._offs_sec = np.arange(-self._half_w, self._half_w + 1, dtype=np.float32) / FPS
        self._encoder_session = encoder_session
        self._refiner_session = refiner_session
        self._mtimes = self._artifact_mtimes()
        self._loaded = True

    def _artifact_mtimes(self) -> Tuple[int, int, int]:
        values: List[int] = []
        for path in (self._encoder_path, self._refiner_path, self._meta_path):
            try:
                values.append(int(path.stat().st_mtime_ns) if path is not None else 0)
            except OSError:
                values.append(0)
        return tuple(values)  # type: ignore[return-value]

    def _maybe_reload_model(self) -> None:
        if self._encoder_path is None or self._refiner_path is None or self._meta_path is None:
            return
        try:
            current = self._artifact_mtimes()
        except OSError:
            return
        if self._mtimes != (-1, -1, -1) and current != self._mtimes:
            # Re-exported models at the same paths: drop sessions and reload lazily.
            self._encoder_session = None
            self._refiner_session = None
            self._loaded = False
            self._ensure_loaded()

    def model_info(self) -> Dict[str, Any]:
        with self._lock:
            self._ensure_loaded()
            self._maybe_reload_model()
            ensemble = self._meta.get("ensemble_checkpoints") or []
            if not ensemble:
                ensemble = [
                    p for p in (
                        self._meta.get("refiner_checkpoint"),
                        self._meta.get("refiner_checkpoint_b"),
                    ) if p
                ]
            return {
                "encoder": str(self._encoder_path),
                "refiner": str(self._refiner_path),
                "meta": str(self._meta_path),
                "checkpoints": list(ensemble),
                "ensemble_size": int(self._meta.get("ensemble_size") or max(1, len(ensemble))),
                "ensemble": bool(self._meta.get("ensemble", len(ensemble) > 1)),
                "window_sec": self._window_sec,
                "audio_dim": int(self._meta.get("audio_dim", 168)),
            }

    # -- inference --------------------------------------------------------

    def _rigid_first_line_placement(self, act: np.ndarray, entries: Sequence[Tuple[float, str]]) -> Optional[float]:
        np_mod = self._np
        assert np_mod is not None
        T = int(len(act))
        if T <= 0:
            return None
        entries_sorted = sorted([(float(s), str(t)) for s, t in entries], key=lambda item: item[0])
        first = float(entries_sorted[0][0])
        rel = [(float(s) - first, str(t)) for s, t in entries_sorted]
        segs = self._estimate_segments_from_starts(rel)
        full_mask = self._build_lyric_mask(segs, T, onset_times=[])
        active = np_mod.nonzero(full_mask > 0)[0]
        if active.size == 0:
            return None
        span = min(int(active[-1]) + 1, T)
        max_placement = max(0, T - span)
        L = np_mod.zeros(T, dtype=np_mod.float32)
        L[:span] = full_mask[:span].astype(np_mod.float32)
        n_fft = 1
        while n_fft < 2 * T:
            n_fft *= 2
        fa = np_mod.fft.rfft(np.asarray(act, dtype=np_mod.float32), n=n_fft)
        fl = np_mod.fft.rfft(L, n=n_fft)
        corr = np_mod.fft.irfft(fa * np_mod.conj(fl), n=n_fft)[: max_placement + 1]
        scores = corr / max(1.0, float((L > 0).sum()))
        if scores.size == 0:
            return None
        return float(int(np_mod.argmax(scores)) * self._FRAME_SEC)

    def align(
        self,
        audio_path: str | Path,
        entries: Sequence[Tuple[float, str]],
    ) -> Dict[str, Any]:
        parsed_entries = sorted(
            [(float(start), str(text or "")) for start, text in entries],
            key=lambda item: item[0],
        )
        parsed_entries = [(start, text) for start, text in parsed_entries if text.strip()]
        if not parsed_entries:
            raise ValueError("No lyric lines")
        path = Path(audio_path)
        if not path.is_file():
            raise NonRigidAlignerError(f"Audio file not found: {path}")

        with self._lock:
            self._ensure_loaded()
            self._maybe_reload_model()

            np_mod = self._np
            assert np_mod is not None
            t0 = time.perf_counter()

            # 1. Audio front-end matching training/inference exactly.
            try:
                y = self._load_audio(str(path))
                logmel = self._median_filter_logmel(self._waveform_to_logmel(y), width=5)
                mel_norm, _, _ = self._normalize_mel(logmel)
            except Exception as exc:  # noqa: BLE001
                raise NonRigidAlignerError(f"Could not load/preprocess audio: {exc}") from exc
            if mel_norm is None or mel_norm.size == 0:
                raise ValueError("Audio is too short to align")

            # 2. Frozen encoder -> 25 Hz features, 50 Hz activity, 25 Hz mel.
            mel_in = np_mod.asarray(mel_norm, dtype=np_mod.float32)[None, None]
            enc_out = self._encoder_session.run(None, {"mel": mel_in})
            if len(enc_out) < 2:
                raise NonRigidAlignerError("Non-rigid encoder ONNX returned unexpected outputs")
            feats = np_mod.asarray(enc_out[0], dtype=np_mod.float32)
            act = np_mod.asarray(enc_out[1], dtype=np_mod.float32).reshape(-1)
            mel25 = np_mod.asarray(enc_out[2], dtype=np_mod.float32) if len(enc_out) > 2 else None
            audio_dim = int(self._meta.get("audio_dim", 168))
            if audio_dim == 232:
                if mel25 is None:
                    raise NonRigidAlignerError("Non-rigid encoder ONNX must output mel25 for 232-d refiner")
                t_min = min(int(feats.shape[0]), int(mel25.shape[0]))
                feats = np_mod.concatenate([feats[:t_min], mel25[:t_min]], axis=1).astype(np_mod.float32)
            T25 = int(feats.shape[0])
            if T25 <= 0:
                raise ValueError("Audio is too short to align")
            duration = max(0.5, T25 / FPS)

            # 3. Rigid first-line placement p0 + dual anchors.
            entries_sorted = sorted(
                [(float(s), str(t)) for s, t in parsed_entries], key=lambda item: item[0]
            )
            p0 = self._rigid_first_line_placement(act, entries_sorted)
            first_rough = entries_sorted[0][0]
            if p0 is None:
                p0 = first_rough
            r_rel = np_mod.array([s - first_rough for s, _ in entries_sorted], dtype=np_mod.float32)
            r_rel = np_mod.maximum.accumulate(np_mod.maximum(0.0, r_rel))
            texts = [t for _, t in entries_sorted]
            max_chars = int(self._meta.get("max_chars", MAX_CHARS))
            line_ids, line_mask = encode_texts(texts, self._vocab, max_chars=max_chars)
            extended = bool(self._meta.get("extended_features", False))

            anchors: List[Tuple[str, np.ndarray, np.ndarray]] = []
            for name, anchor in (("p0", float(p0)), ("rough", float(first_rough))):
                centers = (anchor + r_rel).astype(np_mod.float32)
                num = build_line_numeric(r_rel, texts, centers, duration, extended=extended).astype(np_mod.float32)
                anchors.append((name, centers, num))
            (na, ca, numa), (nb, cb, numb) = anchors
            inputs = {
                "audio_feats": feats.astype(np_mod.float32),
                "line_ids": line_ids.astype(np_mod.int64),
                "line_mask": line_mask.astype(np_mod.float32),
                "line_num_a": numa,
                "centers_a": ca,
                "line_num_b": numb,
                "centers_b": cb,
            }
            ref_out = self._refiner_session.run(None, inputs)
            if len(ref_out) < 2:
                raise NonRigidAlignerError("Non-rigid refiner ONNX returned unexpected outputs")
            la, lb = np_mod.asarray(ref_out[0]), np_mod.asarray(ref_out[1])

            results: Dict[str, Tuple[np.ndarray, float]] = {}
            for name, logits, centers in ((na, la, ca), (nb, lb, cb)):
                z = logits - logits.max(axis=1, keepdims=True)
                p = np_mod.exp(z)
                p /= p.sum(axis=1, keepdims=True)
                conf = float(p.max(axis=1).mean())
                pred = self._local_viterbi(
                    logits,
                    centers,
                    r_rel,
                    self._offs_sec,
                    topk=16,
                    alpha=0.25,
                    tau_gap=0.3,
                    min_gap_sec=0.02,
                    refine=True,
                    refine_radius=4,
                )
                pred = np_mod.clip(pred, 0.0, duration)
                results[name] = (pred, conf)
            choice = na if results[na][1] >= results[nb][1] else nb
            pred, conf = results[choice]

            # Convert to line-level result (seconds -> ms) with original rough times.
            lines: List[Dict[str, Any]] = []
            for idx, ((rough_s, text), pred_s) in enumerate(zip(entries_sorted, pred)):
                time_ms = int(round(float(pred_s) * 1000.0))
                original_ms = int(round(float(rough_s) * 1000.0))
                lines.append(
                    {
                        "line_index": idx,
                        "time_ms": max(0, time_ms),
                        "text": text,
                        "original_time_ms": original_ms,
                        "shift_ms": max(0, time_ms) - original_ms,
                    }
                )
            # Enforce non-decreasing/order on integer ms too (25 Hz bins -> 40 ms).
            for idx in range(1, len(lines)):
                if lines[idx]["time_ms"] < lines[idx - 1]["time_ms"]:
                    lines[idx]["time_ms"] = lines[idx - 1]["time_ms"]

            elapsed_ms = (time.perf_counter() - t0) * 1000.0
            ensemble_checkpoints = self._meta.get("ensemble_checkpoints") or [
                p for p in (
                    self._meta.get("refiner_checkpoint"),
                    self._meta.get("refiner_checkpoint_b"),
                ) if p
            ]
            score_100 = round(float(conf) * 100.0, 2)
            level = "high" if score_100 >= 70.0 else ("medium" if score_100 >= 45.0 else "low")
            return {
                "mode": "nonrigid",
                "audio_path": str(path),
                "model": str(self._refiner_path),
                "encoder_model": str(self._encoder_path),
                "meta_path": str(self._meta_path),
                "checkpoints": list(ensemble_checkpoints),
                "ensemble_size": int(self._meta.get("ensemble_size") or max(1, len(ensemble_checkpoints))),
                "ensemble": bool(self._meta.get("ensemble", len(ensemble_checkpoints) > 1)),
                "anchor": choice,
                "placement_s": float(p0),
                "placement_ms": int(round(float(p0) * 1000.0)),
                "rough_first_s": float(first_rough),
                "duration_s": float(duration),
                "elapsed_ms": round(elapsed_ms, 2),
                "confidence": {
                    "score": score_100,
                    "raw_score": float(conf),
                    "level": level,
                    "anchor": choice,
                    "conf_p0": float(results["p0"][1]),
                    "conf_rough": float(results["rough"][1]),
                    "p0_s": float(p0),
                    "rough_first_s": float(first_rough),
                    "duration_s": float(duration),
                    "method": "mean max posterior over lines; higher-confidence anchor (p0 vs rough)",
                },
                "lines": lines,
                "corrected": [
                    {"time_ms": line["time_ms"], "text": line["text"]} for line in lines
                ],
            }
