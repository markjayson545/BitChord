"""Stem separation pipeline (SCNet Q8 ONNX default, optional Demucs) + 4-ch muxing."""

from __future__ import annotations

import hashlib
import logging
import os
import queue
import shutil
import struct
import subprocess
import tempfile
import threading
import time
import wave
from pathlib import Path
from typing import Callable

import httpx
import numpy as np

logger = logging.getLogger("karaoke.separator")

# Matches shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/karaoke/StemSeparator.kt
SAMPLE_RATE = 44_100
SEGMENT_SAMPLES = 343_980
PADDED_SAMPLES = 345_088
FFT_SIZE = 4096
HOP_SIZE = 1024
BINS = FFT_SIZE // 2 + 1  # 2049
FRAMES = PADDED_SAMPLES // HOP_SIZE + 1  # 338
OVERLAP_SAMPLES = 44_100  # 1.0 s overlap crossfade between segments
STEP_SAMPLES = SEGMENT_SAMPLES - OVERLAP_SAMPLES
VOCALS_STEM_INDEX = 3  # drums=0, bass=1, other=2, vocals=3

# Sequential CMAF HLS streaming constants (aligned to exact SCNet window & 44.1 kHz FLAC samples):
# 264_600 / 44_100 = 6.000 s exact at 44_100 Hz (time_base = 1/44100, zero priming/overlap).
# 264_600 + 2 * 39_690 = 343_980 = SEGMENT_SAMPLES.
HLS_SEG_SAMPLES = 264_600
HLS_PAD_SAMPLES = 39_690
HLS_SEG_SECONDS = HLS_SEG_SAMPLES / SAMPLE_RATE  # 6.0

# Pre-computed inverse overlap-add weight for iSTFT (avoids rebuilding on every segment).
def _build_istft_inv_weight() -> np.ndarray:
    weight = np.zeros(PADDED_SAMPLES + FFT_SIZE, dtype=np.float32)
    for f in range(FRAMES):
        start = f * HOP_SIZE
        weight[start : start + FFT_SIZE] += 1.0
    return (1.0 / np.maximum(weight, 1.0)).astype(np.float32)


_ISTFT_INV_WEIGHT = _build_istft_inv_weight()

MODEL_FILENAME = "stems_scnet_q8.onnx"
MODEL_URL = "https://github.com/TeamBitChord/BitChord/releases/latest/download/model_stems_scnet_q8.onnx"
MODEL_BYTES = 26_844_182
MODEL_SHA256 = "2b7ea1b451dc18a4c51d25ffbd4e4b3d4570bd9a1798425ba421f05b29abede5"


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def ensure_scnet_model(models_dir: Path) -> Path:
    """Ensure stems_scnet_q8.onnx exists with expected size & SHA-256."""
    models_dir.mkdir(parents=True, exist_ok=True)
    target = models_dir / MODEL_FILENAME
    if target.is_file() and target.stat().st_size == MODEL_BYTES:
        actual = _sha256_file(target)
        if actual == MODEL_SHA256:
            logger.info("[MODEL]     Verified %s (%.1f MB)", MODEL_FILENAME, MODEL_BYTES / (1024 * 1024))
            return target
        logger.warning("[MODEL]     %s SHA-256 mismatch; re-downloading", MODEL_FILENAME)

    part = target.with_name(f"{MODEL_FILENAME}.part")
    logger.info("[MODEL]     Downloading %s -> %s", MODEL_FILENAME, target)
    digest = hashlib.sha256()
    downloaded = 0
    with httpx.stream("GET", MODEL_URL, follow_redirects=True, timeout=180.0) as resp:
        resp.raise_for_status()
        with part.open("wb") as out:
            for chunk in resp.iter_bytes(chunk_size=256 * 1024):
                out.write(chunk)
                digest.update(chunk)
                downloaded += len(chunk)

    actual_hash = digest.hexdigest()
    if downloaded != MODEL_BYTES or actual_hash != MODEL_SHA256:
        part.unlink(missing_ok=True)
        raise RuntimeError(
            f"Downloaded {MODEL_FILENAME} failed verification: "
            f"bytes={downloaded} (expected {MODEL_BYTES}), sha256={actual_hash} (expected {MODEL_SHA256})"
        )
    os.replace(part, target)
    logger.info("[MODEL]     Downloaded %s (%.1f MB)", MODEL_FILENAME, downloaded / (1024 * 1024))
    return target


def stft_segment(segment: np.ndarray) -> tuple[np.ndarray, float, float]:
    """
    Forward rectangular-window normalized STFT matching StemSeparator.kt.
    segment: float32 array shape (2, seg_len), 1 <= seg_len <= SEGMENT_SAMPLES.
    Returns (norm_tensor shape (1, 4, BINS, FRAMES), mean, std).
    """
    half = FFT_SIZE // 2
    padded = np.zeros((2, PADDED_SAMPLES), dtype=np.float32)
    seg_len = segment.shape[1]
    padded[:, :seg_len] = segment
    # Reflect-pad by FFT // 2 on both sides (matches StemSeparator.kt spectrumOf).
    reflected = np.pad(padded, ((0, 0), (half, half)), mode="reflect")

    # Strided view: (2, FRAMES, FFT_SIZE)
    stride_ch, stride_s = reflected.strides
    windows = np.lib.stride_tricks.as_strided(
        reflected,
        shape=(2, FRAMES, FFT_SIZE),
        strides=(stride_ch, HOP_SIZE * stride_s, stride_s),
    )
    norm = np.float32(1.0 / np.sqrt(FFT_SIZE))
    spec = np.fft.rfft(windows, n=FFT_SIZE, axis=-1).astype(np.complex64) * norm
    # (2, FRAMES, BINS) -> (2, BINS, FRAMES)
    spec = np.transpose(spec, (0, 2, 1))

    packed = np.empty((4, BINS, FRAMES), dtype=np.float32)
    packed[0] = spec[0].real
    packed[1] = spec[0].imag
    packed[2] = spec[1].real
    packed[3] = spec[1].imag

    mean = float(np.mean(packed, dtype=np.float64))
    std = float(np.std(packed, ddof=1, dtype=np.float64))
    scale = np.float32(1.0 / (1e-5 + std))
    normalized = ((packed - np.float32(mean)) * scale)[np.newaxis, :, :, :]
    return normalized, mean, std


def istft_segment(spec_4ch: np.ndarray, seg_len: int) -> np.ndarray:
    """
    Inverse rectangular-window normalized STFT matching stft_segment.
    spec_4ch: float32 array shape (4, BINS, FRAMES) [L.re, L.im, R.re, R.im].
    Returns float32 array shape (2, seg_len).
    """
    half = FFT_SIZE // 2
    out_len = PADDED_SAMPLES + FFT_SIZE
    norm = np.float32(np.sqrt(FFT_SIZE))

    # Build complex spectra: (2, FRAMES, BINS)
    complex_spec = np.empty((2, BINS, FRAMES), dtype=np.complex64)
    complex_spec[0] = spec_4ch[0] + 1j * spec_4ch[1]
    complex_spec[1] = spec_4ch[2] + 1j * spec_4ch[3]
    complex_spec = np.transpose(complex_spec, (0, 2, 1))

    frames = np.fft.irfft(complex_spec, n=FFT_SIZE, axis=-1).astype(np.float32) * norm

    # 4-phase vectorized overlap-add (FFT_SIZE / HOP_SIZE == 4 -> non-overlapping within each phase).
    stride_frames = FFT_SIZE // HOP_SIZE
    audio = np.zeros((2, out_len), dtype=np.float32)
    for phase in range(stride_frames):
        chunk = frames[:, phase::stride_frames, :]
        offset = phase * HOP_SIZE
        audio[:, offset : offset + chunk.shape[1] * FFT_SIZE] += chunk.reshape(2, -1)

    audio *= _ISTFT_INV_WEIGHT
    return audio[:, half : half + seg_len]


def decode_to_pcm_f32(input_path: Path) -> np.ndarray:
    """Decode any audio file via ffmpeg into stereo 44.1 kHz float32 shape (2, N)."""
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-y",
        "-i",
        str(input_path),
        "-ar",
        str(SAMPLE_RATE),
        "-ac",
        "2",
        "-f",
        "f32le",
        "-",
    ]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg decode failed: {proc.stderr.decode('utf-8', errors='replace').strip()}")
    if not proc.stdout:
        raise RuntimeError("Decoded audio is empty")
    raw = np.frombuffer(proc.stdout, dtype=np.float32)
    frames = raw.size // 2
    if frames <= 0:
        raise RuntimeError("Decoded audio contains zero frames")
    return raw[: frames * 2].reshape(frames, 2).T.copy()


def write_stereo_wav(path: Path, stereo: np.ndarray) -> None:
    """Write float32 stereo (2, N) in [-1, 1] as 16-bit PCM WAV."""
    interleaved = np.clip(stereo.T, -1.0, 1.0)
    pcm16 = (interleaved * 32767.0).round().astype(np.int16)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(2)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm16.tobytes())


def mux_4ch(instrumental_wav: Path, vocals_wav: Path, output_part: Path, audio_format: str) -> None:
    """Mux instrumental (Ch 0-1) and vocals (Ch 2-3) into a 4-channel Opus or FLAC file."""
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-y",
        "-i",
        str(instrumental_wav),
        "-i",
        str(vocals_wav),
        "-filter_complex",
        "[0:a][1:a]amerge=inputs=2,channelmap=0|1|2|3:quad[aout]",
        "-map",
        "[aout]",
    ]
    if audio_format == "flac":
        cmd.extend(["-c:a", "flac", "-f", "flac"])
    else:
        cmd.extend(["-c:a", "libopus", "-b:a", "256k", "-compression_level", "5", "-mapping_family", "1", "-f", "ogg"])
    cmd.append(str(output_part))

    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if proc.returncode != 0:
        output_part.unlink(missing_ok=True)
        raise RuntimeError(f"ffmpeg 4-ch mux failed: {proc.stderr.decode('utf-8', errors='replace').strip()}")


def _interleave_quad_s16le(instrumental: np.ndarray, vocals: np.ndarray) -> bytes:
    """Interleave stereo float32 instrumental (Ch 0-1) and vocals (Ch 2-3) as s16le quad PCM."""
    n = instrumental.shape[1]
    quad = np.empty((n, 4), dtype=np.float32)
    quad[:, 0] = instrumental[0]
    quad[:, 1] = instrumental[1]
    quad[:, 2] = vocals[0]
    quad[:, 3] = vocals[1]
    np.clip(quad, -1.0, 1.0, out=quad)
    return (quad * 32767.0).round().astype("<i2").tobytes()


def mux_full_from_arrays(instrumental: np.ndarray, vocals: np.ndarray, output_part: Path, audio_format: str) -> None:
    """Mux accumulated full-track stereo float32 arrays via stdin pipe (zero temp WAV I/O)."""
    pcm16 = _interleave_quad_s16le(instrumental, vocals)
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-y",
        "-f",
        "s16le",
        "-ar",
        str(SAMPLE_RATE),
        "-ac",
        "4",
        "-i",
        "pipe:0",
        "-filter_complex",
        "[0:a]channelmap=0|1|2|3:quad[aout]",
        "-map",
        "[aout]",
    ]
    if audio_format == "flac":
        cmd.extend(["-c:a", "flac", "-f", "flac"])
    else:
        cmd.extend(["-c:a", "libopus", "-b:a", "256k", "-compression_level", "5", "-mapping_family", "1", "-f", "ogg"])
    cmd.append(str(output_part))

    proc = subprocess.run(cmd, input=pcm16, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if proc.returncode != 0:
        output_part.unlink(missing_ok=True)
        raise RuntimeError(f"ffmpeg 4-ch pipe mux failed: {proc.stderr.decode('utf-8', errors='replace').strip()}")


def _patch_fmp4_segment(m4s: bytes, base_decode_time: int, seq_num: int) -> bytes:
    """Patch mfhd sequence_number and tfdt baseMediaDecodeTime for an independent CMAF segment."""
    buf = bytearray(m4s)
    mfhd = buf.find(b"mfhd")
    if mfhd != -1 and mfhd + 12 <= len(buf):
        struct.pack_into(">I", buf, mfhd + 8, seq_num)

    pos = 0
    first_val: int | None = None
    while True:
        idx = buf.find(b"tfdt", pos)
        if idx == -1 or idx + 12 > len(buf):
            break
        version = buf[idx + 4]
        if version == 1 and idx + 16 <= len(buf):
            orig = struct.unpack_from(">Q", buf, idx + 8)[0]
            if first_val is None:
                first_val = orig
            struct.pack_into(">Q", buf, idx + 8, base_decode_time + (orig - first_val))
            pos = idx + 16
        else:
            orig = struct.unpack_from(">I", buf, idx + 8)[0]
            if first_val is None:
                first_val = orig
            struct.pack_into(">I", buf, idx + 8, base_decode_time + (orig - first_val))
            pos = idx + 12
    return bytes(buf)


def encode_fmp4_segment(
    instrumental: np.ndarray,
    vocals: np.ndarray,
    seg_index: int,
    start_sample: int,
) -> tuple[bytes, bytes]:
    """Encode a lossless 16-bit 4-ch quad FLAC CMAF fMP4 init + patched media segment in memory."""
    pcm16 = _interleave_quad_s16le(instrumental, vocals)
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-f",
        "s16le",
        "-ar",
        str(SAMPLE_RATE),
        "-ac",
        "4",
        "-i",
        "pipe:0",
        "-filter_complex",
        "[0:a]channelmap=0|1|2|3:quad[aout]",
        "-map",
        "[aout]",
        "-c:a",
        "flac",
        "-compression_level",
        "0",
        "-movflags",
        "frag_keyframe+empty_moov+default_base_moof+frag_custom",
        "-frag_duration",
        str(int(HLS_SEG_SECONDS * 1_000_000)),
        "-f",
        "mp4",
        "pipe:1",
    ]
    proc = subprocess.run(cmd, input=pcm16, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg fMP4 segment encode failed: {proc.stderr.decode('utf-8', errors='replace').strip()}")
    data = proc.stdout
    moof_idx = data.find(b"moof")
    if moof_idx < 4:
        raise RuntimeError("Encoded fMP4 segment missing moof box")
    moof_pos = moof_idx - 4
    init_bytes = data[:moof_pos]
    # FLAC in fMP4 uses time_base = 1 / SAMPLE_RATE (44100 Hz), zero priming/overlap.
    base_decode_time = int(start_sample)
    m4s_bytes = _patch_fmp4_segment(data[moof_pos:], base_decode_time, seg_index + 1)
    return init_bytes, m4s_bytes


def probe_duration_ms(audio_path: Path) -> int:
    """Return duration of audio_path in milliseconds via ffprobe (0 on failure)."""
    cmd = [
        "ffprobe",
        "-v",
        "error",
        "-show_entries",
        "format=duration",
        "-of",
        "default=noprint_wrappers=1:nokey=1",
        str(audio_path),
    ]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if proc.returncode != 0:
        return 0
    try:
        return int(round(float(proc.stdout.decode("utf-8").strip()) * 1000.0))
    except ValueError:
        return 0


def _dequantize_lstm_weight(w_q: np.ndarray, scale: np.ndarray, zero_point: np.ndarray) -> np.ndarray:
    """Dequantize com.microsoft.DynamicQuantizeLSTM W/R [dir, in, 4h] -> standard ONNX LSTM [dir, 4h, in]."""
    sc = np.asarray(scale, dtype=np.float32)
    zp = np.asarray(zero_point, dtype=np.float32)
    if sc.ndim == 1 and sc.size == w_q.shape[0]:
        sc = sc[:, None, None]
    elif sc.ndim == 2 and sc.shape == (w_q.shape[0], w_q.shape[2]):
        sc = sc[:, None, :]
    else:
        sc = sc.reshape(())
    if zp.ndim == 1 and zp.size == w_q.shape[0]:
        zp = zp[:, None, None]
    elif zp.ndim == 2 and zp.shape == (w_q.shape[0], w_q.shape[2]):
        zp = zp[:, None, :]
    else:
        zp = zp.reshape(())
    w_fp32 = (w_q.astype(np.float32) - zp) * sc
    return np.ascontiguousarray(np.transpose(w_fp32, (0, 2, 1)), dtype=np.float32)


def _compute_snr_db(ref: np.ndarray, cand: np.ndarray) -> float:
    noise = ref.astype(np.float64) - cand.astype(np.float64)
    sig_pow = float(np.mean(np.square(ref.astype(np.float64))))
    noise_pow = float(np.mean(np.square(noise)))
    if noise_pow <= 0.0:
        return 120.0
    if sig_pow <= 0.0:
        return 0.0
    return float(10.0 * np.log10(sig_pow / noise_pow))


def build_cuda_lstm_model(src_path: Path, dst_path: Path) -> tuple[Path, int]:
    """
    Replace all com.microsoft.DynamicQuantizeLSTM nodes with standard FP32 ONNX LSTM nodes
    so 100% of the graph executes on CUDA without CPU<->GPU Memcpy round-trips.
    Returns (dst_path, replaced_count).
    """
    import onnx
    from onnx import numpy_helper

    stamp_path = dst_path.with_suffix(dst_path.suffix + ".meta")
    src_stat = src_path.stat()
    expected_stamp = f"{src_stat.st_size}:{int(src_stat.st_mtime)}"
    if dst_path.is_file() and stamp_path.is_file():
        try:
            if stamp_path.read_text(encoding="utf-8").strip() == expected_stamp:
                return dst_path, 12
        except OSError:
            pass

    model = onnx.load(str(src_path))
    graph = model.graph
    init_map = {t.name: t for t in graph.initializer}
    used_old_inits: set[str] = set()
    replaced = 0

    for node in graph.node:
        if node.op_type != "DynamicQuantizeLSTM":
            continue
        # DynamicQuantizeLSTM inputs:
        # [X, W_q, R_q, B, seq_lens, initial_h, initial_c, P, W_scale, W_zp, R_scale, R_zp]
        if len(node.input) < 12:
            raise RuntimeError(f"{node.name}: expected >= 12 inputs, got {len(node.input)}")
        x_in = node.input[0]
        wq_name, rq_name = node.input[1], node.input[2]
        b_in = node.input[3]
        seq_in = node.input[4]
        h0_in = node.input[5]
        c0_in = node.input[6]
        ws_name, wzp_name = node.input[8], node.input[9]
        rs_name, rzp_name = node.input[10], node.input[11]

        w_std = _dequantize_lstm_weight(
            numpy_helper.to_array(init_map[wq_name]),
            numpy_helper.to_array(init_map[ws_name]),
            numpy_helper.to_array(init_map[wzp_name]),
        )
        r_std = _dequantize_lstm_weight(
            numpy_helper.to_array(init_map[rq_name]),
            numpy_helper.to_array(init_map[rs_name]),
            numpy_helper.to_array(init_map[rzp_name]),
        )

        w_new_name = f"{node.name}_W_fp32"
        r_new_name = f"{node.name}_R_fp32"
        graph.initializer.append(numpy_helper.from_array(w_std, name=w_new_name))
        graph.initializer.append(numpy_helper.from_array(r_std, name=r_new_name))
        used_old_inits.update((wq_name, rq_name, ws_name, wzp_name, rs_name, rzp_name))

        new_inputs = [x_in, w_new_name, r_new_name, b_in, seq_in, h0_in, c0_in]
        while new_inputs and new_inputs[-1] == "":
            new_inputs.pop()
        del node.input[:]
        node.input.extend(new_inputs)
        node.op_type = "LSTM"
        node.domain = ""
        replaced += 1

    if replaced == 0:
        return src_path, 0

    # Remove now-unused quantized LSTM initializers to shrink model size on disk.
    still_referenced = {inp for n in graph.node for inp in n.input if inp}
    keep_inits = [t for t in graph.initializer if t.name not in used_old_inits or t.name in still_referenced]
    del graph.initializer[:]
    graph.initializer.extend(keep_inits)

    # Drop com.microsoft opset import only if no other node uses it.
    if not any(n.domain == "com.microsoft" for n in graph.node):
        keep_opsets = [op for op in model.opset_import if op.domain != "com.microsoft"]
        del model.opset_import[:]
        model.opset_import.extend(keep_opsets)

    part = dst_path.with_name(f"{dst_path.name}.part")
    onnx.save(model, str(part))
    os.replace(part, dst_path)
    stamp_path.write_text(expected_stamp, encoding="utf-8")
    return dst_path, replaced


class StemSeparatorEngine:
    """Runs SCNet Q8 ONNX (default) or Demucs separation and produces 4-ch dual-stem audio."""

    def __init__(
        self,
        backend: str = "scnet_q8",
        models_dir: str | Path = "/models",
        ort_threads: int = 6,
        audio_format: str = "opus",
        device: str = "auto",
        inference_workers: int = 0,
        gpu_mem_limit_mb: int = 2560,
        precision: str = "fp32",
    ):
        self.backend = backend.lower().strip()
        self.models_dir = Path(models_dir)
        self.ort_threads = max(1, int(ort_threads))
        self.audio_format = audio_format.lower().strip()
        self.device = device.lower().strip() or "auto"
        self.inference_workers = max(0, int(inference_workers))
        self.gpu_mem_limit_mb = max(256, int(gpu_mem_limit_mb))
        self.precision = precision.lower().strip() or "fp32"

        self.active_device: str = "cpu"
        self.active_providers: list[str] = []
        self.active_model_label: str = MODEL_FILENAME
        self.worker_count: int = 1
        self._avg_seg_ms: float | None = None
        self._stats_lock = threading.Lock()

        self._session_pool: queue.Queue = queue.Queue()
        self._sessions_ready = False
        self._session_lock = threading.Lock()
        self._model_path: Path | None = None

    @property
    def avg_seg_ms(self) -> float | None:
        with self._stats_lock:
            return round(self._avg_seg_ms, 1) if self._avg_seg_ms is not None else None

    def _record_seg_ms(self, elapsed_ms: float) -> None:
        with self._stats_lock:
            if self._avg_seg_ms is None:
                self._avg_seg_ms = elapsed_ms
            else:
                self._avg_seg_ms = 0.8 * self._avg_seg_ms + 0.2 * elapsed_ms

    def initialize(self) -> None:
        if self.backend == "scnet_q8":
            self._model_path = ensure_scnet_model(self.models_dir)
            self._ensure_sessions()
        elif self.backend == "demucs":
            self.active_device = "cpu"
            self.active_providers = ["demucs"]
            self.worker_count = 1
            logger.info("Using demucs backend (htdemucs --two-stems=vocals)")
        else:
            raise ValueError(f"Unsupported KARAOKE_BACKEND: {self.backend!r} (expected 'scnet_q8' or 'demucs')")

    def _warmup_session(self, session, input_name: str) -> float:
        dummy = np.zeros((1, 4, BINS, FRAMES), dtype=np.float32)
        t0 = time.perf_counter()
        session.run(None, {input_name: dummy})
        return (time.perf_counter() - t0) * 1000.0

    def _create_base_ort_options(self, ort, intra_threads: int):
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = max(1, intra_threads)
        opts.inter_op_num_threads = 1
        opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        opts.log_severity_level = 3  # ERROR only (suppresses repetitive Memcpy graph warnings)
        return opts

    def _ensure_sessions(self) -> None:
        if self._sessions_ready:
            return
        with self._session_lock:
            if self._sessions_ready:
                return
            import onnxruntime as ort

            if self._model_path is None:
                self._model_path = ensure_scnet_model(self.models_dir)

            if self.device != "cpu" and hasattr(ort, "preload_dlls"):
                try:
                    ort.preload_dlls(cuda=True, cudnn=True)
                except Exception as exc:
                    logger.warning("ort.preload_dlls failed (continuing): %s", exc)

            available = ort.get_available_providers()

            created: list[tuple[object, str]] = []
            want_cuda = self.device in ("auto", "cuda") and "CUDAExecutionProvider" in available

            if want_cuda:
                cuda_opts = {
                    "cudnn_conv_algo_search": "HEURISTIC",
                    "arena_extend_strategy": "kSameAsRequested",
                    "gpu_mem_limit": str(self.gpu_mem_limit_mb * 1024 * 1024),
                    "do_copy_in_default_stream": "1",
                }
                providers = [("CUDAExecutionProvider", cuda_opts), "CPUExecutionProvider"]
                opts = self._create_base_ort_options(ort, self.ort_threads)
                try:
                    cuda_model_path = self._model_path
                    pure_gpu = False
                    gpu_candidate = self.models_dir / "stems_scnet_cuda_fp32.onnx"
                    try:
                        t_conv = time.perf_counter()
                        built_path, replaced = build_cuda_lstm_model(self._model_path, gpu_candidate)
                        if replaced > 0 and built_path.is_file():
                            cand_sess = ort.InferenceSession(str(built_path), sess_options=opts, providers=providers)
                            cand_active = cand_sess.get_providers()
                            if cand_active and cand_active[0] == "CUDAExecutionProvider":
                                # Verify numerical parity once before adopting pure-GPU graph.
                                # Standard FP32 LSTM removes runtime INT8 activation rounding present in
                                # DynamicQuantizeLSTM, so we validate waveform correlation & SNR against Q8.
                                verify_flag = gpu_candidate.with_suffix(".verified")
                                verified = verify_flag.is_file()
                                if not verified:
                                    rng = np.random.default_rng(42)
                                    probe = rng.normal(0.0, 0.25, (1, 4, BINS, FRAMES)).astype(np.float32)
                                    ref_opts = self._create_base_ort_options(ort, self.ort_threads)
                                    ref_sess = ort.InferenceSession(
                                        str(self._model_path),
                                        sess_options=ref_opts,
                                        providers=["CPUExecutionProvider"],
                                    )
                                    ref_out = ref_sess.run(None, {ref_sess.get_inputs()[0].name: probe})[0]
                                    cand_out = cand_sess.run(None, {cand_sess.get_inputs()[0].name: probe})[0]
                                    del ref_sess
                                    if np.isfinite(cand_out).all():
                                        snr_db = _compute_snr_db(ref_out, cand_out)
                                        corr = float(np.corrcoef(ref_out.ravel(), cand_out.ravel())[0, 1])
                                        if np.isfinite(corr) and corr >= 0.99 and snr_db >= 20.0:
                                            verify_flag.write_text(f"snr={snr_db:.2f} corr={corr:.6f}\n", encoding="utf-8")
                                            verified = True
                                            logger.info(
                                                "[ENGINE]    Pure-GPU LSTM conversion verified (corr=%.5f, SNR=%.1f dB, %.1fs)",
                                                corr,
                                                snr_db,
                                                time.perf_counter() - t_conv,
                                            )
                                        else:
                                            logger.warning(
                                                "[ENGINE]    Pure-GPU LSTM parity too low (corr=%.5f, SNR=%.1f dB); keeping original Q8 graph",
                                                corr,
                                                snr_db,
                                            )
                                    else:
                                        logger.warning("[ENGINE]    Pure-GPU LSTM produced non-finite output; keeping original Q8 graph")
                                if verified:
                                    session = cand_sess
                                    cuda_model_path = built_path
                                    pure_gpu = True
                                else:
                                    del cand_sess
                            else:
                                del cand_sess
                    except Exception as exc:
                        logger.warning("[ENGINE]    Pure-GPU LSTM build skipped (%s); using original Q8 graph", exc)

                    if not pure_gpu:
                        session = ort.InferenceSession(str(self._model_path), sess_options=opts, providers=providers)

                    active = session.get_providers()
                    if active and active[0] == "CUDAExecutionProvider":
                        input_name = session.get_inputs()[0].name
                        warmup_ms = self._warmup_session(session, input_name)
                        created.append((session, input_name))
                        self.active_device = "cuda"
                        self.active_providers = list(active)
                        self.active_model_label = cuda_model_path.name
                        self.worker_count = 1
                        mode_note = "pure-GPU, 0 CPU fallbacks" if pure_gpu else "hybrid GPU+CPU LSTM"
                        logger.info(
                            "[ENGINE]    CUDA ready in %.1fs (%s, model=%s, gpu_mem_limit=%d MB, ort=%s)",
                            warmup_ms / 1000.0,
                            mode_note,
                            self.active_model_label,
                            self.gpu_mem_limit_mb,
                            ort.__version__,
                        )
                    else:
                        logger.warning(
                            "[ENGINE]    CUDA unavailable (active=%s); falling back to CPU pool",
                            active,
                        )
                except Exception as exc:
                    logger.warning("[ENGINE]    CUDA init failed (%s); falling back to CPU pool", exc)

            if not created:
                cpus = os.cpu_count() or 4
                worker_count = (
                    self.inference_workers
                    if self.inference_workers > 0
                    else min(3, max(1, cpus // 3))
                )
                threads_per_worker = (
                    self.ort_threads
                    if worker_count == 1
                    else max(2, min(self.ort_threads, cpus // worker_count))
                )
                warmup_total = 0.0
                for _ in range(worker_count):
                    opts = self._create_base_ort_options(ort, threads_per_worker)
                    session = ort.InferenceSession(
                        str(self._model_path),
                        sess_options=opts,
                        providers=["CPUExecutionProvider"],
                    )
                    input_name = session.get_inputs()[0].name
                    warmup_total += self._warmup_session(session, input_name)
                    created.append((session, input_name))
                logger.info(
                    "[ENGINE]    CPU pool ready (%d worker%s x %d threads, warmup=%.1fs)",
                    worker_count,
                    "s" if worker_count != 1 else "",
                    threads_per_worker,
                    warmup_total / 1000.0,
                )
                self.active_device = "cpu"
                self.active_providers = ["CPUExecutionProvider"]
                self.worker_count = worker_count

            for entry in created:
                self._session_pool.put(entry)
            self._sessions_ready = True

    def prepare_segment_input(
        self,
        mix: np.ndarray,
        seg_index: int,
    ) -> tuple[int, int, int, int, np.ndarray, float, float]:
        """Slice padded SCNet window and compute normalized STFT input tensor."""
        total_samples = mix.shape[1]
        s_k = seg_index * HLS_SEG_SAMPLES
        e_k = min(total_samples, s_k + HLS_SEG_SAMPLES)
        if s_k >= total_samples:
            raise ValueError(f"Segment index {seg_index} out of range for {total_samples} samples")

        win_start = max(0, s_k - HLS_PAD_SAMPLES)
        win_end = min(total_samples, e_k + HLS_PAD_SAMPLES)
        # Ensure window never exceeds SCNet's fixed SEGMENT_SAMPLES limit.
        if win_end - win_start > SEGMENT_SAMPLES:
            win_end = win_start + SEGMENT_SAMPLES
        seg = mix[:, win_start:win_end]
        x_norm, mean, std = stft_segment(seg)
        return s_k, e_k, win_start, seg.shape[1], x_norm, mean, std

    def run_inference(self, x_norm: np.ndarray) -> np.ndarray:
        """Check out a session from the pool, execute SCNet forward pass, and record latency EMA."""
        self._ensure_sessions()
        session, input_name = self._session_pool.get()
        try:
            t0 = time.perf_counter()
            out = session.run(None, {input_name: x_norm})[0]
            self._record_seg_ms((time.perf_counter() - t0) * 1000.0)
            return out
        finally:
            self._session_pool.put((session, input_name))

    def reconstruct_segment(
        self,
        mix: np.ndarray,
        s_k: int,
        e_k: int,
        win_start: int,
        win_len: int,
        raw_out: np.ndarray,
        mean: float,
        std: float,
    ) -> tuple[np.ndarray, np.ndarray]:
        """Inverse-STFT vocal stem and phase-exact subtraction for instrumental stem."""
        out_reshaped = raw_out.reshape(4, 4, BINS, FRAMES)
        voc_spec = out_reshaped[VOCALS_STEM_INDEX] * np.float32(std) + np.float32(mean)
        voc_win = istft_segment(voc_spec, win_len)

        rel_start = s_k - win_start
        rel_end = rel_start + (e_k - s_k)
        vocals_k = np.clip(voc_win[:, rel_start:rel_end], -1.0, 1.0)
        inst_k = mix[:, s_k:e_k] - vocals_k
        return inst_k, vocals_k

    def separate_segment_arrays(
        self,
        mix: np.ndarray,
        seg_index: int,
    ) -> tuple[np.ndarray, np.ndarray]:
        """Separate a single 6 s segment with SCNet padding and return (inst_k, vocals_k)."""
        s_k, e_k, win_start, win_len, x_norm, mean, std = self.prepare_segment_input(mix, seg_index)
        raw_out = self.run_inference(x_norm)
        return self.reconstruct_segment(mix, s_k, e_k, win_start, win_len, raw_out, mean, std)

    def separate_single_segment(
        self,
        mix: np.ndarray,
        seg_index: int,
    ) -> tuple[np.ndarray, np.ndarray, bytes, bytes]:
        """Separate a single 6 s HLS segment with SCNet padding and encode CMAF fMP4 bytes."""
        s_k = seg_index * HLS_SEG_SAMPLES
        inst_k, vocals_k = self.separate_segment_arrays(mix, seg_index)
        init_bytes, m4s_bytes = encode_fmp4_segment(inst_k, vocals_k, seg_index, s_k)
        return inst_k, vocals_k, init_bytes, m4s_bytes

    def separate_to_4ch(
        self,
        input_path: Path,
        output_part_path: Path,
        progress_cb: Callable[[float], None] | None = None,
    ) -> int:
        """Separate input_path into 4-channel Opus/FLAC at output_part_path. Returns durationMs."""
        tmp_dir = Path(tempfile.mkdtemp(prefix="bitchord_karaoke_"))
        try:
            if progress_cb:
                progress_cb(0.05)

            if self.backend == "demucs":
                duration_ms, inst_wav, voc_wav = self._run_demucs(input_path, tmp_dir, progress_cb)
            else:
                duration_ms, inst_wav, voc_wav = self._run_scnet(input_path, tmp_dir, progress_cb)

            if progress_cb:
                progress_cb(0.92)
            mux_4ch(inst_wav, voc_wav, output_part_path, self.audio_format)
            if progress_cb:
                progress_cb(1.0)
            return duration_ms
        finally:
            shutil.rmtree(tmp_dir, ignore_errors=True)

    def _run_scnet(
        self,
        input_path: Path,
        tmp_dir: Path,
        progress_cb: Callable[[float], None] | None,
    ) -> tuple[int, Path, Path]:
        mix = decode_to_pcm_f32(input_path)
        total_samples = mix.shape[1]
        duration_ms = int(round(total_samples * 1000.0 / SAMPLE_RATE))

        # Compute segment start offsets covering the entire track with overlap.
        starts: list[int] = [0]
        if total_samples > SEGMENT_SAMPLES:
            pos = STEP_SAMPLES
            while pos < total_samples:
                if total_samples - pos <= SEGMENT_SAMPLES:
                    starts.append(total_samples - SEGMENT_SAMPLES)
                    break
                starts.append(pos)
                pos += STEP_SAMPLES

        vocals_acc = np.zeros((2, total_samples), dtype=np.float32)
        weights_acc = np.zeros(total_samples, dtype=np.float32)
        total_segs = len(starts)

        for idx, start in enumerate(starts):
            end = min(total_samples, start + SEGMENT_SAMPLES)
            seg = mix[:, start:end]
            seg_len = seg.shape[1]

            x_norm, mean, std = stft_segment(seg)
            out = self.run_inference(x_norm)
            # Output shape: (1, 16, BINS, FRAMES) or (1, 4, 4, BINS, FRAMES)
            out_reshaped = out.reshape(4, 4, BINS, FRAMES)
            voc_spec = out_reshaped[VOCALS_STEM_INDEX] * np.float32(std) + np.float32(mean)
            voc_seg = istft_segment(voc_spec, seg_len)

            # Linear crossfade window over overlapping edges between neighboring segments.
            win = np.ones(seg_len, dtype=np.float32)
            if idx > 0:
                fade_in = min(OVERLAP_SAMPLES, seg_len)
                win[:fade_in] = np.linspace(0.0, 1.0, fade_in, dtype=np.float32)
            if idx < total_segs - 1:
                fade_out = min(OVERLAP_SAMPLES, seg_len)
                win[-fade_out:] = np.minimum(win[-fade_out:], np.linspace(1.0, 0.0, fade_out, dtype=np.float32))

            vocals_acc[:, start:end] += voc_seg * win
            weights_acc[start:end] += win

            if progress_cb:
                frac = 0.05 + 0.85 * ((idx + 1) / total_segs)
                progress_cb(min(0.90, frac))

        weights_acc = np.maximum(weights_acc, 1e-6)
        vocals = np.clip(vocals_acc / weights_acc, -1.0, 1.0)
        # Phase-exact subtraction so instrumental + vocals == original mix when vocalGain == 1.0.
        instrumental = mix - vocals

        inst_wav = tmp_dir / "instrumental.wav"
        voc_wav = tmp_dir / "vocals.wav"
        write_stereo_wav(inst_wav, instrumental)
        write_stereo_wav(voc_wav, vocals)
        return duration_ms, inst_wav, voc_wav

    def _run_demucs(
        self,
        input_path: Path,
        tmp_dir: Path,
        progress_cb: Callable[[float], None] | None,
    ) -> tuple[int, Path, Path]:
        out_dir = tmp_dir / "demucs_out"
        cmd = [
            "python",
            "-m",
            "demucs",
            "--two-stems=vocals",
            "-n",
            "htdemucs",
            "-o",
            str(out_dir),
            str(input_path),
        ]
        if progress_cb:
            progress_cb(0.15)
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
        if proc.returncode != 0:
            raise RuntimeError(
                f"demucs failed (ensure demucs package is installed): "
                f"{proc.stderr.decode('utf-8', errors='replace').strip()}"
            )
        stem_dir = out_dir / "htdemucs" / input_path.stem
        voc_wav = stem_dir / "vocals.wav"
        inst_wav = stem_dir / "no_vocals.wav"
        if not voc_wav.is_file() or not inst_wav.is_file():
            raise RuntimeError(f"demucs outputs missing under {stem_dir}")
        duration_ms = probe_duration_ms(input_path)
        if progress_cb:
            progress_cb(0.90)
        return duration_ms, inst_wav, voc_wav
