# BitChord Karaoke Server

Standalone Dockerized HTTP service for offloaded 4-channel dual-stem vocal separation on low-spec Android TV / Google TV / Fire TV devices.

- **Ch 0–1**: Instrumental (L/R), computed via phase-exact `mix - vocals`
- **Ch 2–3**: Vocals (L/R)
- **Cached full track**: 4-channel Opus in OGG (`-mapping_family 1`, 256 kbps, `-compression_level 5`) or 4-channel FLAC (`KARAOKE_FORMAT=flac`)
- **Live partial streaming**: Lossless 16-bit 4-channel quad FLAC CMAF fMP4 HLS segments (`6.0 s` exact at `44.1 kHz`, zero priming/overlap) so playback starts after the first segment finishes
- **GPU & CPU acceleration**: Builds with `onnxruntime-gpu[cuda,cudnn]` (CUDA 12 + cuDNN 9) by default (`ENABLE_CUDA=1`) and automatically falls back to a pre-warmed multi-worker CPU session pool when no GPU is available
- **Clean, readable logs**: Suppresses uvicorn access-log polling spam and prints aligned `[MODEL]`, `[ENGINE]`, `[SERVER]`, `[PLAYING]`, `[SEPARATE]`, `[PRELOAD]`, `[STREAMING]`, `[PROMOTED]`, `[CANCELLED]`, `[COMPLETE]`, `[FAILED]`, and `[CACHE]` events with track titles, progress bars, and ETAs

## Quick Start

```bash
cd bitchord-karaoke-server
docker compose up -d --build
curl -s http://localhost:8765/v1/health
```

For CPU-only hosts without NVIDIA drivers/runtime, build with:

```bash
docker compose build --build-arg ENABLE_CUDA=0
```

On first boot, `stems_scnet_q8.onnx` (`26,844,182` bytes) is automatically downloaded into `./models/` and verified against SHA-256 `2b7ea1b451dc18a4c51d25ffbd4e4b3d4570bd9a1798425ba421f05b29abede5`.

## Environment Variables

| Variable | Default | Description |
| --- | --- | --- |
| `KARAOKE_BACKEND` | `scnet_q8` | `scnet_q8` (default ONNX) or `demucs` (optional `htdemucs`) |
| `KARAOKE_FORMAT` | `opus` | `opus` (4-ch `.ogg`, 256 kbps) or `flac` (4-ch `.flac`) |
| `KARAOKE_DEVICE` | `auto` | `auto` (use CUDA when available, else CPU pool), `cuda`, or `cpu` |
| `INFERENCE_WORKERS` | `0` | CPU session pool size (`0` = auto `min(3, max(1, cpus // 3))`; CUDA uses `1`) |
| `GPU_MEM_LIMIT_MB` | `2560` | CUDA arena memory cap in MB (`kSameAsRequested`) |
| `ORT_THREADS` | `4` | ONNX Runtime intra-op threads per session |
| `MAX_CACHE_GB` | `10` | LRU cache size limit for `/cache` |
| `MAX_UPLOAD_MB` | `100` | Maximum accepted upload body size (`413` if exceeded) |
| `RESOLVE_TRACK_TITLES` | `1` | Resolve missing 11-char YouTube titles via oEmbed for readable logs (`0` disables) |
| `KARAOKE_API_TOKEN` | `""` | Optional Bearer token required on all `/v1/*` routes |
| `PORT` | `8765` | HTTP listening port |

## API Contract

All `/v1/*` routes accept optional `X-Track-Title` and `X-Track-Artist` (UTF-8 URL-encoded) headers on `/v1/stream/{videoId}` and `/v1/separate/{videoId}` for human-readable logging, persisted to `/cache/.metadata.json` (excluded from cache size/eviction).

- `GET /v1/health` — `status`, `backend`, `format`, `device`, `providers`, `inference_workers`, `avg_seg_ms`, `cached_tracks`, `cache_used_mb`, `max_cache_gb`, `active_jobs`, `active_hls_sessions`, `version`
- `HEAD /v1/stream/{videoId}` — cache probe (`200` with `Content-Length`, `Accept-Ranges`, `Content-Type` or `404`)
- `GET /v1/stream/{videoId}` — `200 OK` / `206 Partial Content` byte-range streaming
- `POST /v1/separate/{videoId}` — raw binary or `multipart/form-data` (`file`)
  - `?stream=true&start_ms=<ms>`: enable sequential CMAF fMP4 HLS output starting at `start_ms`
  - `?priority=background`: silently pre-process upcoming queued tracks (yields to foreground; automatically promoted to live HLS with zero duplicate work if requested mid-job)
  - `Prefer: respond-async` / `?async=true`: returns `202 Accepted` immediately; poll `/v1/status/{videoId}`
- `GET /v1/status/{videoId}` — job status (`queued` | `processing` | `streaming` | `ready` | `failed` | `cancelled`), `progress`, `readySegments`, `totalSegments`, `streamUrl`, `error`
- `GET /v1/hls/{videoId}/index.m3u8` — VOD HLS playlist for an active separation job
- `GET /v1/hls/{videoId}/init.mp4` — shared CMAF fMP4 initialization segment
- `GET /v1/hls/{videoId}/seg_{index}.m4s` — lossless 6 s 4-channel quad FLAC segment (waits if still generating and prioritizes ahead)
- `DELETE /v1/cache/{videoId}` — deletes cached track and metadata (`204 No Content`)

## Networking & HTTPS

- **LAN / Emulator**: Point BitChord TV Settings → Karaoke Server to `http://<docker-host-lan-ip>:8765` (or `http://10.0.2.2:8765` from the Android Emulator). BitChord TV also auto-discovers servers on the LAN/emulator/mDNS.
- **Recommended HTTPS**: Terminate TLS in front of port `8765` with [Tailscale Serve](https://tailscale.com/kb/1312/serve) or [Caddy](https://caddyserver.com/) and set `KARAOKE_API_TOKEN`.
