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


class StemSeparatorEngine:
    """Runs SCNet Q8 ONNX (default) or Demucs separation and produces 4-ch dual-stem audio."""

    def __init__(
        self,
        backend: str = "scnet_q8",
        models_dir: str | Path = "/models",
        ort_threads: int = 4,
        audio_format: str = "opus",
        device: str = "auto",
        inference_workers: int = 0,
        gpu_mem_limit_mb: int = 2560,
    ):
        self.backend = backend.lower().strip()
        self.models_dir = Path(models_dir)
        self.ort_threads = max(1, int(ort_threads))
        self.audio_format = audio_format.lower().strip()
        self.device = device.lower().strip() or "auto"
        self.inference_workers = max(0, int(inference_workers))
        self.gpu_mem_limit_mb = max(256, int(gpu_mem_limit_mb))

        self.active_device: str = "cpu"
        self.active_providers: list[str] = []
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
                    session = ort.InferenceSession(str(self._model_path), sess_options=opts, providers=providers)
                    active = session.get_providers()
                    if active and active[0] == "CUDAExecutionProvider":
                        input_name = session.get_inputs()[0].name
                        warmup_ms = self._warmup_session(session, input_name)
                        created.append((session, input_name))
                        self.active_device = "cuda"
                        self.active_providers = list(active)
                        self.worker_count = 1
                        logger.info(
                            "[ENGINE]    CUDA ready in %.1fs (gpu_mem_limit=%d MB, ort=%s)",
                            warmup_ms / 1000.0,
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
