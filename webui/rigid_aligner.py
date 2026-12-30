"""Rigid lyric aligner inference bridge for the web UI.

Imports the user's existing rigid-lyric-aligner project helpers
(``audio_frontend.py``, ``lrc_utils.py``, ``confidence.py``) and runs the
exported ONNX vocal-activity encoder in-process with a cached session.

Protocol matches the reference implementation:
  * input is line-start timestamps + text only
  * line starts are rebased so the first line is 0
  * full-song FFT cross-correlation predicts absolute first-line placement
  * returns placement, shift, confidence and corrected entries
"""

from __future__ import annotations

import os
import sys
import threading
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple


class RigidAlignerError(Exception):
    pass


def _candidate_project_dirs() -> List[Path]:
    dirs: List[Path] = []
    env_dir = os.environ.get("GHOSTIFY_RIGID_ALIGNER_DIR")
    if env_dir:
        dirs.append(Path(env_dir).expanduser())
    dirs.append(Path.home() / "Documents" / "rigid-aligner" / "rigid-lyric-aligner")
    return dirs


class RigidAligner:
    def __init__(
        self,
        project_dir: Optional[Path] = None,
        model_path: Optional[Path] = None,
        threads: int = 8,
    ) -> None:
        self._project_dir_env = project_dir
        self._model_path_env = model_path
        self._threads = int(threads or 8)
        self._lock = threading.Lock()
        self._loaded = False
        self._project_dir: Optional[Path] = None
        self._model_path: Optional[Path] = None
        self._session = None
        self._model_mtime: Optional[int] = None
        self._np = None
        self._FRAME_SEC = None
        self._load_audio = None
        self._waveform_to_logmel = None
        self._median_filter_logmel = None
        self._normalize_mel = None
        self._build_lyric_mask = None
        self._estimate_segments_from_starts = None
        self._placement_confidence = None

    # -- setup ------------------------------------------------------------

    def _resolve_project_dir(self) -> Path:
        if self._project_dir_env is not None:
            candidates = [Path(self._project_dir_env).expanduser()]
        else:
            candidates = _candidate_project_dirs()
        for candidate in candidates:
            if (candidate / "audio_frontend.py").is_file() and (candidate / "lrc_utils.py").is_file():
                return candidate.resolve()
        raise RigidAlignerError(
            "Rigid aligner project not found. Set GHOSTIFY_RIGID_ALIGNER_DIR to the "
            "rigid-lyric-aligner directory."
        )

    def _resolve_model_path(self, project_dir: Path) -> Path:
        if self._model_path_env is not None:
            path = Path(self._model_path_env).expanduser()
            if not path.is_file():
                raise RigidAlignerError(f"Rigid aligner model not found: {path}")
            return path.resolve()
        env_model = os.environ.get("GHOSTIFY_RIGID_MODEL")
        if env_model:
            path = Path(env_model).expanduser()
            if not path.is_file():
                raise RigidAlignerError(f"Rigid aligner model not found: {path}")
            return path.resolve()
        export_dir = project_dir / "export"
        for name in ("vocal_encoder_int8.onnx", "vocal_encoder_fp32.onnx"):
            path = export_dir / name
            if path.is_file():
                return path.resolve()
        raise RigidAlignerError(
            f"No vocal_encoder_int8.onnx or vocal_encoder_fp32.onnx found in {export_dir}"
        )

    def _ensure_loaded(self) -> None:
        if self._loaded and self._session is not None and self._project_dir is not None:
            return
        try:
            import numpy as np
            import onnxruntime as ort
        except Exception as exc:  # noqa: BLE001
            raise RigidAlignerError(
                "Rigid aligner dependencies are missing (need numpy, scipy, librosa, "
                f"soundfile, onnxruntime): {exc}"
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
            from confidence import placement_confidence  # type: ignore
            from lrc_utils import estimate_segments_from_starts  # type: ignore
        except Exception as exc:  # noqa: BLE001
            raise RigidAlignerError(f"Could not import rigid aligner helpers: {exc}") from exc

        model_path = self._resolve_model_path(project_dir)
        try:
            session_options = ort.SessionOptions()
            session_options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
            session_options.intra_op_num_threads = self._threads
            session = ort.InferenceSession(
                str(model_path),
                session_options,
                providers=["CPUExecutionProvider"],
            )
        except Exception as exc:  # noqa: BLE001
            raise RigidAlignerError(f"Could not load ONNX model {model_path}: {exc}") from exc

        self._np = np
        self._FRAME_SEC = FRAME_SEC
        self._load_audio = load_audio
        self._waveform_to_logmel = waveform_to_logmel
        self._median_filter_logmel = median_filter_logmel
        self._normalize_mel = normalize_mel
        self._build_lyric_mask = build_lyric_mask
        self._estimate_segments_from_starts = estimate_segments_from_starts
        self._placement_confidence = placement_confidence
        self._project_dir = project_dir
        self._model_path = model_path
        self._session = session
        self._model_mtime = model_path.stat().st_mtime_ns
        self._loaded = True

    def _maybe_reload_model(self) -> None:
        if self._model_path is None or not self._model_path.is_file():
            return
        try:
            current_mtime = self._model_path.stat().st_mtime_ns
        except OSError:
            return
        if self._model_mtime is not None and current_mtime != self._model_mtime:
            # Promoted model at the same path: drop the cached session so the
            # next inference loads the new weights without restarting the server.
            self._session = None
            self._loaded = False
            self._ensure_loaded()

    def warmup(self) -> None:
        """Best-effort background warmup so the first button click is fast."""
        try:
            with self._lock:
                self._ensure_loaded()
                np = self._np
                if np is None:
                    return
                y = np.zeros(16000, dtype=np.float32)
                raw = self._waveform_to_logmel(y)
                raw = self._median_filter_logmel(raw, width=5)
                mel, _, _ = self._normalize_mel(raw)
                x = mel[None, None, :, :].astype(np.float32)
                self._session.run(None, {"mel": x})
        except Exception:
            # Errors are reported when the user actually clicks the button.
            pass

    # -- inference --------------------------------------------------------

    def align(
        self,
        audio_path: str | Path,
        entries: Sequence[Tuple[float, str]],
    ) -> Dict[str, Any]:
        parsed_entries = sorted(
            [(float(start), str(text or "")) for start, text in entries],
            key=lambda item: item[0],
        )
        if not parsed_entries:
            raise ValueError("No lyric lines")
        path = Path(audio_path)
        if not path.is_file():
            raise RigidAlignerError(f"Audio file not found: {path}")

        with self._lock:
            self._ensure_loaded()
            self._maybe_reload_model()

            np = self._np
            FRAME_SEC = self._FRAME_SEC
            session = self._session

            # 1. Audio front-end (must match training exactly).
            y = self._load_audio(str(path))
            raw = self._waveform_to_logmel(y)
            raw = self._median_filter_logmel(raw, width=5)
            mel, _, _ = self._normalize_mel(raw)
            T = int(mel.shape[-1])
            if T <= 0:
                raise ValueError("Audio is too short to align")

            # 2. Lyrics: rebase first line to 0, build relative mask.
            first_raw = float(parsed_entries[0][0])
            rel_entries = [(start - first_raw, text) for start, text in parsed_entries]
            segments = self._estimate_segments_from_starts(rel_entries)
            full_mask = self._build_lyric_mask(segments, T, onset_times=[])
            active = np.nonzero(full_mask > 0)[0]
            if active.size == 0:
                raise ValueError("Lyric mask has no active lines")
            rel_span = int(active[-1]) + 1
            rel_mask = full_mask[:rel_span].astype(np.float32)

            # 3. Encoder: (1, 1, 64, T) -> (1, T) activity logits.
            x = mel[None, None, :, :].astype(np.float32)
            act = session.run(None, {"mel": x})[0][0].astype(np.float32)

            # 4. Full-song placement cross-correlation.
            max_placement = max(0, T - rel_span)
            L = np.zeros(T, dtype=np.float32)
            L[:rel_span] = rel_mask
            n_fft = 1
            while n_fft < 2 * T:
                n_fft *= 2
            fa = np.fft.rfft(act, n=n_fft)
            fl = np.fft.rfft(L, n=n_fft)
            corr = np.fft.irfft(fa * np.conj(fl), n=n_fft)[: max_placement + 1]
            scores = corr / max(1.0, float((L > 0).sum()))
            if scores.size == 0:
                raise ValueError("No valid placement found")

            tau_frames = int(np.argmax(scores))
            placement_s = tau_frames * FRAME_SEC
            shift_s = placement_s - first_raw

            # 5. Confidence from score-curve ambiguity.
            n_bins = int(scores.size)
            excl = np.abs(np.arange(n_bins) - tau_frames) <= 5
            margin = float(scores[tau_frames] - np.max(scores[~excl])) if np.any(~excl) else None
            ex = np.exp(scores - scores.max())
            softmax_prob = float(ex[tau_frames] / max(float(ex.sum()), 1e-300))
            confidence = self._placement_confidence(margin, softmax_prob, n_bins)

            corrected = [
                (placement_s + (start - first_raw), text)
                for start, text in parsed_entries
            ]

            return {
                "placement_s": float(placement_s),
                "shift_s": float(shift_s),
                "shift_ms": int(round(shift_s * 1000)),
                "placement_ms": int(round(placement_s * 1000)),
                "confidence": confidence,
                "duration_s": float(T * FRAME_SEC),
                "frames": int(T),
                "model": str(self._model_path),
                "corrected": [
                    {"time_ms": int(round(start * 1000)), "text": text}
                    for start, text in corrected
                ],
            }
