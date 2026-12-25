"""Disk cache with videoId validation, atomic commit, LRU eviction, and HTTP Range streaming."""

from __future__ import annotations

import logging
import os
import re
from pathlib import Path
from typing import AsyncIterator

logger = logging.getLogger("karaoke.cache")

VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_.-]{1,128}$")
STREAM_CHUNK_BYTES = 64 * 1024


class InvalidVideoIdError(ValueError):
    """Raised when a videoId fails path-safety validation."""


class InvalidRangeError(ValueError):
    """Raised when an HTTP Range header cannot be satisfied."""


def validate_video_id(video_id: str) -> str:
    if not video_id or not VIDEO_ID_RE.match(video_id) or ".." in video_id:
        raise InvalidVideoIdError(f"Invalid videoId: {video_id!r}")
    return video_id


class CacheManager:
    """Manages cached 4-channel dual-stem files under cache_dir with LRU eviction."""

    def __init__(self, cache_dir: str | Path, max_cache_gb: float = 10.0, audio_format: str = "opus"):
        self.cache_dir = Path(cache_dir).resolve()
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self.max_bytes = max(1, int(max_cache_gb * (1024**3)))
        self.audio_format = audio_format.lower().strip()
        if self.audio_format not in ("opus", "flac"):
            raise ValueError(f"Unsupported KARAOKE_FORMAT: {audio_format!r} (expected 'opus' or 'flac')")

    @property
    def extension(self) -> str:
        return ".flac" if self.audio_format == "flac" else ".ogg"

    @property
    def media_type(self) -> str:
        return "audio/flac" if self.audio_format == "flac" else "audio/ogg"

    def cache_path(self, video_id: str) -> Path:
        safe_id = validate_video_id(video_id)
        candidate = (self.cache_dir / f"{safe_id}{self.extension}").resolve()
        if candidate.parent != self.cache_dir:
            raise InvalidVideoIdError(f"Resolved path escapes cache directory: {video_id!r}")
        return candidate

    def part_path(self, video_id: str) -> Path:
        final = self.cache_path(video_id)
        return final.with_name(f"{final.name}.part")

    def get_if_cached(self, video_id: str) -> Path | None:
        path = self.cache_path(video_id)
        if path.is_file() and path.stat().st_size > 0:
            return path
        return None

    def touch(self, path: Path) -> None:
        """Update access/modification timestamps so LRU works on noatime/relatime mounts."""
        try:
            os.utime(path, None)
        except OSError:
            pass

    def atomic_commit(self, part_path: Path, final_path: Path) -> None:
        os.replace(part_path, final_path)
        self.touch(final_path)
        self.evict_lru(protect=final_path)

    def evict_lru(self, protect: Path | None = None) -> int:
        entries: list[tuple[float, int, Path]] = []
        total = 0
        for entry in self.cache_dir.iterdir():
            if not entry.is_file():
                continue
            if entry.suffix not in (".ogg", ".flac"):
                continue
            try:
                st = entry.stat()
            except OSError:
                continue
            total += st.st_size
            # Use max(atime, mtime) so touch() guarantees MRU ordering across mount options.
            lru_ts = max(st.st_atime, st.st_mtime)
            entries.append((lru_ts, st.st_size, entry))

        if total <= self.max_bytes:
            return 0

        entries.sort(key=lambda item: item[0])
        removed = 0
        for _, size, path in entries:
            if total <= self.max_bytes:
                break
            if protect is not None and path.resolve() == protect.resolve():
                continue
            try:
                path.unlink(missing_ok=True)
                total -= size
                removed += 1
                logger.info(
                    "[CACHE]     Evicted %s (%.1f MB) to stay within %.1f GB limit",
                    path.name,
                    size / (1024 * 1024),
                    self.max_bytes / (1024**3),
                )
            except OSError as exc:
                logger.warning("Failed to evict %s: %s", path.name, exc)
        return removed

    def cache_stats(self) -> tuple[int, int]:
        """Return (cached_track_count, total_bytes) in a single directory scan."""
        count = 0
        total_bytes = 0
        for entry in self.cache_dir.iterdir():
            if not entry.is_file() or entry.suffix not in (".ogg", ".flac"):
                continue
            try:
                size = entry.stat().st_size
            except OSError:
                continue
            if size > 0:
                count += 1
                total_bytes += size
        return count, total_bytes

    def count_cached(self) -> int:
        return self.cache_stats()[0]

    def delete_cached(self, video_id: str) -> bool:
        path = self.cache_path(video_id)
        part = self.part_path(video_id)
        existed = False
        if path.exists():
            path.unlink(missing_ok=True)
            existed = True
        if part.exists():
            part.unlink(missing_ok=True)
        return existed


def parse_range_header(range_header: str, file_size: int) -> tuple[int, int]:
    """Parse an RFC 7233 single byte range header against file_size."""
    if file_size <= 0:
        raise InvalidRangeError("File is empty")
    raw = range_header.strip()
    if not raw.lower().startswith("bytes="):
        raise InvalidRangeError(f"Unsupported range unit: {range_header!r}")
    spec = raw[6:].strip()
    if "," in spec:
        raise InvalidRangeError("Multiple byte ranges are not supported")
    if "-" not in spec:
        raise InvalidRangeError(f"Malformed byte range: {range_header!r}")

    start_s, end_s = spec.split("-", 1)
    start_s = start_s.strip()
    end_s = end_s.strip()

    try:
        if start_s == "":
            # Suffix range: bytes=-N
            suffix = int(end_s)
            if suffix <= 0:
                raise InvalidRangeError("Suffix length must be positive")
            start = max(0, file_size - suffix)
            end = file_size - 1
        elif end_s == "":
            # Open-ended range: bytes=N-
            start = int(start_s)
            if start < 0 or start >= file_size:
                raise InvalidRangeError("Range start out of bounds")
            end = file_size - 1
        else:
            start = int(start_s)
            end = int(end_s)
            if start < 0 or end < start or start >= file_size:
                raise InvalidRangeError("Range bounds invalid")
            end = min(end, file_size - 1)
    except ValueError as exc:
        raise InvalidRangeError(f"Invalid range numbers: {range_header!r}") from exc

    return start, end


async def iter_file_range(path: Path, start: int, end: int) -> AsyncIterator[bytes]:
    """Yield [start, end] inclusive bytes from path in 64 KiB chunks."""
    remaining = end - start + 1
    with path.open("rb") as fh:
        fh.seek(start)
        while remaining > 0:
            chunk = fh.read(min(STREAM_CHUNK_BYTES, remaining))
            if not chunk:
                break
            remaining -= len(chunk)
            yield chunk
