# BitChord Karaoke Guest Web

Standalone **Node.js + Fastify 5 + React 19 + Vite + Tailwind CSS v4** companion web app sitting beside `bitchord-karaoke-server`.

Android TV does **zero** HTTP hosting and **zero** search/lyrics scraping—it only opens one lightweight outbound WebSocket (`/ws/tv`) to this server, displays the QR code, and accepts **Add to Queue** and **Play Next** commands only.

## Features

- **Real Karaoke-Machine Guest Permissions & Owner-Only Controls**: Guests can search, browse, preview songs/lyrics, **Add to Queue**, and **Play Next** — with no global host controls and no `previous` button. Only the device that queued a song can control its playback (**play/pause**, **restart**, **skip**, **vocal level / karaoke toggle**, and **remove** its own upcoming request).
- **Persistent Guest Auth & Local DB**: Per-device Bearer/cookie session tokens (SHA-256 hashed in `guest-db.json` under `DATA_DIR` / `/app/data`) persist guest identity, queue ownership, Play Next trackers, song history, and room popularity across restarts.
- **Configurable Consume-All-First Play Next Limits**: Respects the TV host's `playNextLimit` (`1`–`5`). Once a guest uses their allowance, all of their pending Play Next songs must finish playing (or be removed) before more Play Next slots unlock. Enforced uniformly on the server, lists, preview sheet, and queue views.
- **Personalized Per-Guest Recommendations**:
  - *Picked for `<Name>` / You* — seeded from each guest's own queued and sung song history (`guestHistory`), cached per guest and deduplicated against history and live queue.
  - *Most Popular* — blends room-wide hits (weighted by plays, requests, and unique guests) with live YouTube Music charts & trending (`FEmusic_charts` + `FEmusic_explore`).
  - *Sing Again* — quick access to songs the guest has previously queued or sung.
  - *Suggested for This Room & More Like Now Playing* — exact port of `PlaylistSuggestions.kt` (newest queued track + 2 random earlier seeds → parallel YouTube Music radio stations → round-robin merge, skipping videos/podcasts and deduplicating by ID and `title|artist`).
- **Full-Screen Now Playing Modal & Search/Browse Parity**: BitChord-styled full-screen Now Playing modal (Player · Lyrics · Queue), 2-column mood/genre tile grid in **Search**, and swipeable song columns, square album/playlist carousels, and circular artist carousels with drill-down detail views.
- **Apple Music–Style Preview Sheet**: Tap any song to listen to a local **30-second audio preview** (via iTunes Search API with YouTube audio clip fallback, never interrupting TV) alongside synced **Lyrics Preview** with `Word-Synced` / `Synced` / `Plain` badges.
- **Live Synced Lyrics Companion**: 60 fps interpolated playhead synced from BitChord TV with **word/syllable-level** (LyricsPlus / BetterLyrics TTML) and **line-level** (LRCLIB) highlighting.
- **Optional Karaoke-Ready Badges**: Probes `KARAOKE_SERVER_URL` (`HEAD /v1/stream/{videoId}`) to highlight songs already stem-separated on `bitchord-karaoke-server`.

## Quick Start (Docker)

```bash
cd bitchord-karaoke-web
docker compose up -d --build
curl -s http://localhost:8766/api/health
```

> Tip: Set `PUBLIC_URL=http://<your-server-lan-ip>:8766` when running inside Docker bridge networking so the QR code on TV points guests straight to your LAN IP instead of the container's internal IP.

## Local Development

```bash
cd bitchord-karaoke-web
npm install
npm run build
npm start          # serves API + WebSockets + built React UI on :8766
```

For hot reload:

```bash
npm run dev:server # Fastify API + WS on :8766
npm run dev:client # Vite React dev server on :5173 (proxied to :8766)
```

## Environment Variables

| Variable | Default | Description |
| --- | --- | --- |
| `PORT` | `8766` | HTTP & WebSocket listening port |
| `PUBLIC_URL` | auto-detected LAN IP | URL encoded in the TV QR code |
| `KARAOKE_SERVER_URL` | `""` | Optional URL to `bitchord-karaoke-server` (e.g. `http://bitchord-karaoke-server:8765`) for **Karaoke Ready** badges |
| `KARAOKE_API_TOKEN` | `""` | Optional Bearer token for `bitchord-karaoke-server` |
| `DATA_DIR` | `./data` (`/app/data` in Docker) | Directory for persistent `guest-db.json` (sessions, queue ownership, history, room popularity) |

## BitChord TV Setup

1. Open **BitChord TV → Settings → Connections → Guest Karaoke Web**.
2. Set the **Server URL** (auto-fills port `8766` from your Karaoke Server host if configured, or `http://10.0.2.2:8766` on the Android Emulator).
3. Turn on **Enable Guest Karaoke Web**.
4. Guests scan the **QR code** (also accessible from the QR icon in TV Now Playing) — no app install needed!
