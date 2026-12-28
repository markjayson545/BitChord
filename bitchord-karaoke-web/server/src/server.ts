import path from 'node:path';
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
import Fastify, { type FastifyInstance } from 'fastify';
import compress from '@fastify/compress';
import cors from '@fastify/cors';
import websocket from '@fastify/websocket';
import fastifyStatic from '@fastify/static';
import { GuestDb } from './guestDb.js';
import {
  InnertubeClient,
  filterMusicOnlyBrowse,
  filterMusicOnlySearchPage,
  filterMusicOnlyShelves,
  filterMusicOnlySuggestions,
  pickPlaylistSuggestions,
  suggestionNameKey,
} from './innertube.js';
import { KaraokeServerClient } from './karaokeServer.js';
import { LruCache } from './lru.js';
import { LyricsService } from './lyrics.js';
import {
  PreviewService,
  isAllowedPreviewAudioUrl,
  isValidVideoId,
} from './preview.js';
import { EnqueueError, TvHub, detectLanUrl } from './tvHub.js';
import {
  GuestOwnerControlSchema,
  GuestProfileSchema,
  GuestQueueRequestSchema,
  type SearchFilter,
  type TrackDto,
} from './types.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

export interface ServerDeps {
  port?: number;
  db?: GuestDb;
  hub?: TvHub;
  innertube?: InnertubeClient;
  lyrics?: LyricsService;
  preview?: PreviewService;
  karaoke?: KaraokeServerClient;
  clientDistDir?: string;
}

const GUEST_TOKEN_COOKIE = 'bc_guest_token';

function extractGuestToken(req: { headers: Record<string, string | string[] | undefined> }): string | null {
  const auth = req.headers.authorization;
  if (typeof auth === 'string' && auth.toLowerCase().startsWith('bearer ')) {
    const tok = auth.slice(7).trim();
    if (tok) return tok;
  }
  const headerTok = req.headers['x-guest-token'];
  if (typeof headerTok === 'string' && headerTok.trim()) {
    return headerTok.trim();
  }
  const cookie = req.headers.cookie;
  if (typeof cookie === 'string') {
    for (const part of cookie.split(';')) {
      const idx = part.indexOf('=');
      if (idx < 0) continue;
      const key = part.slice(0, idx).trim();
      if (key === GUEST_TOKEN_COOKIE) {
        try {
          return decodeURIComponent(part.slice(idx + 1).trim()) || null;
        } catch {
          return part.slice(idx + 1).trim() || null;
        }
      }
    }
  }
  return null;
}

function setGuestSessionCookie(reply: { header: (name: string, value: string) => unknown }, token: string): void {
  reply.header(
    'set-cookie',
    `${GUEST_TOKEN_COOKIE}=${encodeURIComponent(token)}; Path=/; Max-Age=31536000; SameSite=Lax`,
  );
}

export async function buildServer(deps: ServerDeps = {}): Promise<{ app: FastifyInstance; hub: TvHub }> {
  const port = deps.port ?? Number.parseInt(process.env.PORT ?? '8766', 10);
  const lanUrl = detectLanUrl(port);
  const db = deps.db ?? new GuestDb(null);
  const hub = deps.hub ?? new TvHub(lanUrl, 1500, db);
  const innertube = deps.innertube ?? new InnertubeClient();
  const lyrics = deps.lyrics ?? new LyricsService(innertube);
  const preview = deps.preview ?? new PreviewService();
  const karaoke = deps.karaoke ?? new KaraokeServerClient();

  const app = Fastify({ logger: false });
  const forYouCache = new LruCache<TrackDto[]>(64, 3 * 60_000);
  await app.register(cors, { origin: true });
  await app.register(compress, {
    encodings: ['br', 'gzip', 'deflate'],
    threshold: 1024,
  });
  await app.register(websocket);

  // ---- Health & State ---------------------------------------------------------
  app.get('/api/health', async () => {
    const s = hub.getState();
    return {
      status: 'ok',
      tvConnected: s.connected,
      deviceName: s.deviceName,
      guestCount: s.guestCount,
      lanUrl: s.lanUrl,
      karaokeServerEnabled: karaoke.enabled,
    };
  });

  app.get('/api/guest/state', async () => {
    // No karaoke annotation here: the WS guest_state broadcasts never carried
    // it either, and awaiting a HEAD per queue item delayed first paint.
    return hub.getState();
  });

  // ---- Search & Browse --------------------------------------------------------
  app.get<{ Querystring: { q?: string } }>('/api/guest/search/suggest', async (req) => {
    const q = (req.query.q ?? '').trim();
    if (!q) return { queries: [], items: [] };
    try {
      const preferMusicOnly = hub.getPreferMusicOnly();
      const raw = await innertube.searchSuggestions(q);
      const res = preferMusicOnly
        ? filterMusicOnlySuggestions(raw)
        : { queries: [...raw.queries], items: [...raw.items] };
      if (karaoke.enabled) {
        const songIds = res.items.filter((i) => i.videoId).map((i) => i.videoId!);
        const flags = await Promise.all(songIds.map((id) => karaoke.isReady(id)));
        const readyMap = new Map(songIds.map((id, i) => [id, flags[i]]));
        res.items = res.items.map((item) =>
          item.videoId && readyMap.get(item.videoId) ? { ...item, karaokeReady: true } : item,
        );
      }
      return res;
    } catch {
      return { queries: [], items: [] };
    }
  });

  app.get<{
    Querystring: { q?: string; filter?: string; token?: string };
  }>('/api/guest/search', async (req, reply) => {
    const q = (req.query.q ?? '').trim();
    const token = req.query.token?.trim() || undefined;
    const preferMusicOnly = hub.getPreferMusicOnly();
    const rawFilter = (req.query.filter ?? 'all').toLowerCase();
    const validFilters: SearchFilter[] = ['all', 'songs', 'videos', 'albums', 'artists', 'playlists'];
    let filter: SearchFilter = validFilters.includes(rawFilter as SearchFilter)
      ? (rawFilter as SearchFilter)
      : 'all';
    if (!q && !token) return { items: [], continuation: null };
    if (preferMusicOnly && filter === 'videos') {
      if (token) return { items: [], continuation: null };
      filter = 'songs';
    }
    try {
      const rawPage = await innertube.search(q, filter, token);
      const page = preferMusicOnly
        ? filterMusicOnlySearchPage(rawPage)
        : { ...rawPage, items: [...rawPage.items], sections: rawPage.sections ? [...rawPage.sections] : undefined };
      if (karaoke.enabled && (filter === 'all' || filter === 'songs' || filter === 'videos')) {
        const songIds = Array.from(
          new Set([
            ...page.items.filter((i) => i.videoId).map((i) => i.videoId!),
            ...(page.sections ?? []).flatMap((s) =>
              s.items.filter((i) => i.videoId).map((i) => i.videoId!),
            ),
          ]),
        );
        const flags = await Promise.all(songIds.map((id) => karaoke.isReady(id)));
        const readyMap = new Map(songIds.map((id, i) => [id, flags[i]]));
        page.items = page.items.map((item) =>
          item.videoId && readyMap.get(item.videoId) ? { ...item, karaokeReady: true } : item,
        );
        if (page.sections) {
          page.sections = page.sections.map((section) => ({
            ...section,
            items: section.items.map((item) =>
              item.videoId && readyMap.get(item.videoId) ? { ...item, karaokeReady: true } : item,
            ),
          }));
        }
      }
      return page;
    } catch (err) {
      return reply.status(502).send({ error: err instanceof Error ? err.message : 'Search failed' });
    }
  });

  app.get<{ Querystring: { id?: string; params?: string } }>('/api/guest/browse', async (req, reply) => {
    const id = (req.query.id ?? '').trim();
    if (!id) return reply.status(400).send({ error: 'Missing browse id' });
    try {
      const preferMusicOnly = hub.getPreferMusicOnly();
      const rawPage = await innertube.browse(id, req.query.params?.trim() || undefined);
      const page = preferMusicOnly
        ? filterMusicOnlyBrowse(rawPage)
        : { ...rawPage, tracks: [...rawPage.tracks], shelves: rawPage.shelves ? [...rawPage.shelves] : undefined };
      page.tracks = await karaoke.annotateTracks(page.tracks);
      if (karaoke.enabled && page.shelves) {
        const songIds = Array.from(
          new Set(
            page.shelves.flatMap((s) => s.items.filter((i) => i.videoId).map((i) => i.videoId!)),
          ),
        );
        const flags = await Promise.all(songIds.map((sid) => karaoke.isReady(sid)));
        const readyMap = new Map(songIds.map((sid, i) => [sid, flags[i]]));
        page.shelves = page.shelves.map((shelf) => ({
          ...shelf,
          items: shelf.items.map((item) =>
            item.videoId && readyMap.get(item.videoId) ? { ...item, karaokeReady: true } : item,
          ),
        }));
      }
      return page;
    } catch (err) {
      return reply.status(502).send({ error: err instanceof Error ? err.message : 'Browse failed' });
    }
  });

  // ---- BitChord Suggestive Algorithm (Personalized + Room/Global Popular) -----
  app.get<{ Querystring: { guestId?: string; part?: string } }>('/api/guest/suggestions', async (req) => {
    // part=core returns the fast, cache-friendly shelves first; part=radio
    // returns the slow seed-based lists. No part keeps the legacy full payload.
    const part = req.query.part === 'core' || req.query.part === 'radio' ? req.query.part : undefined;
    const wantCore = part !== 'radio';
    const wantRadio = part !== 'core';
    const s = hub.getState();
    const preferMusicOnly = s.preferMusicOnly;
    const seedQueue: TrackDto[] = [];
    if (s.nowPlaying) seedQueue.push(s.nowPlaying);
    for (const q of s.queue) {
      if (!seedQueue.some((t) => t.videoId === q.videoId)) seedQueue.push(q);
    }
    const excludeIds = new Set(seedQueue.map((t) => t.videoId));

    const verified = hub.verifySessionToken(extractGuestToken(req));
    const queryGuestId = typeof req.query.guestId === 'string' ? req.query.guestId.trim() : '';
    const guestId =
      verified?.guestId ??
      (queryGuestId && !hub.isTokenProtectedGuest(queryGuestId) ? queryGuestId : null);

    const rawName = (verified?.guestName || (guestId ? hub.getGuestName(guestId) : null) || '').trim();
    const personalizedFor = rawName && rawName.toLowerCase() !== 'guest' ? rawName : undefined;
    const guestHistory = guestId ? hub.getGuestHistory(guestId, 20) : [];
    const topArtists = guestId ? hub.getTopArtistsForGuest(guestId, 4) : [];
    const roomPopular = hub.getRoomPopular(16);
    const historyIds = new Set(guestHistory.map((t) => t.videoId));

    const fetchForYou = async (): Promise<TrackDto[]> => {
      if (guestHistory.length === 0 || !guestId) return [];
      const cacheKey = `${guestId}:${guestHistory
        .slice(0, 3)
        .map((t) => t.videoId)
        .join(',')}`;
      const cached = forYouCache.get(cacheKey);
      if (cached) return cached.filter((t) => !excludeIds.has(t.videoId));

      // pickPlaylistSuggestions treats the LAST item as the newest seed.
      const chronological = [...guestHistory].reverse();
      const picks = await pickPlaylistSuggestions(
        chronological,
        (vid) => innertube.radio(vid),
      ).catch(() => []);
      const filtered = picks.filter((t) => !historyIds.has(t.videoId));
      if (filtered.length > 0) forYouCache.set(cacheKey, filtered);
      return filtered.filter((t) => !excludeIds.has(t.videoId));
    };

    const [
      forYouRaw,
      charts,
      queueSuggestionsRaw,
      relatedRaw,
      quickPicksRaw,
      shelves,
      moods,
    ] = await Promise.all([
      wantRadio ? fetchForYou() : Promise.resolve([] as TrackDto[]),
      wantCore
        ? innertube.popularCharts().catch(() => ({
            trendingTracks: [] as TrackDto[],
            topArtists: [],
            chartPlaylists: [],
            newAlbums: [],
          }))
        : Promise.resolve({
            trendingTracks: [] as TrackDto[],
            topArtists: [],
            chartPlaylists: [],
            newAlbums: [],
          }),
      wantRadio && seedQueue.length > 0
        ? pickPlaylistSuggestions(seedQueue, (vid) => innertube.radio(vid)).catch(() => [])
        : Promise.resolve([] as TrackDto[]),
      wantRadio && s.nowPlaying?.videoId
        ? innertube
            .radio(s.nowPlaying.videoId)
            .then((list) => list.filter((t) => !excludeIds.has(t.videoId)).slice(0, 14))
            .catch(() => [])
        : Promise.resolve([] as TrackDto[]),
      wantCore ? innertube.quickPicks(excludeIds).catch(() => []) : Promise.resolve([] as TrackDto[]),
      wantCore
        ? innertube.discoverShelves(s.nowPlaying, topArtists, personalizedFor).catch(() => [])
        : Promise.resolve([]),
      wantCore ? innertube.moodGenres().catch(() => []) : Promise.resolve([]),
    ]);

    const singAgainRaw = wantCore
      ? guestHistory
          .filter((t) => !excludeIds.has(t.videoId) && (!preferMusicOnly || !t.isVideo))
          .slice(0, 12)
      : [];

    const popularRaw: TrackDto[] = [];
    const seenPopularIds = new Set<string>(excludeIds);
    const seenPopularNames = new Set<string>(seedQueue.map((t) => suggestionNameKey(t)));
    for (const track of [...roomPopular, ...charts.trendingTracks]) {
      if (track.isVideo || track.isPodcast) continue;
      const nameKey = suggestionNameKey(track);
      if (seenPopularIds.has(track.videoId) || seenPopularNames.has(nameKey)) continue;
      seenPopularIds.add(track.videoId);
      seenPopularNames.add(nameKey);
      popularRaw.push(track);
      if (popularRaw.length >= 16) break;
    }

    // Include video trending items only when music-only is OFF and audio pool was thin.
    if (!preferMusicOnly && popularRaw.length < 8) {
      for (const track of charts.trendingTracks) {
        if (track.isPodcast) continue;
        const nameKey = suggestionNameKey(track);
        if (seenPopularIds.has(track.videoId) || seenPopularNames.has(nameKey)) continue;
        seenPopularIds.add(track.videoId);
        seenPopularNames.add(nameKey);
        popularRaw.push(track);
        if (popularRaw.length >= 16) break;
      }
    }

    const filterList = (list: TrackDto[]) => (preferMusicOnly ? list.filter((t) => !t.isVideo) : list);
    const visibleShelves = preferMusicOnly ? filterMusicOnlyShelves(shelves) : shelves;

    const [forYou, singAgain, popular, queueSuggestions, relatedNowPlaying, quickPicks] =
      await Promise.all([
        karaoke.annotateTracks(filterList(forYouRaw)),
        karaoke.annotateTracks(singAgainRaw),
        karaoke.annotateTracks(popularRaw),
        karaoke.annotateTracks(filterList(queueSuggestionsRaw)),
        karaoke.annotateTracks(filterList(relatedRaw)),
        karaoke.annotateTracks(filterList(quickPicksRaw)),
      ]);

    return {
      personalizedFor,
      seedArtist: topArtists[0],
      forYou,
      singAgain,
      popular,
      queueSuggestions,
      relatedNowPlaying,
      quickPicks,
      shelves: visibleShelves,
      moods,
    };
  });

  // ---- Lyrics & Apple Music-style Preview -------------------------------------
  app.get<{
    Querystring: {
      videoId?: string;
      title?: string;
      artist?: string;
      durationMs?: string;
      album?: string;
      isVideo?: string;
    };
  }>('/api/guest/lyrics', async (req, reply) => {
    const title = (req.query.title ?? '').trim();
    const artist = (req.query.artist ?? '').trim();
    if (!title) return reply.status(400).send({ error: 'Missing title' });
    const durationMs = req.query.durationMs ? Number.parseInt(req.query.durationMs, 10) : undefined;
    const isVideo = req.query.isVideo === '1' || req.query.isVideo === 'true';
    return lyrics.lookup({
      videoId: req.query.videoId?.trim() || undefined,
      title,
      artist,
      durationMs: Number.isFinite(durationMs) ? durationMs : undefined,
      album: req.query.album?.trim() || undefined,
      isVideo,
    });
  });

  app.get<{
    Querystring: {
      videoId?: string;
      title?: string;
      artist?: string;
      durationMs?: string;
      album?: string;
      isVideo?: string;
    };
  }>('/api/guest/preview', async (req, reply) => {
    const title = (req.query.title ?? '').trim();
    const artist = (req.query.artist ?? '').trim();
    if (!title) return reply.status(400).send({ error: 'Missing title' });
    const durationMs = req.query.durationMs ? Number.parseInt(req.query.durationMs, 10) : undefined;
    const dur = Number.isFinite(durationMs) ? durationMs : undefined;
    const videoId = req.query.videoId?.trim() || undefined;
    const album = req.query.album?.trim() || undefined;
    const isVideo = req.query.isVideo === '1' || req.query.isVideo === 'true';

    const [previewRes, lyricsRes] = await Promise.all([
      preview.lookup({ videoId, title, artist, durationMs: dur }),
      lyrics.lookup({ videoId, title, artist, durationMs: dur, album, isVideo }),
    ]);
    return { preview: previewRes, lyrics: lyricsRes };
  });

  app.get<{ Querystring: { videoId?: string } }>('/api/guest/preview/stream', async (req, reply) => {
    const videoId = (req.query.videoId ?? '').trim();
    if (!videoId || !isValidVideoId(videoId)) {
      return reply.status(400).send({ error: 'Invalid video id' });
    }

    const clip = await preview.getYoutubePreviewClip(videoId);
    if (!clip) {
      return reply.status(502).send({ error: 'Audio stream unavailable' });
    }

    const total = clip.buffer.length;
    const rangeHeader = typeof req.headers.range === 'string' ? req.headers.range.trim() : '';
    const match = rangeHeader.match(/^bytes=(\d+)-(\d*)$/i);

    reply.header('content-type', clip.contentType);
    reply.header('accept-ranges', 'bytes');
    reply.header('cache-control', 'private, max-age=300');

    if (match) {
      const start = Number.parseInt(match[1], 10);
      const rawEnd = match[2] ? Number.parseInt(match[2], 10) : total - 1;
      if (!Number.isFinite(start) || start >= total || start < 0) {
        reply.header('content-range', `bytes */${total}`);
        return reply.code(416).send();
      }
      const end = Math.min(Number.isFinite(rawEnd) && rawEnd >= start ? rawEnd : total - 1, total - 1);
      const slice = clip.buffer.subarray(start, end + 1);
      reply.header('content-length', String(slice.length));
      reply.header('content-range', `bytes ${start}-${end}/${total}`);
      return reply.code(206).send(slice);
    }

    reply.header('content-length', String(total));
    return reply.code(200).send(clip.buffer);
  });

  app.get<{ Querystring: { url?: string } }>('/api/guest/preview/audio', async (req, reply) => {
    const rawUrl = (req.query.url ?? '').trim();
    if (!rawUrl) {
      return reply.status(400).send({ error: 'Missing preview URL' });
    }
    if (!isAllowedPreviewAudioUrl(rawUrl)) {
      return reply.status(403).send({ error: 'Preview host not allowed' });
    }

    const headers: Record<string, string> = {};
    if (typeof req.headers.range === 'string' && req.headers.range.trim()) {
      headers.range = req.headers.range;
    }

    try {
      const upstream = await fetch(rawUrl, {
        headers,
        signal: AbortSignal.timeout(10_000),
      });
      if (upstream.status !== 200 && upstream.status !== 206) {
        return reply.status(502).send({ error: 'Preview stream unavailable' });
      }
      const buf = Buffer.from(await upstream.arrayBuffer());
      const rawType = (upstream.headers.get('content-type') || '').toLowerCase();
      const contentType =
        !rawType || rawType.includes('x-m4p') || rawType.includes('x-m4a')
          ? rawUrl.toLowerCase().includes('.mp3')
            ? 'audio/mpeg'
            : 'audio/mp4'
          : rawType;
      reply.header('content-type', contentType);
      reply.header('accept-ranges', upstream.headers.get('accept-ranges') || 'bytes');
      const contentLength = upstream.headers.get('content-length');
      if (contentLength) reply.header('content-length', contentLength);
      if (upstream.status === 206) {
        const contentRange = upstream.headers.get('content-range');
        if (contentRange) reply.header('content-range', contentRange);
      }
      reply.header('cache-control', 'public, max-age=3600');
      return reply.code(upstream.status).send(buf);
    } catch {
      return reply.status(502).send({ error: 'Preview stream unavailable' });
    }
  });

  // ---- Strict Karaoke-Machine Guest Queue Endpoints (ONLY add / next) ---------
  const resolveGuestId = (req: any, reply: any, fallbackGuestId?: string): string | null => {
    const verified = hub.verifySessionToken(extractGuestToken(req));
    if (verified) return verified.guestId;
    const candidate = (fallbackGuestId ?? '').trim();
    if (candidate && hub.isTokenProtectedGuest(candidate)) {
      reply.status(401).send({ error: 'Invalid or missing guest session token.' });
      return null;
    }
    return candidate || req.ip || 'anon';
  };

  const handleEnqueue = async (action: 'add' | 'next', req: any, reply: any) => {
    const parsed = GuestQueueRequestSchema.safeParse(req.body);
    if (!parsed.success) {
      return reply.status(400).send({ error: 'Invalid song payload' });
    }
    const { track, guestName, guestId } = parsed.data;
    const clientKey = resolveGuestId(req, reply, guestId);
    if (!clientKey) return;
    try {
      const result = await hub.enqueue(action, track, guestName ?? 'Guest', clientKey);
      return result;
    } catch (err) {
      if (err instanceof EnqueueError) {
        return reply.status(err.statusCode).send({ error: err.message });
      }
      return reply.status(500).send({ error: 'Failed to queue song' });
    }
  };

  app.post('/api/guest/queue/add', async (req, reply) => handleEnqueue('add', req, reply));
  app.post('/api/guest/queue/next', async (req, reply) => handleEnqueue('next', req, reply));

  // ---- Persistent Guest Session / Token Auth & Identity -----------------------
  app.get('/api/guest/session', async (req) => {
    const session = hub.verifySessionToken(extractGuestToken(req));
    if (!session) {
      return { authenticated: false, guestId: null, guestName: null };
    }
    return {
      authenticated: true,
      guestId: session.guestId,
      guestName: session.guestName || null,
    };
  });

  app.post('/api/guest/session', async (req, reply) => {
    const body = (req.body ?? {}) as { guestName?: unknown };
    const guestName = typeof body.guestName === 'string' ? body.guestName : undefined;
    const res = hub.createOrResumeSession(extractGuestToken(req), guestName);
    setGuestSessionCookie(reply, res.token);
    return {
      guestId: res.guestId,
      guestName: res.guestName || null,
      token: res.token,
      isNew: res.isNew,
    };
  });

  app.get<{ Querystring: { guestId?: string } }>('/api/guest/profile', async (req, reply) => {
    const verified = hub.verifySessionToken(extractGuestToken(req));
    if (verified) return hub.getGuestProfile(verified.guestId);
    const guestId = (req.query.guestId ?? '').trim();
    if (guestId.length < 4) return reply.status(400).send({ error: 'Invalid guest id' });
    if (hub.isTokenProtectedGuest(guestId)) {
      return reply.status(401).send({ error: 'Invalid or missing guest session token.' });
    }
    return hub.getGuestProfile(guestId);
  });

  app.post('/api/guest/profile', async (req, reply) => {
    const parsed = GuestProfileSchema.safeParse(req.body);
    if (!parsed.success) return reply.status(400).send({ error: 'Please enter a valid name.' });
    const guestId = resolveGuestId(req, reply, parsed.data.guestId);
    if (!guestId) return;
    if (!parsed.data.guestId && !hub.verifySessionToken(extractGuestToken(req))) {
      return reply.status(401).send({ error: 'Guest session required.' });
    }
    return hub.registerGuest(guestId, parsed.data.guestName);
  });

  app.post('/api/guest/owner/control', async (req, reply) => {
    const parsed = GuestOwnerControlSchema.safeParse(req.body);
    if (!parsed.success) return reply.status(400).send({ error: 'Invalid action.' });
    const guestId = resolveGuestId(req, reply, parsed.data.guestId);
    if (!guestId) return;
    if (!parsed.data.guestId && !hub.verifySessionToken(extractGuestToken(req))) {
      return reply.status(401).send({ error: 'Guest session required.' });
    }
    try {
      return await hub.ownerControl({ ...parsed.data, guestId });
    } catch (err) {
      if (err instanceof EnqueueError) {
        return reply.status(err.statusCode).send({ error: err.message });
      }
      return reply.status(500).send({ error: 'Action failed.' });
    }
  });

  // ---- WebSockets -------------------------------------------------------------
  app.get('/ws/tv', { websocket: true }, (socket, req) => {
    const fwdProto =
      typeof req.headers['x-forwarded-proto'] === 'string'
        ? req.headers['x-forwarded-proto']
        : undefined;
    hub.attachTv(socket, req.headers.host, fwdProto);
  });

  app.get('/ws/guest', { websocket: true }, (socket) => {
    hub.attachGuest(socket);
  });

  // ---- Built React Frontend Static Hosting ------------------------------------
  const distDir =
    deps.clientDistDir ??
    [
      path.resolve(__dirname, '../../client/dist'),
      path.resolve(process.cwd(), 'client/dist'),
    ].find((p) => fs.existsSync(p));

  if (distDir && fs.existsSync(distDir)) {
    await app.register(fastifyStatic, {
      root: distDir,
      prefix: '/',
      // We set Cache-Control ourselves in setHeaders below; stop
      // @fastify/static from overwriting it with its max-age=0 default.
      cacheControl: false,
      setHeaders(res, filePath) {
        // Vite emits content-hashed filenames under /assets/, so they can be
        // cached forever; index.html must revalidate to pick up new deploys.
        if (filePath.includes('/assets/') || filePath.includes('\\assets\\')) {
          res.setHeader('cache-control', 'public, max-age=31536000, immutable');
        } else {
          res.setHeader('cache-control', 'public, max-age=0');
        }
      },
    });
    app.setNotFoundHandler((req, reply) => {
      if (req.url.startsWith('/api/') || req.url.startsWith('/ws/')) {
        return reply.status(404).send({ error: 'Not found' });
      }
      reply.header('cache-control', 'public, max-age=0');
      return reply.sendFile('index.html', { cacheControl: false });
    });
  } else {
    app.setNotFoundHandler((_req, reply) => reply.status(404).send({ error: 'Not found' }));
  }

  return { app, hub };
}
