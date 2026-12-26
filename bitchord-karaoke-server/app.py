"""BitChord Offloaded Karaoke Server — 4-Channel Dual-Stem HTTP API."""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import math
import os
import shutil
import tempfile
import time
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import unquote

import httpx
import numpy as np
from fastapi import Depends, FastAPI, Header, HTTPException, Request, Response, status
from fastapi.responses import JSONResponse, PlainTextResponse, StreamingResponse

from cache import (
    CacheManager,
    InvalidRangeError,
    InvalidVideoIdError,
    iter_file_range,
    parse_range_header,
    validate_video_id,
)
from separator import (
    HLS_SEG_SAMPLES,
    SAMPLE_RATE,
    StemSeparatorEngine,
    decode_to_pcm_f32,
    encode_fmp4_segment,
    mux_full_from_arrays,
    probe_duration_ms,
)

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s | %(message)s",
    datefmt="%Y-%m-%d %H:%M:%S",
)
logging.getLogger("httpx").setLevel(logging.WARNING)
logging.getLogger("httpcore").setLevel(logging.WARNING)
logger = logging.getLogger("karaoke.app")

CACHE_DIR = os.getenv("CACHE_DIR", "/cache")
MODELS_DIR = os.getenv("MODELS_DIR", "/models")
KARAOKE_BACKEND = os.getenv("KARAOKE_BACKEND", "scnet_q8")
KARAOKE_FORMAT = os.getenv("KARAOKE_FORMAT", "opus")
KARAOKE_DEVICE = os.getenv("KARAOKE_DEVICE", "auto")
KARAOKE_PRECISION = os.getenv("KARAOKE_PRECISION", "fp32")
INFERENCE_WORKERS = int(os.getenv("INFERENCE_WORKERS", "0"))
GPU_MEM_LIMIT_MB = int(os.getenv("GPU_MEM_LIMIT_MB", "2560"))
ORT_THREADS = int(os.getenv("ORT_THREADS", "6"))
MAX_CACHE_GB = float(os.getenv("MAX_CACHE_GB", "10"))
MAX_UPLOAD_MB = float(os.getenv("MAX_UPLOAD_MB", "100"))
MAX_UPLOAD_BYTES = max(1, int(MAX_UPLOAD_MB * 1024 * 1024))
KARAOKE_API_TOKEN = os.getenv("KARAOKE_API_TOKEN", "").strip()
RESOLVE_TRACK_TITLES = os.getenv("RESOLVE_TRACK_TITLES", "1").strip() == "1"
MAX_CONCURRENT_JOBS = max(1, int(os.getenv("MAX_CONCURRENT_JOBS", "1")))
PORT = int(os.getenv("PORT", "8765"))
JOB_RETENTION_SECONDS = 3600.0
MAX_DURATIONS_CACHE = 2000
MAX_METADATA_ENTRIES = 5000
PLAYING_LOG_COOLDOWN_SECONDS = 20.0
API_VERSION = 1


def _fmt_duration(ms: int) -> str:
    if ms < 0:
        return "0:00"
    total_s = int(round(ms / 1000.0))
    mins, secs = divmod(total_s, 60)
    hours, mins = divmod(mins, 60)
    if hours > 0:
        return f"{hours}:{mins:02d}:{secs:02d}"
    return f"{mins}:{secs:02d}"


def _fmt_cached_detail(dur_ms: int, file_size: int) -> str:
    if dur_ms > 0:
        return f"cached ({_fmt_duration(dur_ms)}, {_fmt_size(file_size)})"
    return f"cached ({_fmt_size(file_size)})"


def _fmt_size(num_bytes: int) -> str:
    if num_bytes < 1024 * 1024:
        return f"{max(1, round(num_bytes / 1024))} KB"
    return f"{num_bytes / (1024 * 1024):.1f} MB"


def _progress_bar(fraction: float, width: int = 16) -> str:
    clamped = max(0.0, min(1.0, fraction))
    filled = int(round(clamped * width))
    pct = int(round(clamped * 100))
    return f"[{'█' * filled}{'░' * (width - filled)}] {pct}%"


def _clean_header_value(raw: str | None) -> str | None:
    if not raw:
        return None
    try:
        decoded = unquote(raw.strip())
    except Exception:
        decoded = raw.strip()
    cleaned = " ".join(decoded.split())
    if not cleaned:
        return None
    return cleaned[:120]


class TrackMetadataStore:
    """Persists track title/artist/duration for human-readable Docker logs."""

    def __init__(self, cache_dir: str | Path):
        self.path = Path(cache_dir).resolve() / ".metadata.json"
        self._entries: dict[str, dict[str, object]] = {}
        self._negative_cache: set[str] = set()
        self._inflight: dict[str, asyncio.Task] = {}
        self._load()

    def _load(self) -> None:
        if not self.path.is_file():
            return
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                self._entries = {
                    k: v for k, v in data.items()
                    if isinstance(k, str) and isinstance(v, dict)
                }
        except Exception:
            self._entries = {}

    def _save(self) -> None:
        try:
            while len(self._entries) > MAX_METADATA_ENTRIES:
                self._entries.pop(next(iter(self._entries)), None)
            self.path.parent.mkdir(parents=True, exist_ok=True)
            part = self.path.with_name(f"{self.path.name}.part")
            part.write_text(json.dumps(self._entries, ensure_ascii=False), encoding="utf-8")
            os.replace(part, self.path)
        except OSError:
            pass

    def record(
        self,
        video_id: str,
        title: str | None = None,
        artist: str | None = None,
        duration_ms: int | None = None,
    ) -> None:
        clean_title = _clean_header_value(title)
        clean_artist = _clean_header_value(artist)
        if clean_title is None and clean_artist is None and (duration_ms is None or duration_ms <= 0):
            return
        entry = dict(self._entries.get(video_id) or {})
        changed = False
        if clean_title and entry.get("title") != clean_title:
            entry["title"] = clean_title
            changed = True
        if clean_artist and entry.get("artist") != clean_artist:
            entry["artist"] = clean_artist
            changed = True
        if duration_ms and duration_ms > 0 and entry.get("duration_ms") != int(duration_ms):
            entry["duration_ms"] = int(duration_ms)
            changed = True
        if changed:
            self._entries[video_id] = entry
            if clean_title:
                self._negative_cache.discard(video_id)
            self._save()

    def duration_ms(self, video_id: str) -> int:
        entry = self._entries.get(video_id)
        val = entry.get("duration_ms") if entry else None
        return int(val) if isinstance(val, (int, float)) and val > 0 else 0

    def delete(self, video_id: str) -> None:
        self._negative_cache.discard(video_id)
        if self._entries.pop(video_id, None) is not None:
            self._save()

    def label(self, video_id: str) -> str:
        entry = self._entries.get(video_id)
        if not entry:
            return video_id
        title = entry.get("title")
        artist = entry.get("artist")
        if isinstance(title, str) and title:
            if isinstance(artist, str) and artist:
                return f'"{title} - {artist}" ({video_id})'
            return f'"{title}" ({video_id})'
        return video_id

    async def _fetch_oembed(self, video_id: str, timeout: float) -> None:
        url = f"https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v={video_id}&format=json"
        try:
            async with httpx.AsyncClient(timeout=timeout) as client:
                resp = await client.get(url)
            if resp.status_code == 200:
                payload = resp.json()
                title = payload.get("title") if isinstance(payload, dict) else None
                author = payload.get("author_name") if isinstance(payload, dict) else None
                if isinstance(title, str) and title.strip():
                    self.record(video_id, title=title, artist=author if isinstance(author, str) else None)
                    return
        except Exception:
            pass
        self._negative_cache.add(video_id)

    async def ensure_label(self, video_id: str, timeout: float = 1.5) -> str:
        entry = self._entries.get(video_id)
        if entry and isinstance(entry.get("title"), str) and entry["title"]:
            return self.label(video_id)
        if not RESOLVE_TRACK_TITLES or len(video_id) != 11 or video_id in self._negative_cache:
            return self.label(video_id)
        task = self._inflight.get(video_id)
        if task is None:
            task = asyncio.create_task(self._fetch_oembed(video_id, timeout))
            self._inflight[video_id] = task
        try:
            await asyncio.shield(task)
        except Exception:
            pass
        finally:
            if self._inflight.get(video_id) is task and task.done():
                self._inflight.pop(video_id, None)
        return self.label(video_id)


@dataclass
class JobState:
    status: str = "queued"  # queued | processing | streaming | ready | failed | cancelled
    progress: float = 0.0
    error: str | None = None
    duration_ms: int = 0
    stream_url: str | None = None
    ready_segments: int = 0
    total_segments: int = 0
    priority: str = "foreground"  # foreground | background
    want_hls: bool = False
    requested_start_ms: int = 0
    counted_as_foreground: bool = False
    finished_at: float | None = None
    hls_session: HlsSession | None = None
    done_event: asyncio.Event = field(default_factory=asyncio.Event)
    first_ready_event: asyncio.Event = field(default_factory=asyncio.Event)
    promoted_event: asyncio.Event = field(default_factory=asyncio.Event)
    cancel_event: asyncio.Event = field(default_factory=asyncio.Event)


class HlsSession:
    """Tracks incremental 6 s CMAF fMP4 segment generation for one videoId."""

    def __init__(self, video_id: str, total_samples: int, duration_ms: int, start_seg: int):
        self.video_id = video_id
        self.work_dir = Path(tempfile.mkdtemp(prefix=f"bitchord_hls_{video_id}_"))
        self.total_samples = total_samples
        self.duration_ms = duration_ms
        self.total_segments = max(1, math.ceil(total_samples / HLS_SEG_SAMPLES))
        self.start_seg = max(0, min(start_seg, self.total_segments - 1))
        self.segment_durations: list[float] = []
        for idx in range(self.total_segments):
            s_k = idx * HLS_SEG_SAMPLES
            e_k = min(total_samples, s_k + HLS_SEG_SAMPLES)
            self.segment_durations.append((e_k - s_k) / SAMPLE_RATE)

        self.init_path = self.work_dir / "init.mp4"
        self.init_ready = asyncio.Event()
        self.seg_events = [asyncio.Event() for _ in range(self.total_segments)]
        self.seg_done = [False] * self.total_segments
        self.seg_ready_count = 0
        self.error: str | None = None
        self.completed_at: float | None = None
        self.priority_queue: list[int] = []
        self.cleanup_task: asyncio.Task | None = None

    def seg_path(self, index: int) -> Path:
        return self.work_dir / f"seg_{index:04d}.m4s"

    def prioritize(self, index: int) -> None:
        if not (0 <= index < self.total_segments) or self.seg_done[index]:
            return
        # Move requested segment and the next few ahead of background order.
        ahead = [k for k in range(index, min(self.total_segments, index + 4)) if not self.seg_done[k]]
        self.priority_queue = ahead + [k for k in self.priority_queue if k not in ahead]

    def next_segment(self, default_order: list[int]) -> int | None:
        while self.priority_queue:
            cand = self.priority_queue.pop(0)
            if not self.seg_done[cand]:
                return cand
        for cand in default_order:
            if not self.seg_done[cand]:
                return cand
        return None

    def cleanup(self) -> None:
        if self.cleanup_task and not self.cleanup_task.done():
            self.cleanup_task.cancel()
        shutil.rmtree(self.work_dir, ignore_errors=True)


def render_m3u8(session: HlsSession) -> str:
    target_duration = max(1, int(math.ceil(max(session.segment_durations))))
    lines = [
        "#EXTM3U",
        "#EXT-X-VERSION:7",
        f"#EXT-X-TARGETDURATION:{target_duration}",
        "#EXT-X-MEDIA-SEQUENCE:0",
        "#EXT-X-PLAYLIST-TYPE:VOD",
        f'#EXT-X-MAP:URI="/v1/hls/{session.video_id}/init.mp4"',
    ]
    for idx, dur in enumerate(session.segment_durations):
        lines.append(f"#EXTINF:{dur:.6f},")
        lines.append(f"/v1/hls/{session.video_id}/seg_{idx:04d}.m4s")
    lines.append("#EXT-X-ENDLIST")
    return "\n".join(lines) + "\n"


cache_manager = CacheManager(CACHE_DIR, max_cache_gb=MAX_CACHE_GB, audio_format=KARAOKE_FORMAT)
metadata_store = TrackMetadataStore(CACHE_DIR)
separator_engine = StemSeparatorEngine(
    backend=KARAOKE_BACKEND,
    models_dir=MODELS_DIR,
    ort_threads=ORT_THREADS,
    audio_format=KARAOKE_FORMAT,
    device=KARAOKE_DEVICE,
    inference_workers=INFERENCE_WORKERS,
    gpu_mem_limit_mb=GPU_MEM_LIMIT_MB,
    precision=KARAOKE_PRECISION,
)

video_locks: dict[str, asyncio.Lock] = {}
jobs: dict[str, JobState] = {}
hls_sessions: dict[str, HlsSession] = {}
durations_cache: dict[str, int] = {}
_last_playing_log: dict[tuple[str, str], float] = {}
global_semaphore = asyncio.Semaphore(MAX_CONCURRENT_JOBS)
_foreground_active = 0
_foreground_idle = asyncio.Event()
_foreground_idle.set()
_bg_queue: list[str] = []
_bg_running: str | None = None
_bg_state_changed = asyncio.Event()
HLS_CLEANUP_DELAY_SECONDS = 600.0


def _log_playing_async(video_id: str, mode: str, detail: str) -> None:
    """Log playback start without blocking HTTP response delivery."""
    now = time.monotonic()
    key = (video_id, mode)
    prev = _last_playing_log.get(key)
    if prev is not None and (now - prev) < PLAYING_LOG_COOLDOWN_SECONDS:
        return
    _last_playing_log[key] = now
    if len(_last_playing_log) > 500:
        cutoff = now - PLAYING_LOG_COOLDOWN_SECONDS * 2
        for k in [k for k, ts in _last_playing_log.items() if ts < cutoff]:
            _last_playing_log.pop(k, None)

    async def _emit() -> None:
        lbl = await metadata_store.ensure_label(video_id)
        logger.info("[PLAYING]   %s | %s", lbl, detail)

    asyncio.create_task(_emit())


def _enter_foreground() -> None:
    global _foreground_active
    _foreground_active += 1
    _foreground_idle.clear()


def _signal_bg_change() -> None:
    _bg_state_changed.set()


def _release_bg_slot(video_id: str) -> None:
    global _bg_running
    changed = False
    if video_id in _bg_queue:
        _bg_queue.remove(video_id)
        changed = True
    if _bg_running == video_id:
        _bg_running = None
        changed = True
    if changed:
        _signal_bg_change()


def _enqueue_bg_job(video_id: str) -> int:
    if video_id not in _bg_queue:
        _bg_queue.append(video_id)
    _signal_bg_change()
    return _bg_queue.index(video_id) + 1


def _exit_foreground() -> None:
    global _foreground_active
    _foreground_active = max(0, _foreground_active - 1)
    if _foreground_active == 0:
        _foreground_idle.set()
        _signal_bg_change()


def _promote_job_to_foreground(video_id: str, job: JobState, want_hls: bool, start_ms: int) -> None:
    if job.done_event.is_set():
        return
    job.cancel_event.clear()
    _release_bg_slot(video_id)
    if want_hls:
        job.want_hls = True
        job.requested_start_ms = max(0, start_ms)
    if not job.counted_as_foreground:
        job.priority = "foreground"
        job.counted_as_foreground = True
        _enter_foreground()
        job.promoted_event.set()
    session = job.hls_session
    if session is not None and want_hls:
        target_seg = max(
            0,
            min(
                int((max(0, start_ms) / 1000.0) * SAMPLE_RATE) // HLS_SEG_SAMPLES,
                session.total_segments - 1,
            ),
        )
        session.prioritize(target_seg)


def _prune_background_jobs(new_vid: str, keep_ids: set[str] | None) -> None:
    """Cancel obsolete background preload jobs outside keep_ids ∪ {new_vid}."""
    allowed = {new_vid} if keep_ids is None else (keep_ids | {new_vid})
    for prev_vid in list(_bg_queue):
        if prev_vid in allowed:
            continue
        prev_job = jobs.get(prev_vid)
        if (
            prev_job is not None
            and not prev_job.done_event.is_set()
            and prev_job.priority == "background"
            and not prev_job.want_hls
        ):
            logger.info("[CANCELLED] %s | background pre-process superseded by next track", metadata_store.label(prev_vid))
            prev_job.cancel_event.set()
            _release_bg_slot(prev_vid)


async def _wait_for_background_turn(job: JobState, video_id: str = "") -> bool:
    """Wait until foreground is idle AND this job is first in preload queue, promoted, or cancelled."""
    global _bg_running
    logged_pause = False
    while job.priority != "foreground":
        if job.cancel_event.is_set() and not job.want_hls:
            return False
        head_ok = (_bg_running is None and (not _bg_queue or _bg_queue[0] == video_id)) or _bg_running == video_id
        if _foreground_idle.is_set() and head_ok:
            if video_id:
                _bg_running = video_id
            return True
        if video_id and not logged_pause:
            logged_pause = True
            if not _foreground_idle.is_set():
                logger.info("[PRELOAD]   %s | paused (yielding to active track)", metadata_store.label(video_id))
            elif video_id in _bg_queue:
                pos = _bg_queue.index(video_id) + 1
                logger.info("[PRELOAD]   %s | queued (#%d of %d)", metadata_store.label(video_id), pos, len(_bg_queue))
        _bg_state_changed.clear()
        wait_turn = asyncio.create_task(_bg_state_changed.wait())
        wait_promo = asyncio.create_task(job.promoted_event.wait())
        wait_cancel = asyncio.create_task(job.cancel_event.wait())
        pending: set[asyncio.Task] = set()
        try:
            _, pending = await asyncio.wait(
                {wait_turn, wait_promo, wait_cancel},
                return_when=asyncio.FIRST_COMPLETED,
            )
        finally:
            for task in pending:
                task.cancel()
            if pending:
                await asyncio.gather(*pending, return_exceptions=True)
    return True


def _prune_state() -> None:
    now = time.monotonic()
    stale_ids = [
        vid
        for vid, st in jobs.items()
        if st.done_event.is_set()
        and st.finished_at is not None
        and (now - st.finished_at) > JOB_RETENTION_SECONDS
    ]
    for vid in stale_ids:
        if vid not in hls_sessions:
            jobs.pop(vid, None)
            lock = video_locks.get(vid)
            if lock is not None and not lock.locked():
                video_locks.pop(vid, None)
    while len(durations_cache) > MAX_DURATIONS_CACHE:
        oldest_key = next(iter(durations_cache))
        durations_cache.pop(oldest_key, None)


def _sweep_orphaned_temp_files() -> None:
    tmp_root = Path(tempfile.gettempdir())
    removed = 0
    for entry in tmp_root.iterdir():
        name = entry.name
        if not (
            name.startswith("bitchord_hls_")
            or name.startswith("bitchord_karaoke_")
            or name.startswith("karaoke_upload_")
        ):
            continue
        try:
            if entry.is_dir():
                shutil.rmtree(entry, ignore_errors=True)
            else:
                entry.unlink(missing_ok=True)
            removed += 1
        except OSError:
            pass
    if removed:
        logger.info("Cleaned %d orphaned temporary item(s) from %s", removed, tmp_root)


def _get_lock(video_id: str) -> asyncio.Lock:
    lock = video_locks.get(video_id)
    if lock is None:
        lock = asyncio.Lock()
        video_locks[video_id] = lock
    return lock


def verify_auth(authorization: str | None = Header(default=None)) -> None:
    if not KARAOKE_API_TOKEN:
        return
    expected = f"Bearer {KARAOKE_API_TOKEN}"
    if not authorization or not hmac.compare_digest(authorization.strip(), expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or missing Bearer token",
            headers={"WWW-Authenticate": "Bearer"},
        )


def _safe_video_id(video_id: str) -> str:
    try:
        return validate_video_id(video_id)
    except InvalidVideoIdError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc


async def _schedule_hls_cleanup(video_id: str, session: HlsSession) -> None:
    try:
        await asyncio.sleep(HLS_CLEANUP_DELAY_SECONDS)
    except asyncio.CancelledError:
        return
    if hls_sessions.get(video_id) is session:
        hls_sessions.pop(video_id, None)
    session.cleanup()
    logger.debug("[HLS]       Cleaned up temporary segments for %s", video_id)


async def _run_scnet_job(
    video_id: str,
    upload_path: Path | None,
    job: JobState,
    mix: np.ndarray | None = None,
) -> None:
    """Unified SCNet job supporting background pre-processing and instant promotion to HLS streaming."""
    lock = _get_lock(video_id)
    inst_full: np.ndarray | None = None
    voc_full: np.ndarray | None = None
    hls_url = f"/v1/hls/{video_id}/index.m3u8"
    if job.priority == "foreground" and not job.counted_as_foreground:
        job.counted_as_foreground = True
        _enter_foreground()

    try:
        async with lock:
            existing = cache_manager.get_if_cached(video_id)
            if existing is not None:
                job.duration_ms = durations_cache.get(video_id) or metadata_store.duration_ms(video_id) or await asyncio.to_thread(probe_duration_ms, existing)
                durations_cache[video_id] = job.duration_ms
                metadata_store.record(video_id, duration_ms=job.duration_ms)
                job.stream_url = f"/v1/stream/{video_id}"
                job.progress = 1.0
                job.status = "ready"
                job.error = None
                job.first_ready_event.set()
                return

            title_task = asyncio.create_task(metadata_store.ensure_label(video_id))
            job_t0 = time.monotonic()
            was_background = job.priority == "background" and not job.want_hls
            last_logged_bucket = 0

            if mix is None:
                if upload_path is None:
                    raise RuntimeError("Missing upload audio for separation")
                mix = await asyncio.to_thread(decode_to_pcm_f32, upload_path)
                upload_path.unlink(missing_ok=True)
                upload_path = None

            total_samples = mix.shape[1]
            duration_ms = int(round(total_samples * 1000.0 / SAMPLE_RATE))
            total_segments = max(1, math.ceil(total_samples / HLS_SEG_SAMPLES))
            job.duration_ms = duration_ms
            job.total_segments = total_segments
            job.status = "processing"
            metadata_store.record(video_id, duration_ms=duration_ms)

            def _log_progress_milestone(done_count: int) -> None:
                nonlocal last_logged_bucket
                if done_count >= total_segments:
                    return
                frac = done_count / total_segments
                bucket = int(frac * 5) * 20  # 20, 40, 60, 80
                if bucket < 20 or bucket <= last_logged_bucket or bucket >= 100:
                    return
                last_logged_bucket = bucket
                elapsed = max(0.01, time.monotonic() - job_t0)
                eta_s = max(0, int(round((elapsed / done_count) * (total_segments - done_count))))
                tag = "[PRELOAD]  " if job.priority == "background" and not job.want_hls else "[SEPARATE] "
                logger.info(
                    "%s %s | %s (%d/%d segs) | ~%ds left",
                    tag,
                    metadata_store.label(video_id),
                    _progress_bar(frac),
                    done_count,
                    total_segments,
                    eta_s,
                )

            inst_full = np.zeros_like(mix, dtype=np.float32)
            voc_full = np.zeros_like(mix, dtype=np.float32)
            arrays_done = [False] * total_segments
            encode_scheduled: set[int] = set()
            encode_tasks: list[asyncio.Task] = []
            compute_tasks: dict[asyncio.Task, int] = {}
            in_flight_compute: set[int] = set()
            prefetched: tuple[int, asyncio.Task] | None = None
            init_written = False
            default_order: list[int] = list(range(total_segments))

            def _ensure_hls_attached() -> HlsSession | None:
                nonlocal default_order
                if not job.want_hls:
                    return job.hls_session
                if job.hls_session is not None:
                    return job.hls_session
                start_seg = max(
                    0,
                    min(
                        int((max(0, job.requested_start_ms) / 1000.0) * SAMPLE_RATE) // HLS_SEG_SAMPLES,
                        total_segments - 1,
                    ),
                )
                old_session = hls_sessions.pop(video_id, None)
                if old_session is not None:
                    old_session.cleanup()
                session = HlsSession(video_id, total_samples, duration_ms, start_seg)
                hls_sessions[video_id] = session
                job.hls_session = session
                job.stream_url = hls_url
                default_order = list(range(start_seg, total_segments)) + list(range(0, start_seg))
                already_done = sum(arrays_done)
                if was_background:
                    pct = int(round((already_done / total_segments) * 100))
                    logger.info(
                        "[PROMOTED]  %s | background -> live HLS (%d/%d segs already done, %d%%)",
                        metadata_store.label(video_id),
                        already_done,
                        total_segments,
                        pct,
                    )
                else:
                    logger.info(
                        "[SEPARATE]  %s | starting live HLS from %s (%s, %d segs)",
                        metadata_store.label(video_id),
                        _fmt_duration(job.requested_start_ms),
                        _fmt_duration(duration_ms),
                        total_segments,
                    )
                return session

            def _pick_next_segment(session: HlsSession | None, exclude: set[int]) -> int | None:
                if session is not None:
                    while session.priority_queue:
                        cand = session.priority_queue.pop(0)
                        if cand not in exclude and not (arrays_done[cand] and (session.seg_done[cand] or cand in encode_scheduled)):
                            return cand
                    for cand in default_order:
                        if cand not in exclude and not (arrays_done[cand] and (session.seg_done[cand] or cand in encode_scheduled)):
                            return cand
                    return None
                for cand in range(total_segments):
                    if cand not in exclude and not arrays_done[cand]:
                        return cand
                return None

            def _peek_next_compute(session: HlsSession | None, exclude: set[int]) -> int | None:
                if session is not None:
                    for cand in session.priority_queue:
                        if cand not in exclude and not arrays_done[cand]:
                            return cand
                    for cand in default_order:
                        if cand not in exclude and not arrays_done[cand]:
                            return cand
                    return None
                for cand in range(total_segments):
                    if cand not in exclude and not arrays_done[cand]:
                        return cand
                return None

            async def _encode_and_commit_hls(
                session: HlsSession,
                k: int,
                s_k: int,
                e_k: int,
                elapsed_s: float,
            ) -> None:
                nonlocal init_written
                init_bytes, m4s_bytes = await asyncio.to_thread(
                    encode_fmp4_segment,
                    inst_full[:, s_k:e_k],
                    voc_full[:, s_k:e_k],
                    k,
                    s_k,
                )
                if not init_written:
                    init_part = session.init_path.with_name("init.mp4.part")
                    init_part.write_bytes(init_bytes)
                    os.replace(init_part, session.init_path)
                    session.init_ready.set()
                    init_written = True

                seg_file = session.seg_path(k)
                seg_part = seg_file.with_name(f"{seg_file.name}.part")
                seg_part.write_bytes(m4s_bytes)
                os.replace(seg_part, seg_file)

                session.seg_done[k] = True
                session.seg_ready_count += 1
                session.seg_events[k].set()

                if not job.first_ready_event.is_set():
                    job.status = "streaming"
                    job.first_ready_event.set()
                    ready_done = max(1, sum(arrays_done))
                    pct = int(round((ready_done / total_segments) * 100))
                    logger.info(
                        "[STREAMING] %s | playback ready in %.1fs (seg %d/%d, %d%%)",
                        metadata_store.label(video_id),
                        time.monotonic() - job_t0,
                        k + 1,
                        session.total_segments,
                        pct,
                    )

            async def _schedule_encode_if_needed(k: int, elapsed_s: float) -> None:
                session = _ensure_hls_attached()
                if session is None or session.seg_done[k] or k in encode_scheduled:
                    return
                s_k = k * HLS_SEG_SAMPLES
                e_k = min(total_samples, s_k + HLS_SEG_SAMPLES)
                encode_scheduled.add(k)
                task = asyncio.create_task(_encode_and_commit_hls(session, k, s_k, e_k, elapsed_s))
                encode_tasks.append(task)
                if not job.first_ready_event.is_set():
                    await task

            async def _run_segment_full(k: int) -> tuple[int, np.ndarray, np.ndarray, float]:
                async with global_semaphore:
                    t0 = time.monotonic()
                    inst_k, voc_k = await asyncio.to_thread(
                        separator_engine.separate_segment_arrays,
                        mix,
                        k,
                    )
                    return k, inst_k, voc_k, time.monotonic() - t0

            _ensure_hls_attached()
            if job.hls_session is None:
                logger.info(
                    "[PRELOAD]   %s | starting background pre-process (%s, %d segs)",
                    metadata_store.label(video_id),
                    _fmt_duration(duration_ms),
                    total_segments,
                )

            max_in_flight = max(1, separator_engine.worker_count)

            try:
                if max_in_flight == 1:
                    while True:
                        if job.cancel_event.is_set() and job.priority != "foreground" and not job.want_hls:
                            job.status = "cancelled"
                            job.error = None
                            if jobs.get(video_id) is job:
                                jobs.pop(video_id, None)
                            logger.info("[CANCELLED] %s | background pre-process cancelled", metadata_store.label(video_id))
                            return

                        session = _ensure_hls_attached()
                        if job.priority != "foreground":
                            can_continue = await _wait_for_background_turn(job, video_id)
                            if not can_continue:
                                job.status = "cancelled"
                                job.error = None
                                if jobs.get(video_id) is job:
                                    jobs.pop(video_id, None)
                                logger.info("[CANCELLED] %s | background pre-process cancelled while waiting", metadata_store.label(video_id))
                                return
                            session = _ensure_hls_attached()

                        k = _pick_next_segment(session, in_flight_compute)
                        if k is None:
                            break

                        s_k = k * HLS_SEG_SAMPLES
                        e_k = min(total_samples, s_k + HLS_SEG_SAMPLES)
                        elapsed_s = 0.0

                        if not arrays_done[k]:
                            if prefetched is not None and prefetched[0] == k:
                                prep = await prefetched[1]
                                prefetched = None
                            else:
                                if prefetched is not None:
                                    prefetched[1].cancel()
                                    await asyncio.gather(prefetched[1], return_exceptions=True)
                                    prefetched = None
                                prep = await asyncio.to_thread(separator_engine.prepare_segment_input, mix, k)

                            s_k, e_k, win_start, win_len, x_norm, mean, std = prep

                            # Overlap next segment's STFT with current segment's GPU inference.
                            next_k = _peek_next_compute(session, {k})
                            if next_k is not None:
                                prefetched = (
                                    next_k,
                                    asyncio.create_task(
                                        asyncio.to_thread(separator_engine.prepare_segment_input, mix, next_k)
                                    ),
                                )

                            t0 = time.monotonic()
                            async with global_semaphore:
                                raw_out = await asyncio.to_thread(separator_engine.run_inference, x_norm)
                            # Keep iSTFT reconstruction off the GPU semaphore so the next segment can start immediately.
                            inst_k, voc_k = await asyncio.to_thread(
                                separator_engine.reconstruct_segment,
                                mix, s_k, e_k, win_start, win_len, raw_out, mean, std,
                            )
                            elapsed_s = time.monotonic() - t0
                            inst_full[:, s_k:e_k] = inst_k
                            voc_full[:, s_k:e_k] = voc_k
                            arrays_done[k] = True

                        await _schedule_encode_if_needed(k, elapsed_s)
                        done_count = sum(arrays_done)
                        job.ready_segments = done_count
                        job.progress = round(done_count / total_segments, 3)
                        _log_progress_milestone(done_count)
                else:
                    while True:
                        if job.cancel_event.is_set() and job.priority != "foreground" and not job.want_hls and not compute_tasks:
                            job.status = "cancelled"
                            job.error = None
                            if jobs.get(video_id) is job:
                                jobs.pop(video_id, None)
                            logger.info("[CANCELLED] %s | background pre-process cancelled", metadata_store.label(video_id))
                            return

                        session = _ensure_hls_attached()
                        if job.priority != "foreground" and not compute_tasks:
                            can_continue = await _wait_for_background_turn(job, video_id)
                            if not can_continue:
                                job.status = "cancelled"
                                job.error = None
                                if jobs.get(video_id) is job:
                                    jobs.pop(video_id, None)
                                logger.info("[CANCELLED] %s | background pre-process cancelled while waiting", metadata_store.label(video_id))
                                return
                            session = _ensure_hls_attached()

                        # First satisfy any already-separated segments that need HLS encoding after promotion.
                        while session is not None:
                            enc_cand = _pick_next_segment(session, in_flight_compute)
                            if enc_cand is not None and arrays_done[enc_cand]:
                                await _schedule_encode_if_needed(enc_cand, 0.0)
                                continue
                            break

                        # Fill available worker slots when allowed to run.
                        if not (job.cancel_event.is_set() and job.priority != "foreground" and not job.want_hls):
                            while len(compute_tasks) < max_in_flight:
                                cand = _peek_next_compute(session, in_flight_compute)
                                if cand is None:
                                    break
                                in_flight_compute.add(cand)
                                t = asyncio.create_task(_run_segment_full(cand))
                                compute_tasks[t] = cand

                        if not compute_tasks:
                            break

                        done_tasks, _ = await asyncio.wait(
                            set(compute_tasks.keys()),
                            return_when=asyncio.FIRST_COMPLETED,
                        )
                        for dt in done_tasks:
                            k = compute_tasks.pop(dt)
                            in_flight_compute.discard(k)
                            _, inst_k, voc_k, elapsed_s = await dt
                            s_k = k * HLS_SEG_SAMPLES
                            e_k = min(total_samples, s_k + HLS_SEG_SAMPLES)
                            inst_full[:, s_k:e_k] = inst_k
                            voc_full[:, s_k:e_k] = voc_k
                            arrays_done[k] = True
                            await _schedule_encode_if_needed(k, elapsed_s)
                            done_count = sum(arrays_done)
                            job.ready_segments = done_count
                            job.progress = round(done_count / total_segments, 3)
                            _log_progress_milestone(done_count)

                if prefetched is not None:
                    prefetched[1].cancel()
                    await asyncio.gather(prefetched[1], return_exceptions=True)
                    prefetched = None

                if encode_tasks:
                    await asyncio.gather(*encode_tasks)
                    encode_tasks.clear()
            except BaseException:
                if prefetched is not None:
                    prefetched[1].cancel()
                    await asyncio.gather(prefetched[1], return_exceptions=True)
                    prefetched = None
                for ct in list(compute_tasks.keys()):
                    ct.cancel()
                if compute_tasks:
                    await asyncio.gather(*compute_tasks.keys(), return_exceptions=True)
                    compute_tasks.clear()
                for et in encode_tasks:
                    if not et.done():
                        et.cancel()
                if encode_tasks:
                    await asyncio.gather(*encode_tasks, return_exceptions=True)
                    encode_tasks.clear()
                raise

            part_path = cache_manager.part_path(video_id)
            final_path = cache_manager.cache_path(video_id)
            await asyncio.to_thread(mux_full_from_arrays, inst_full, voc_full, part_path, KARAOKE_FORMAT)
            mix = None
            inst_full = None
            voc_full = None
            cache_manager.atomic_commit(part_path, final_path)
            durations_cache[video_id] = duration_ms
            job.stream_url = f"/v1/stream/{video_id}"
            job.progress = 1.0
            job.status = "ready"
            job.error = None
            elapsed_total = max(0.01, time.monotonic() - job_t0)
            speed_x = (duration_ms / 1000.0) / elapsed_total
            file_bytes = final_path.stat().st_size
            cached_count, cached_bytes = cache_manager.cache_stats()
            if not title_task.done():
                try:
                    await asyncio.wait_for(asyncio.shield(title_task), timeout=0.5)
                except Exception:
                    pass
            session = job.hls_session
            verb = "cached" if session is not None else "pre-processed & cached"
            if session is not None:
                session.completed_at = time.monotonic()
                session.cleanup_task = asyncio.create_task(_schedule_hls_cleanup(video_id, session))
            logger.info(
                "[COMPLETE]  %s | %s %s (%s %s) in %.1fs (%.1fx realtime) | cache: %d tracks (%.1f MB)",
                metadata_store.label(video_id),
                verb,
                _fmt_duration(duration_ms),
                _fmt_size(file_bytes),
                KARAOKE_FORMAT,
                elapsed_total,
                speed_x,
                cached_count,
                cached_bytes / (1024 * 1024),
            )
    except Exception as exc:
        logger.error("[FAILED]    %s | %s", metadata_store.label(video_id), exc)
        job.status = "failed"
        job.error = str(exc)
        session = job.hls_session
        if session is not None:
            session.error = str(exc)
            session.init_ready.set()
            for ev in session.seg_events:
                ev.set()
        cache_manager.part_path(video_id).unlink(missing_ok=True)
    finally:
        mix = None
        inst_full = None
        voc_full = None
        if upload_path is not None:
            upload_path.unlink(missing_ok=True)
        session = job.hls_session
        if session is not None and job.status != "ready":
            session.init_ready.set()
            for ev in session.seg_events:
                ev.set()
        job.first_ready_event.set()
        if job.counted_as_foreground:
            job.counted_as_foreground = False
            _exit_foreground()
        _release_bg_slot(video_id)
        job.finished_at = time.monotonic()
        job.done_event.set()
        _prune_state()


async def _run_separation_job(video_id: str, upload_path: Path, job: JobState) -> None:
    lock = _get_lock(video_id)
    is_fg = job.priority == "foreground"
    if is_fg:
        _enter_foreground()
    try:
        async with lock:
            existing = cache_manager.get_if_cached(video_id)
            if existing is not None:
                job.duration_ms = durations_cache.get(video_id) or await asyncio.to_thread(probe_duration_ms, existing)
                durations_cache[video_id] = job.duration_ms
                job.progress = 1.0
                job.status = "ready"
                job.error = None
                return

            part_path = cache_manager.part_path(video_id)
            final_path = cache_manager.cache_path(video_id)
            job.status = "queued"
            job.progress = 0.0

            async with global_semaphore:
                job.status = "processing"
                job_t0 = time.monotonic()
                last_logged_bucket = 0
                loop = asyncio.get_running_loop()
                asyncio.create_task(metadata_store.ensure_label(video_id))

                def on_progress(frac: float) -> None:
                    nonlocal last_logged_bucket
                    f = max(0.0, min(1.0, float(frac)))
                    loop.call_soon_threadsafe(setattr, job, "progress", round(f, 3))
                    bucket = int(f * 5) * 20
                    if 20 <= bucket < 100 and bucket > last_logged_bucket:
                        last_logged_bucket = bucket
                        logger.info("[SEPARATE]  %s | %s", metadata_store.label(video_id), _progress_bar(f))

                logger.info("[SEPARATE]  %s | starting (%s, %s)", metadata_store.label(video_id), KARAOKE_BACKEND, KARAOKE_FORMAT)
                duration_ms = await asyncio.to_thread(
                    separator_engine.separate_to_4ch,
                    upload_path,
                    part_path,
                    on_progress,
                )
                cache_manager.atomic_commit(part_path, final_path)
                durations_cache[video_id] = duration_ms
                metadata_store.record(video_id, duration_ms=duration_ms)
                job.duration_ms = duration_ms
                job.progress = 1.0
                job.status = "ready"
                job.error = None
                elapsed_total = max(0.01, time.monotonic() - job_t0)
                speed_x = (duration_ms / 1000.0) / elapsed_total
                cached_count, cached_bytes = cache_manager.cache_stats()
                logger.info(
                    "[COMPLETE]  %s | cached %s (%s %s) in %.1fs (%.1fx realtime) | cache: %d tracks (%.1f MB)",
                    metadata_store.label(video_id),
                    _fmt_duration(duration_ms),
                    _fmt_size(final_path.stat().st_size),
                    KARAOKE_FORMAT,
                    elapsed_total,
                    speed_x,
                    cached_count,
                    cached_bytes / (1024 * 1024),
                )
    except Exception as exc:
        logger.error("[FAILED]    %s | %s", metadata_store.label(video_id), exc)
        job.status = "failed"
        job.error = str(exc)
        cache_manager.part_path(video_id).unlink(missing_ok=True)
    finally:
        if is_fg:
            _exit_foreground()
        upload_path.unlink(missing_ok=True)
        job.finished_at = time.monotonic()
        job.done_event.set()
        _prune_state()


async def _save_upload_to_temp(request: Request) -> Path:
    fd, tmp_name = tempfile.mkstemp(prefix="karaoke_upload_", suffix=".bin")
    tmp_path = Path(tmp_name)
    os.close(fd)
    try:
        content_type = (request.headers.get("content-type") or "").lower()
        if content_type.startswith("multipart/form-data"):
            form = await request.form()
            upload = form.get("file")
            if upload is None or not hasattr(upload, "read"):
                raise HTTPException(
                    status_code=status.HTTP_400_BAD_REQUEST,
                    detail="Multipart upload must include a 'file' field",
                )
            total = 0
            with tmp_path.open("wb") as out:
                while True:
                    chunk = await upload.read(64 * 1024)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > MAX_UPLOAD_BYTES:
                        raise HTTPException(
                            status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
                            detail=f"Upload exceeds limit of {MAX_UPLOAD_MB:.0f} MB",
                        )
                    out.write(chunk)
            if total == 0:
                raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="Uploaded file is empty")
        else:
            total = 0
            with tmp_path.open("wb") as out:
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    total += len(chunk)
                    if total > MAX_UPLOAD_BYTES:
                        raise HTTPException(
                            status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
                            detail=f"Upload exceeds limit of {MAX_UPLOAD_MB:.0f} MB",
                        )
                    out.write(chunk)
            if total == 0:
                raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="Request body is empty")
        return tmp_path
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


@asynccontextmanager
async def lifespan(_: FastAPI):
    global global_semaphore
    _sweep_orphaned_temp_files()
    await asyncio.to_thread(separator_engine.initialize)
    global_semaphore = asyncio.Semaphore(max(MAX_CONCURRENT_JOBS, separator_engine.worker_count))
    cached_count, cached_bytes = cache_manager.cache_stats()
    workers = separator_engine.worker_count
    worker_label = f"{workers} worker" if workers == 1 else f"{workers} workers"
    logger.info(
        "[SERVER]    Ready on :%d | backend=%s | device=%s (%s) | format=%s | cache=%d tracks (%.1f MB / %.1f GB)",
        PORT,
        KARAOKE_BACKEND,
        separator_engine.active_device.upper(),
        worker_label,
        KARAOKE_FORMAT,
        cached_count,
        cached_bytes / (1024 * 1024),
        MAX_CACHE_GB,
    )
    yield
    logger.info("[SERVER]    Shutting down")
    for session in list(hls_sessions.values()):
        session.cleanup()
    hls_sessions.clear()


app = FastAPI(title="BitChord Karaoke Server", version=str(API_VERSION), lifespan=lifespan)


@app.get("/v1/health", dependencies=[Depends(verify_auth)])
async def health():
    cached_count, cached_bytes = cache_manager.cache_stats()
    active_jobs = sum(1 for st in jobs.values() if not st.done_event.is_set())
    return {
        "status": "ok",
        "backend": KARAOKE_BACKEND,
        "format": KARAOKE_FORMAT,
        "device": separator_engine.active_device,
        "providers": separator_engine.active_providers,
        "model": separator_engine.active_model_label,
        "inference_workers": separator_engine.worker_count,
        "avg_seg_ms": separator_engine.avg_seg_ms,
        "cached_tracks": cached_count,
        "cache_used_mb": round(cached_bytes / (1024 * 1024), 1),
        "max_cache_gb": MAX_CACHE_GB,
        "active_jobs": active_jobs,
        "queued_preloads": len(_bg_queue),
        "active_hls_sessions": len(hls_sessions),
        "version": API_VERSION,
    }


@app.head("/v1/stream/{video_id}", dependencies=[Depends(verify_auth)])
async def stream_head(
    video_id: str,
    x_track_title: str | None = Header(default=None, alias="X-Track-Title"),
    x_track_artist: str | None = Header(default=None, alias="X-Track-Artist"),
):
    vid = _safe_video_id(video_id)
    metadata_store.record(vid, title=x_track_title, artist=x_track_artist)
    path = cache_manager.get_if_cached(vid)
    if path is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Track not cached")
    cache_manager.touch(path)
    size = path.stat().st_size
    return Response(
        status_code=status.HTTP_200_OK,
        headers={
            "Content-Length": str(size),
            "Accept-Ranges": "bytes",
            "Content-Type": cache_manager.media_type,
        },
    )


@app.get("/v1/stream/{video_id}", dependencies=[Depends(verify_auth)])
async def stream_get(
    video_id: str,
    range_header: str | None = Header(default=None, alias="Range"),
    x_track_title: str | None = Header(default=None, alias="X-Track-Title"),
    x_track_artist: str | None = Header(default=None, alias="X-Track-Artist"),
):
    vid = _safe_video_id(video_id)
    metadata_store.record(vid, title=x_track_title, artist=x_track_artist)
    path = cache_manager.get_if_cached(vid)
    if path is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Track not cached")
    cache_manager.touch(path)
    file_size = path.stat().st_size

    if range_header:
        try:
            start, end = parse_range_header(range_header, file_size)
        except InvalidRangeError as exc:
            raise HTTPException(
                status_code=status.HTTP_416_REQUESTED_RANGE_NOT_SATISFIABLE,
                detail=str(exc),
                headers={"Content-Range": f"bytes */{file_size}"},
            ) from exc
        if start == 0:
            dur_ms = durations_cache.get(vid) or metadata_store.duration_ms(vid)
            _log_playing_async(vid, "cached", _fmt_cached_detail(dur_ms, file_size))
        content_length = end - start + 1
        return StreamingResponse(
            iter_file_range(path, start, end),
            status_code=status.HTTP_206_PARTIAL_CONTENT,
            media_type=cache_manager.media_type,
            headers={
                "Accept-Ranges": "bytes",
                "Content-Range": f"bytes {start}-{end}/{file_size}",
                "Content-Length": str(content_length),
            },
        )

    dur_ms = durations_cache.get(vid) or metadata_store.duration_ms(vid)
    _log_playing_async(vid, "cached", _fmt_cached_detail(dur_ms, file_size))
    return StreamingResponse(
        iter_file_range(path, 0, file_size - 1),
        status_code=status.HTTP_200_OK,
        media_type=cache_manager.media_type,
        headers={
            "Accept-Ranges": "bytes",
            "Content-Length": str(file_size),
        },
    )


@app.post("/v1/separate/{video_id}", dependencies=[Depends(verify_auth)])
async def separate_track(
    video_id: str,
    request: Request,
    prefer: str | None = Header(default=None, alias="Prefer"),
    x_track_title: str | None = Header(default=None, alias="X-Track-Title"),
    x_track_artist: str | None = Header(default=None, alias="X-Track-Artist"),
    async_mode: bool = False,
    stream: bool = False,
    start_ms: int = 0,
    priority: str = "foreground",
    keep: str | None = None,
):
    vid = _safe_video_id(video_id)
    metadata_store.record(vid, title=x_track_title, artist=x_track_artist)
    job_priority = "background" if priority.lower().strip() == "background" else "foreground"
    full_stream_url = f"/v1/stream/{vid}"
    hls_url = f"/v1/hls/{vid}/index.m3u8"

    # Fast cache hit before reading body.
    existing = cache_manager.get_if_cached(vid)
    if existing is not None:
        cache_manager.touch(existing)
        duration_ms = durations_cache.get(vid) or await asyncio.to_thread(probe_duration_ms, existing)
        durations_cache[vid] = duration_ms
        return {
            "videoId": vid,
            "status": "ready",
            "streamUrl": full_stream_url,
            "durationMs": duration_ms,
        }

    want_async = async_mode or (prefer is not None and "respond-async" in prefer.lower()) or (
        request.query_params.get("async", "").lower() in ("1", "true", "yes")
    )
    want_stream = stream and KARAOKE_BACKEND == "scnet_q8"

    # Deduplicate if an in-flight job already exists for this videoId.
    active_job = jobs.get(vid)
    if active_job is not None and not active_job.done_event.is_set():
        # Promote an in-flight background pre-process job immediately if foreground requests it.
        if job_priority == "foreground":
            _promote_job_to_foreground(vid, active_job, want_hls=want_stream, start_ms=start_ms)
        if want_stream:
            active_hls = active_job.hls_session
            if active_hls is not None:
                target_seg = max(0, min(int((max(0, start_ms) / 1000.0) * SAMPLE_RATE) // HLS_SEG_SAMPLES, active_hls.total_segments - 1))
                active_hls.prioritize(target_seg)
                if active_hls.seg_done[target_seg]:
                    return {
                        "videoId": vid,
                        "status": "streaming",
                        "streamUrl": hls_url,
                        "durationMs": active_hls.duration_ms,
                    }
            if want_async:
                return JSONResponse(
                    status_code=status.HTTP_202_ACCEPTED,
                    content={"videoId": vid, "status": active_job.status, "streamUrl": hls_url},
                )
            await active_job.first_ready_event.wait()
            active_hls = active_job.hls_session
            if active_hls is not None:
                target_seg = max(0, min(int((max(0, start_ms) / 1000.0) * SAMPLE_RATE) // HLS_SEG_SAMPLES, active_hls.total_segments - 1))
                await active_hls.seg_events[target_seg].wait()
                if active_hls.error:
                    raise HTTPException(status_code=status.HTTP_500_INTERNAL_SERVER_ERROR, detail=active_hls.error)
                return {
                    "videoId": vid,
                    "status": "streaming",
                    "streamUrl": hls_url,
                    "durationMs": active_hls.duration_ms,
                }
            if active_job.status == "ready":
                return {
                    "videoId": vid,
                    "status": "ready",
                    "streamUrl": full_stream_url,
                    "durationMs": active_job.duration_ms,
                }
            raise HTTPException(
                status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
                detail=active_job.error or "Separation failed",
            )
        if want_async:
            return JSONResponse(
                status_code=status.HTTP_202_ACCEPTED,
                content={"videoId": vid, "status": active_job.status, "streamUrl": active_job.stream_url or full_stream_url},
            )
        await active_job.done_event.wait()
        if active_job.status == "ready":
            return {
                "videoId": vid,
                "status": "ready",
                "streamUrl": full_stream_url,
                "durationMs": active_job.duration_ms,
            }
        raise HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail=active_job.error or "Separation failed",
        )

    upload_path = await _save_upload_to_temp(request)

    # Re-check cache after upload completed.
    existing = cache_manager.get_if_cached(vid)
    if existing is not None:
        upload_path.unlink(missing_ok=True)
        cache_manager.touch(existing)
        duration_ms = durations_cache.get(vid) or await asyncio.to_thread(probe_duration_ms, existing)
        durations_cache[vid] = duration_ms
        return {
            "videoId": vid,
            "status": "ready",
            "streamUrl": full_stream_url,
            "durationMs": duration_ms,
        }

    # Re-check in-flight job after upload completed (prevents duplicate tasks on race).
    active_job = jobs.get(vid)
    if active_job is not None and not active_job.done_event.is_set():
        upload_path.unlink(missing_ok=True)
        if job_priority == "foreground":
            _promote_job_to_foreground(vid, active_job, want_hls=want_stream, start_ms=start_ms)
        job = active_job
    elif KARAOKE_BACKEND == "scnet_q8" and (want_stream or job_priority == "background"):
        if job_priority == "background":
            keep_ids: set[str] | None = None
            if keep is not None and keep.strip():
                keep_ids = set()
                for raw_id in keep.split(","):
                    cleaned = raw_id.strip()
                    if not cleaned:
                        continue
                    try:
                        keep_ids.add(validate_video_id(cleaned))
                    except InvalidVideoIdError:
                        continue
            _prune_background_jobs(vid, keep_ids)
            _enqueue_bg_job(vid)
        job = JobState(
            status="queued",
            progress=0.0,
            stream_url=hls_url if want_stream else full_stream_url,
            priority=job_priority,
            want_hls=want_stream,
            requested_start_ms=max(0, start_ms),
        )
        jobs[vid] = job
        asyncio.create_task(_run_scnet_job(vid, upload_path, job))
    else:
        job = JobState(status="queued", progress=0.0, stream_url=full_stream_url, priority=job_priority)
        jobs[vid] = job
        asyncio.create_task(_run_separation_job(vid, upload_path, job))

    if want_async:
        return JSONResponse(
            status_code=status.HTTP_202_ACCEPTED,
            content={
                "videoId": vid,
                "status": job.status,
                "streamUrl": hls_url if want_stream else (job.stream_url or full_stream_url),
            },
        )

    if want_stream:
        await job.first_ready_event.wait()
        session = job.hls_session
        if session is not None:
            target_seg = max(0, min(int((max(0, start_ms) / 1000.0) * SAMPLE_RATE) // HLS_SEG_SAMPLES, session.total_segments - 1))
            await session.seg_events[target_seg].wait()
            if session.error:
                raise HTTPException(status_code=status.HTTP_500_INTERNAL_SERVER_ERROR, detail=session.error)
            return {
                "videoId": vid,
                "status": "streaming",
                "streamUrl": hls_url,
                "durationMs": session.duration_ms,
            }

    await job.done_event.wait()
    if job.status == "ready":
        return {
            "videoId": vid,
            "status": "ready",
            "streamUrl": full_stream_url,
            "durationMs": job.duration_ms,
        }
    raise HTTPException(
        status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
        detail=job.error or "Separation failed",
    )


@app.get("/v1/status/{video_id}", dependencies=[Depends(verify_auth)])
async def get_status(video_id: str):
    vid = _safe_video_id(video_id)
    if cache_manager.get_if_cached(vid) is not None:
        return {
            "status": "ready",
            "progress": 1.0,
            "streamUrl": f"/v1/stream/{vid}",
            "error": None,
        }
    job = jobs.get(vid)
    if job is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Unknown track")
    return {
        "status": job.status,
        "progress": job.progress,
        "streamUrl": job.stream_url,
        "readySegments": job.ready_segments,
        "totalSegments": job.total_segments,
        "error": job.error,
    }


@app.get("/v1/hls/{video_id}/index.m3u8", dependencies=[Depends(verify_auth)])
async def hls_playlist(video_id: str):
    vid = _safe_video_id(video_id)
    session = hls_sessions.get(vid)
    if session is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="No active HLS session for track")
    pct = int(round((session.seg_ready_count / max(1, session.total_segments)) * 100))
    _log_playing_async(vid, "hls", f"live HLS stream ({_fmt_duration(session.duration_ms)}, {pct}% ready)")
    return PlainTextResponse(
        content=render_m3u8(session),
        media_type="application/vnd.apple.mpegurl",
        headers={"Cache-Control": "no-cache"},
    )


@app.get("/v1/hls/{video_id}/init.mp4", dependencies=[Depends(verify_auth)])
async def hls_init_segment(video_id: str):
    vid = _safe_video_id(video_id)
    session = hls_sessions.get(vid)
    if session is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="No active HLS session for track")
    try:
        await asyncio.wait_for(session.init_ready.wait(), timeout=60.0)
    except asyncio.TimeoutError as exc:
        raise HTTPException(status_code=status.HTTP_504_GATEWAY_TIMEOUT, detail="Timed out waiting for init segment") from exc
    if session.error or not session.init_path.is_file():
        raise HTTPException(status_code=status.HTTP_500_INTERNAL_SERVER_ERROR, detail=session.error or "init.mp4 unavailable")
    return Response(
        content=session.init_path.read_bytes(),
        media_type="video/mp4",
        headers={"Cache-Control": "public, max-age=3600"},
    )


@app.get("/v1/hls/{video_id}/seg_{seg_index}.m4s", dependencies=[Depends(verify_auth)])
async def hls_media_segment(video_id: str, seg_index: str):
    vid = _safe_video_id(video_id)
    session = hls_sessions.get(vid)
    if session is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="No active HLS session for track")
    try:
        idx = int(seg_index)
    except ValueError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="Invalid segment index") from exc
    if not (0 <= idx < session.total_segments):
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Segment out of range")

    if not session.seg_done[idx]:
        session.prioritize(idx)
        try:
            await asyncio.wait_for(session.seg_events[idx].wait(), timeout=60.0)
        except asyncio.TimeoutError as exc:
            raise HTTPException(status_code=status.HTTP_504_GATEWAY_TIMEOUT, detail=f"Timed out waiting for segment {idx}") from exc

    seg_file = session.seg_path(idx)
    if session.error or not seg_file.is_file():
        raise HTTPException(status_code=status.HTTP_500_INTERNAL_SERVER_ERROR, detail=session.error or "Segment unavailable")
    return Response(
        content=seg_file.read_bytes(),
        media_type="audio/mp4",
        headers={"Cache-Control": "public, max-age=3600"},
    )


@app.delete("/v1/preload/{video_id}", status_code=status.HTTP_204_NO_CONTENT, dependencies=[Depends(verify_auth)])
async def cancel_preload(video_id: str):
    vid = _safe_video_id(video_id)
    job = jobs.get(vid)
    if (
        job is not None
        and not job.done_event.is_set()
        and job.priority == "background"
        and not job.want_hls
    ):
        logger.info("[CANCELLED] %s | background preload cancelled by client", metadata_store.label(vid))
        job.cancel_event.set()
        _release_bg_slot(vid)
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@app.delete("/v1/cache/{video_id}", status_code=status.HTTP_204_NO_CONTENT, dependencies=[Depends(verify_auth)])
async def delete_cache(video_id: str):
    vid = _safe_video_id(video_id)
    lbl = metadata_store.label(vid)
    old_session = hls_sessions.pop(vid, None)
    if old_session is not None:
        old_session.cleanup()
    cache_manager.delete_cached(vid)
    metadata_store.delete(vid)
    durations_cache.pop(vid, None)
    jobs.pop(vid, None)
    _last_playing_log.pop((vid, "cached"), None)
    _last_playing_log.pop((vid, "hls"), None)
    logger.info("[CACHE]     Deleted %s", lbl)
    return Response(status_code=status.HTTP_204_NO_CONTENT)
