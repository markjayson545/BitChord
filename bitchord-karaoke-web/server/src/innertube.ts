import { LruCache } from './lru.js';
import type {
  BrowseResponse,
  BrowseShelfDto,
  LyricLineDto,
  MoodGenreItem,
  SearchEntityDto,
  SearchFilter,
  SearchPageResponse,
  SearchSectionDto,
  SearchSuggestionsResponse,
  TrackDto,
} from './types.js';
import { formatDurationMs, parseDurationTextMs } from './types.js';

const MUSIC_BASE = 'https://music.youtube.com/youtubei/v1';
const MUSIC_ORIGIN = 'https://music.youtube.com';
const YOUTUBE_BASE = 'https://www.youtube.com/youtubei/v1';
const YOUTUBE_ORIGIN = 'https://www.youtube.com';
const YOUTUBE_WEB_CLIENT_VERSION = '2.20250101.00.00';
const FALLBACK_CLIENT_VERSION = '1.20250101.01.00';
const USER_AGENT =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36';

const FILTER_PARAMS: Record<Exclude<SearchFilter, 'all'>, string> = {
  songs: 'EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D',
  videos: 'EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D',
  albums: 'EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D',
  artists: 'EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D',
  playlists: 'EgeKAQQoAEABagoQAxAEEAoQCRAF',
};

const YOUTUBE_ID_RE = /^[A-Za-z0-9_-]{11}$/;
const SUGGESTION_MAX = 12;
const SUGGESTION_SEEDS = 3;
const MIN_QUICK_PICKS = 6;

type AnyRecord = Record<string, any>;

function textOf(node: AnyRecord | undefined | null): string {
  if (!node) return '';
  if (typeof node.simpleText === 'string') return node.simpleText;
  if (Array.isArray(node.runs)) {
    return node.runs.map((r: AnyRecord) => (typeof r?.text === 'string' ? r.text : '')).join('');
  }
  return '';
}

function upgradeThumbUrl(url: string | undefined): string | undefined {
  if (!url) return undefined;
  let normalized = url.startsWith('//') ? `https:${url}` : url;
  if (/(?:googleusercontent\.com|ggpht\.com)\//i.test(normalized)) {
    normalized = normalized.replace(/=w\d+-h\d+([^&]*)$/i, (match, tail: string) => {
      const m = match.match(/=w(\d+)-h(\d+)/i);
      const w = m ? Number.parseInt(m[1], 10) : 0;
      if (w >= 400) return match;
      const preserve = tail.includes('-p-') ? '-p-l90-rj' : '-l90-rj';
      return `=w544-h544${preserve}`;
    });
  }
  return normalized;
}

function fallbackVideoThumb(videoId: string | undefined): string | undefined {
  if (!videoId || !YOUTUBE_ID_RE.test(videoId)) return undefined;
  return `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`;
}

function bestThumb(thumbs: AnyRecord[] | undefined | null): string | undefined {
  if (!Array.isArray(thumbs) || thumbs.length === 0) return undefined;
  let best = thumbs[thumbs.length - 1];
  for (const t of thumbs) {
    if ((t?.width ?? 0) >= (best?.width ?? 0)) best = t;
  }
  const url = typeof best?.url === 'string' ? best.url : undefined;
  return upgradeThumbUrl(url);
}

function thumbsOf(obj: AnyRecord | undefined | null): string | undefined {
  return (
    bestThumb(obj?.thumbnailRenderer?.musicThumbnailRenderer?.thumbnail?.thumbnails) ??
    bestThumb(obj?.thumbnailRenderer?.croppedSquareThumbnailRenderer?.thumbnail?.thumbnails) ??
    bestThumb(obj?.thumbnail?.musicThumbnailRenderer?.thumbnail?.thumbnails) ??
    bestThumb(obj?.thumbnail?.croppedSquareThumbnailRenderer?.thumbnail?.thumbnails) ??
    bestThumb(obj?.foregroundThumbnail?.musicThumbnailRenderer?.thumbnail?.thumbnails) ??
    bestThumb(obj?.thumbnail?.thumbnails) ??
    bestThumb(obj?.thumbnails)
  );
}

function isExplicitBadges(badges: AnyRecord[] | undefined | null): boolean {
  if (!Array.isArray(badges)) return false;
  return badges.some(
    (b) => b?.musicInlineBadgeRenderer?.icon?.iconType === 'MUSIC_EXPLICIT_BADGE',
  );
}

const NON_ARTIST_LABELS = new Set([
  'song',
  'video',
  'album',
  'single',
  'ep',
  'playlist',
  'artist',
  'podcast',
  'episode',
  'top result',
  'music video',
]);

export function artistFromSubtitle(subtitle: string): string {
  if (!subtitle) return '';
  const parts = subtitle.split(/\s*[•·]\s*/).map((p) => p.trim()).filter(Boolean);
  const filtered = parts.filter((p) => {
    const low = p.toLowerCase();
    if (NON_ARTIST_LABELS.has(low)) return false;
    if (/^\d{1,2}(:\d{2}){1,2}$/.test(p)) return false;
    if (/^\d+(\.\d+)?[kmb]?\s+(views|plays|likes|subscribers|monthly)/i.test(p)) return false;
    if (/^\d{4}$/.test(p)) return false;
    return true;
  });
  return filtered[0] ?? '';
}

function extractArtistFromFlexColumns(flexCols: AnyRecord[]): string {
  const names: string[] = [];
  for (const colIdx of [1, 2]) {
    const runs: AnyRecord[] =
      flexCols[colIdx]?.musicResponsiveListItemFlexColumnRenderer?.text?.runs ?? [];
    for (const run of runs) {
      const ep = run?.navigationEndpoint?.browseEndpoint;
      const pageType: string =
        ep?.browseEndpointContextSupportedConfigs?.browseEndpointContextMusicConfig?.pageType ?? '';
      const browseId: string = ep?.browseId ?? '';
      if (pageType === 'MUSIC_PAGE_TYPE_ARTIST' || browseId.startsWith('UC')) {
        const text = typeof run?.text === 'string' ? run.text.trim() : '';
        if (text && !NON_ARTIST_LABELS.has(text.toLowerCase()) && !names.includes(text)) {
          names.push(text);
        }
      }
    }
    if (names.length > 0) return names.join(', ');
  }
  return '';
}

function durationFromRuns(runs: AnyRecord[] | undefined): string | undefined {
  if (!Array.isArray(runs)) return undefined;
  for (let i = runs.length - 1; i >= 0; i--) {
    const t = typeof runs[i]?.text === 'string' ? runs[i].text.trim() : '';
    if (/^\d{1,2}(:\d{2}){1,2}$/.test(t)) return t;
  }
  return undefined;
}

export function parseResponsiveItem(
  r: AnyRecord,
  fallbackKind?: SearchEntityDto['kind'],
  fallbackArtist?: string,
): SearchEntityDto | null {
  const flexCols: AnyRecord[] = r?.flexColumns ?? [];
  const titleRuns = flexCols[0]?.musicResponsiveListItemFlexColumnRenderer?.text?.runs;
  const subRuns = flexCols[1]?.musicResponsiveListItemFlexColumnRenderer?.text?.runs;
  const fixedRuns = r?.fixedColumns?.[0]?.musicResponsiveListItemFixedColumnRenderer?.text?.runs;

  const title = textOf({ runs: titleRuns }).trim();
  if (!title) return null;
  const subtitle = textOf({ runs: subRuns }).trim();
  const durationText = durationFromRuns(fixedRuns) ?? durationFromRuns(subRuns);
  const durationMs = parseDurationTextMs(durationText);
  const rawThumb = thumbsOf(r);
  const isExplicit = isExplicitBadges(r?.badges);

  const nav = r?.navigationEndpoint ?? titleRuns?.[0]?.navigationEndpoint;
  const watchEp =
    r?.overlay?.musicItemThumbnailOverlayRenderer?.content?.musicPlayButtonRenderer?.playNavigationEndpoint?.watchEndpoint ??
    titleRuns?.[0]?.navigationEndpoint?.watchEndpoint ??
    nav?.watchEndpoint;
  const videoId: string | undefined = watchEp?.videoId ?? r?.playlistItemData?.videoId;
  const browseEp = nav?.browseEndpoint;
  const browseId: string | undefined = browseEp?.browseId;
  const pageType: string =
    browseEp?.browseEndpointContextSupportedConfigs?.browseEndpointContextMusicConfig?.pageType ?? '';

  if (fallbackKind === 'artist' || pageType === 'MUSIC_PAGE_TYPE_ARTIST') {
    if (!browseId) return null;
    return { kind: 'artist', id: browseId, browseId, title, subtitle, thumbnailUrl: rawThumb };
  }
  if (fallbackKind === 'album' || pageType === 'MUSIC_PAGE_TYPE_ALBUM') {
    if (!browseId) return null;
    return { kind: 'album', id: browseId, browseId, title, subtitle, thumbnailUrl: rawThumb, isExplicit };
  }
  if (fallbackKind === 'playlist' || pageType === 'MUSIC_PAGE_TYPE_PLAYLIST') {
    if (!browseId) return null;
    return { kind: 'playlist', id: browseId, browseId, title, subtitle, thumbnailUrl: rawThumb };
  }
  if (videoId && YOUTUBE_ID_RE.test(videoId)) {
    const musicVideoType: string =
      watchEp?.watchEndpointMusicSupportedConfigs?.watchEndpointMusicConfig?.musicVideoType ?? '';
    const isVideo =
      fallbackKind === 'video' ||
      musicVideoType === 'MUSIC_VIDEO_TYPE_OMV' ||
      musicVideoType === 'MUSIC_VIDEO_TYPE_UGC' ||
      /\bvideo\b/i.test(subtitle);
    const resolvedArtist =
      extractArtistFromFlexColumns(flexCols) ||
      artistFromSubtitle(subtitle) ||
      fallbackArtist ||
      '';
    return {
      kind: isVideo ? 'video' : 'song',
      id: videoId,
      videoId,
      title,
      subtitle: resolvedArtist,
      thumbnailUrl: rawThumb ?? fallbackVideoThumb(videoId),
      durationMs,
      durationText,
      isExplicit,
    };
  }
  if (browseId) {
    const kind: SearchEntityDto['kind'] = browseId.startsWith('UC')
      ? 'artist'
      : browseId.startsWith('MPRE')
        ? 'album'
        : 'playlist';
    return { kind, id: browseId, browseId, title, subtitle, thumbnailUrl: rawThumb, isExplicit };
  }
  return null;
}

export function parseTwoRowItem(r: AnyRecord, fallbackArtist?: string): SearchEntityDto | null {
  const title = textOf(r?.title).trim();
  if (!title) return null;
  const subtitle = textOf(r?.subtitle).trim();
  const rawThumb = thumbsOf(r);
  const nav = r?.navigationEndpoint;
  const videoId: string | undefined = nav?.watchEndpoint?.videoId;
  const browseId: string | undefined = nav?.browseEndpoint?.browseId;
  const isExplicit = isExplicitBadges(r?.subtitleBadges);
  if (videoId && YOUTUBE_ID_RE.test(videoId)) {
    const musicVideoType: string =
      nav?.watchEndpoint?.watchEndpointMusicSupportedConfigs?.watchEndpointMusicConfig?.musicVideoType ?? '';
    const isVideo =
      musicVideoType === 'MUSIC_VIDEO_TYPE_OMV' ||
      musicVideoType === 'MUSIC_VIDEO_TYPE_UGC' ||
      /\bvideo\b/i.test(subtitle) ||
      /\bviews\b/i.test(subtitle);
    return {
      kind: isVideo ? 'video' : 'song',
      id: videoId,
      videoId,
      title,
      subtitle: artistFromSubtitle(subtitle) || fallbackArtist || '',
      thumbnailUrl: rawThumb ?? fallbackVideoThumb(videoId),
      isExplicit,
    };
  }
  if (browseId) {
    const pageType: string =
      nav?.browseEndpoint?.browseEndpointContextSupportedConfigs?.browseEndpointContextMusicConfig?.pageType ?? '';
    const kind: SearchEntityDto['kind'] =
      pageType === 'MUSIC_PAGE_TYPE_ARTIST'
        ? 'artist'
        : pageType === 'MUSIC_PAGE_TYPE_ALBUM'
          ? 'album'
          : 'playlist';
    return { kind, id: browseId, browseId, title, subtitle, thumbnailUrl: rawThumb, isExplicit };
  }
  return null;
}

function parsePlaylistPanelVideo(v: AnyRecord): TrackDto | null {
  const videoId = typeof v?.videoId === 'string' ? v.videoId : undefined;
  if (!videoId || !YOUTUBE_ID_RE.test(videoId)) return null;
  const title = textOf(v?.title).trim();
  if (!title) return null;
  const bylineRuns: AnyRecord[] = v?.shortBylineText?.runs ?? v?.longBylineText?.runs ?? [];
  const artist =
    bylineRuns[0]?.text?.trim() ?? artistFromSubtitle(textOf(v?.shortBylineText));
  const durationText = textOf(v?.lengthText).trim() || undefined;
  const durationMs = parseDurationTextMs(durationText);
  const musicVideoType: string =
    v?.navigationEndpoint?.watchEndpoint?.watchEndpointMusicSupportedConfigs?.watchEndpointMusicConfig?.musicVideoType ??
    '';
  const isVideo =
    musicVideoType === 'MUSIC_VIDEO_TYPE_OMV' || musicVideoType === 'MUSIC_VIDEO_TYPE_UGC';
  const isPodcast = musicVideoType === 'MUSIC_VIDEO_TYPE_PODCAST_EPISODE';
  return {
    videoId,
    title,
    artist,
    thumbnailUrl: thumbsOf(v),
    durationMs,
    durationText: durationText ?? formatDurationMs(durationMs),
    isVideo,
    isPodcast,
    isExplicit: isExplicitBadges(v?.badges),
  };
}

function entityIdentityKey(e: SearchEntityDto): string {
  return `${e.kind}:${e.videoId ?? e.browseId ?? e.id}`;
}

function dedupeEntities(items: SearchEntityDto[]): SearchEntityDto[] {
  const seen = new Set<string>();
  const out: SearchEntityDto[] = [];
  for (const item of items) {
    const key = entityIdentityKey(item);
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(item);
  }
  return out;
}

/** Normalized "title|artist" key matching BitChord's PlaylistSuggestions.nameOf(). */
export function suggestionNameKey(track: Pick<TrackDto, 'title' | 'artist'>): string {
  const title = track.title.toLowerCase().split(' (')[0].split(' [')[0].trim();
  const artist = (track.artist || '')
    .toLowerCase()
    .split(/,| & | x | feat| ft\./)[0]
    .trim();
  return `${title}|${artist}`;
}

/**
 * Exact port of BitChord's PlaylistSuggestions.kt:
 * Picks the newest playable track + up to 2 random earlier seeds from the queue,
 * fetches their YouTube Music radio stations in parallel, and interleaves results
 * round-robin while skipping videos, podcasts, and duplicates (by ID and title|artist).
 */
export async function pickPlaylistSuggestions(
  queue: TrackDto[],
  radioFn: (videoId: string) => Promise<TrackDto[]>,
  rng: () => number = Math.random,
  max: number = SUGGESTION_MAX,
): Promise<TrackDto[]> {
  const playable = Array.from(
    new Map(
      queue
        .filter((t) => !t.isPodcast && YOUTUBE_ID_RE.test(t.videoId))
        .map((t) => [t.videoId, t]),
    ).values(),
  );
  if (playable.length === 0) return [];

  const newest = playable[playable.length - 1];
  const earlier = playable.slice(0, -1);
  // Fisher-Yates shuffle using provided rng for deterministic testing.
  for (let i = earlier.length - 1; i > 0; i--) {
    const j = Math.floor(rng() * (i + 1));
    [earlier[i], earlier[j]] = [earlier[j], earlier[i]];
  }
  const seeds = [newest, ...earlier.slice(0, SUGGESTION_SEEDS - 1)];

  const settled = await Promise.allSettled(seeds.map((s) => radioFn(s.videoId)));
  const stations = settled.map((res) => (res.status === 'fulfilled' ? res.value : []));
  return mergeSuggestionStations(stations, queue, max);
}

export function mergeSuggestionStations(
  stations: TrackDto[][],
  existingQueue: TrackDto[],
  max: number = SUGGESTION_MAX,
): TrackDto[] {
  const ids = new Set(existingQueue.map((t) => t.videoId));
  const names = new Set(existingQueue.map((t) => suggestionNameKey(t)));
  const out: TrackDto[] = [];
  const longest = stations.reduce((acc, s) => Math.max(acc, s.length), 0);
  for (let i = 0; i < longest; i++) {
    for (const station of stations) {
      const song = station[i];
      if (!song) continue;
      if (song.isVideo || song.isPodcast) continue;
      const key = suggestionNameKey(song);
      if (ids.has(song.videoId) || names.has(key)) continue;
      ids.add(song.videoId);
      names.add(key);
      out.push(song);
      if (out.length >= max) return out;
    }
  }
  return out;
}

export function filterMusicOnlySuggestions(
  res: SearchSuggestionsResponse,
): SearchSuggestionsResponse {
  return {
    queries: [...res.queries],
    items: res.items.filter((item) => item.kind !== 'video'),
  };
}

export function filterMusicOnlySearchPage(page: SearchPageResponse): SearchPageResponse {
  const items = page.items.filter((item) => item.kind !== 'video');
  const sections = page.sections
    ?.filter((section) => section.kind !== 'videos')
    .map((section) => ({
      ...section,
      items: section.items.filter((item) => item.kind !== 'video'),
    }))
    .filter((section) => section.items.length > 0);
  return {
    items,
    sections: sections && sections.length > 0 ? sections : undefined,
    continuation: page.continuation,
  };
}

export function filterMusicOnlyShelves(shelves: BrowseShelfDto[]): BrowseShelfDto[] {
  return shelves
    .map((shelf) => ({
      ...shelf,
      items: shelf.items.filter((item) => item.kind !== 'video'),
    }))
    .filter((shelf) => shelf.items.length > 0);
}

export function filterMusicOnlyBrowse(page: BrowseResponse): BrowseResponse {
  const tracks =
    page.kind === 'artist' || page.kind === 'mood'
      ? page.tracks.filter((t) => !t.isVideo)
      : [...page.tracks];
  const shelves = page.shelves ? filterMusicOnlyShelves(page.shelves) : undefined;
  return {
    ...page,
    tracks,
    shelves: shelves && shelves.length > 0 ? shelves : undefined,
  };
}

export interface QuickPickShelf {
  title: string;
  items: SearchEntityDto[];
}

export interface PopularChartsResult {
  trendingTracks: TrackDto[];
  topArtists: SearchEntityDto[];
  chartPlaylists: SearchEntityDto[];
  newAlbums: SearchEntityDto[];
}

export function quickPicksFromShelves(
  shelves: QuickPickShelf[],
  excludeIds: Set<string>,
): TrackDto[] {
  const toTrack = (item: SearchEntityDto): TrackDto | null => {
    if (!item.videoId || excludeIds.has(item.videoId)) return null;
    return {
      videoId: item.videoId,
      title: item.title,
      artist: artistFromSubtitle(item.subtitle) || item.subtitle,
      thumbnailUrl: item.thumbnailUrl,
      durationMs: item.durationMs,
      durationText: item.durationText,
      isExplicit: item.isExplicit,
      isVideo: item.kind === 'video',
    };
  };

  const qpShelf = shelves.find((s) => /quick|pick|mix|recommend/i.test(s.title));
  const qpSongs = (qpShelf?.items ?? []).map(toTrack).filter((x): x is TrackDto => x !== null);
  if (qpSongs.length >= MIN_QUICK_PICKS) return qpSongs;

  const candidateShelves =
    shelves.length > 1
      ? shelves.slice(1).filter((s) => !/recent|history|listen again/i.test(s.title))
      : shelves;

  const seen = new Set<string>(qpSongs.map((t) => t.videoId));
  const combined = [...qpSongs];
  for (const shelf of candidateShelves) {
    for (const item of shelf.items) {
      const t = toTrack(item);
      if (t && !seen.has(t.videoId)) {
        seen.add(t.videoId);
        combined.push(t);
      }
    }
  }
  return combined;
}

export class InnertubeClient {
  private clientVersion = FALLBACK_CLIENT_VERSION;
  private visitorData: string | null = null;
  private sessionFetchedAt = 0;

  private readonly suggestCache = new LruCache<SearchSuggestionsResponse>(200, 5 * 60_000);
  private readonly searchCache = new LruCache<SearchPageResponse>(200, 10 * 60_000);
  private readonly browseCache = new LruCache<BrowseResponse>(160, 10 * 60_000);
  private readonly radioCache = new LruCache<TrackDto[]>(200, 30 * 60_000);
  private readonly homeCache = new LruCache<QuickPickShelf[]>(8, 30 * 60_000);
  private readonly chartsCache = new LruCache<PopularChartsResult>(4, 20 * 60_000);
  private readonly discoverCache = new LruCache<BrowseShelfDto[]>(40, 30 * 60_000);
  private readonly moodCache = new LruCache<MoodGenreItem[]>(4, 30 * 60_000);
  private sessionPromise: Promise<void> | null = null;
  private sessionRetryAfter = 0;

  private async refreshSession(): Promise<void> {
    try {
      const res = await fetch(MUSIC_ORIGIN, {
        headers: { 'User-Agent': USER_AGENT, 'Accept-Language': 'en-US,en;q=0.9' },
        signal: AbortSignal.timeout(5000),
      });
      if (!res.ok) {
        this.sessionRetryAfter = Date.now() + 60_000;
        return;
      }
      const html = await res.text();
      const verMatch = html.match(/"INNERTUBE_CLIENT_VERSION":"([^"]+)"/);
      if (verMatch?.[1]) this.clientVersion = verMatch[1];
      const visMatch = html.match(/"VISITOR_DATA":"([^"]+)"/);
      if (visMatch?.[1]) this.visitorData = visMatch[1];
      this.sessionFetchedAt = Date.now();
    } catch {
      // Fallback version works for most anonymous Innertube queries. Back off
      // so a failing homepage fetch is not retried before every single post.
      this.sessionRetryAfter = Date.now() + 60_000;
    } finally {
      this.sessionPromise = null;
    }
  }

  private async ensureSession(): Promise<void> {
    const fresh = this.visitorData && Date.now() - this.sessionFetchedAt < 3 * 3600_000;
    if (fresh) return;
    if (this.visitorData) {
      // Stale session: keep posting with it and refresh in the background
      // instead of blocking the request on a homepage fetch.
      if (!this.sessionPromise && Date.now() >= this.sessionRetryAfter) {
        this.sessionPromise = this.refreshSession();
      }
      return;
    }
    if (this.sessionPromise) return this.sessionPromise;
    if (Date.now() < this.sessionRetryAfter) return;
    this.sessionPromise = this.refreshSession();
    return this.sessionPromise;
  }

  private async post(endpoint: string, body: AnyRecord, timeoutMs = 8000): Promise<AnyRecord> {
    await this.ensureSession();
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Origin: MUSIC_ORIGIN,
      Referer: `${MUSIC_ORIGIN}/`,
      'User-Agent': USER_AGENT,
      'X-YouTube-Client-Name': '67',
      'X-YouTube-Client-Version': this.clientVersion,
      'Accept-Language': 'en-US,en;q=0.9',
    };
    if (this.visitorData) headers['X-Goog-Visitor-Id'] = this.visitorData;

    const payload = {
      context: {
        client: {
          clientName: 'WEB_REMIX',
          clientVersion: this.clientVersion,
          hl: 'en',
          gl: 'US',
          ...(this.visitorData ? { visitorData: this.visitorData } : {}),
        },
      },
      ...body,
    };

    const res = await fetch(`${MUSIC_BASE}/${endpoint}?prettyPrint=false`, {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(timeoutMs),
    });
    if (!res.ok) {
      throw new Error(`Innertube ${endpoint} failed with HTTP ${res.status}`);
    }
    const json = (await res.json()) as AnyRecord;
    const returnedVisitor = json?.responseContext?.visitorData;
    if (typeof returnedVisitor === 'string' && returnedVisitor.length > 0 && !this.visitorData) {
      this.visitorData = returnedVisitor;
    }
    return json;
  }

  async searchSuggestions(input: string): Promise<SearchSuggestionsResponse> {
    const q = input.trim();
    if (!q) return { queries: [], items: [] };
    return this.suggestCache.fetchThroughSWR(q.toLowerCase(), async () => {
    const data = await this.post('music/get_search_suggestions', { input: q }, 5000);
    const sections: AnyRecord[] = data?.contents ?? [];
    const queries: string[] = [];
    const items: SearchEntityDto[] = [];

    for (const sec of sections) {
      const contents: AnyRecord[] = sec?.searchSuggestionsSectionRenderer?.contents ?? [];
      for (const entry of contents) {
        const sr = entry?.searchSuggestionRenderer;
        if (sr) {
          const query = textOf(sr.suggestion).trim();
          if (query) queries.push(query);
          continue;
        }
        const mri = entry?.musicResponsiveListItemRenderer;
        if (mri) {
          const entity = parseResponsiveItem(mri);
          if (entity) items.push(entity);
        }
      }
    }

    let finalItems = dedupeEntities(items);
    if (finalItems.length === 0) {
      // Typeahead fallback matching YtMusicRepository.searchTypeahead.
      const fallback = await this.search(q, 'songs').catch(() => ({ items: [], continuation: null }));
      finalItems = fallback.items.slice(0, 6);
    }

    const result = { queries: Array.from(new Set(queries)).slice(0, 6), items: finalItems.slice(0, 8) };
    return result;
    }, 10 * 60_000);
  }

  async search(
    query: string,
    filter: SearchFilter = 'all',
    continuation?: string,
  ): Promise<SearchPageResponse> {
    const key = `${filter}|${query.trim().toLowerCase()}|${continuation ?? ''}`;
    const page = await this.searchCache.fetchThroughSWR(
      key,
      () => this.searchUncached(query, filter, continuation),
      30 * 60_000,
    );
    // Callers annotate/filter the returned page in place; hand out a copy so
    // the cached entry stays pristine.
    return structuredClone(page);
  }

  private async searchUncached(
    query: string,
    filter: SearchFilter = 'all',
    continuation?: string,
  ): Promise<SearchPageResponse> {
    const body: AnyRecord = continuation
      ? { continuation }
      : filter === 'all'
        ? { query }
        : { query, params: FILTER_PARAMS[filter] };
    const data = await this.post('search', body, 8000);
    const items: SearchEntityDto[] = [];
    const sections: SearchSectionDto[] = [];
    let nextToken: string | null = null;

    const fallbackKindForFilter = (): SearchEntityDto['kind'] | undefined =>
      filter === 'songs'
        ? 'song'
        : filter === 'videos'
          ? 'video'
          : filter === 'albums'
            ? 'album'
            : filter === 'artists'
              ? 'artist'
              : filter === 'playlists'
                ? 'playlist'
                : undefined;

    const inferSectionKind = (
      title: string,
      sectionItems: SearchEntityDto[],
    ): SearchSectionDto['kind'] => {
      const low = title.toLowerCase();
      if (low.includes('artist')) return 'artists';
      if (low.includes('album')) return 'albums';
      if (low.includes('playlist')) return 'playlists';
      if (low.includes('video')) return 'videos';
      if (low.includes('song')) return 'songs';
      const first = sectionItems[0]?.kind;
      if (first === 'artist') return 'artists';
      if (first === 'album') return 'albums';
      if (first === 'playlist') return 'playlists';
      if (first === 'video') return 'videos';
      return 'songs';
    };

    const walkShelf = (shelf: AnyRecord) => {
      const shelfItems: SearchEntityDto[] = [];
      const fallback = fallbackKindForFilter();
      for (const entry of shelf?.contents ?? []) {
        const mri = entry?.musicResponsiveListItemRenderer;
        if (mri) {
          const parsed = parseResponsiveItem(mri, fallback);
          if (parsed) {
            items.push(parsed);
            shelfItems.push(parsed);
          }
        }
      }
      if (shelfItems.length > 0 && filter === 'all' && !continuation) {
        const rawTitle = textOf(shelf?.title).trim();
        const kind = inferSectionKind(rawTitle, shelfItems);
        const title =
          rawTitle ||
          (kind === 'artists'
            ? 'Artists'
            : kind === 'albums'
              ? 'Albums'
              : kind === 'playlists'
                ? 'Playlists'
                : kind === 'videos'
                  ? 'Videos'
                  : 'Songs');
        sections.push({ title, kind, items: dedupeEntities(shelfItems) });
      }
      const cont = shelf?.continuations?.[0]?.nextContinuationData?.continuation;
      if (typeof cont === 'string' && !nextToken) nextToken = cont;
    };

    const tabs: AnyRecord[] = data?.contents?.tabbedSearchResultsRenderer?.tabs ?? [];
    const ungroupedItems: SearchEntityDto[] = [];
    for (const tab of tabs) {
      const sectionList: AnyRecord[] =
        tab?.tabRenderer?.content?.sectionListRenderer?.contents ?? [];
      for (const sec of sectionList) {
        if (sec?.musicShelfRenderer) walkShelf(sec.musicShelfRenderer);
        if (sec?.itemSectionRenderer?.contents) {
          for (const entry of sec.itemSectionRenderer.contents) {
            if (entry?.musicShelfRenderer) {
              walkShelf(entry.musicShelfRenderer);
            } else if (entry?.musicResponsiveListItemRenderer) {
              const parsed = parseResponsiveItem(
                entry.musicResponsiveListItemRenderer,
                fallbackKindForFilter(),
              );
              if (parsed) {
                items.push(parsed);
                ungroupedItems.push(parsed);
              }
            }
          }
        }
        if (sec?.musicCardShelfRenderer) {
          const card = sec.musicCardShelfRenderer;
          const title = textOf(card.title).trim();
          const subtitle = textOf(card.subtitle).trim();
          const watchId = card.title?.runs?.[0]?.navigationEndpoint?.watchEndpoint?.videoId;
          const browseId = card.title?.runs?.[0]?.navigationEndpoint?.browseEndpoint?.browseId;
          let topItem: SearchEntityDto | null = null;
          if (title && watchId && YOUTUBE_ID_RE.test(watchId)) {
            topItem = {
              kind: filter === 'videos' ? 'video' : 'song',
              id: watchId,
              videoId: watchId,
              title,
              subtitle: artistFromSubtitle(subtitle) || '',
              thumbnailUrl: thumbsOf(card) ?? fallbackVideoThumb(watchId),
            };
          } else if (title && browseId) {
            topItem = {
              kind: browseId.startsWith('UC')
                ? 'artist'
                : browseId.startsWith('MPRE')
                  ? 'album'
                  : 'playlist',
              id: browseId,
              browseId,
              title,
              subtitle,
              thumbnailUrl: thumbsOf(card),
            };
          }
          if (topItem) {
            items.push(topItem);
            if (filter === 'all') {
              sections.unshift({ title: 'Top result', kind: 'top', items: [topItem] });
            }
          }
          const cardArtist =
            topItem?.kind === 'artist' ? topItem.title : artistFromSubtitle(subtitle);
          const nestedItems: SearchEntityDto[] = [];
          for (const c of card.contents ?? []) {
            if (c?.musicResponsiveListItemRenderer) {
              const parsed = parseResponsiveItem(
                c.musicResponsiveListItemRenderer,
                undefined,
                cardArtist,
              );
              if (parsed) {
                items.push(parsed);
                nestedItems.push(parsed);
              }
            }
          }
          if (nestedItems.length > 0 && filter === 'all') {
            sections.push({
              title: 'More from top result',
              kind: inferSectionKind('', nestedItems),
              items: dedupeEntities(nestedItems),
            });
          }
        }
      }
    }

    if (filter === 'all' && !continuation && ungroupedItems.length > 0) {
      const grouped: Array<{ kind: SearchSectionDto['kind']; title: string; match: (i: SearchEntityDto) => boolean }> = [
        { kind: 'songs', title: 'Songs', match: (i) => i.kind === 'song' },
        { kind: 'artists', title: 'Artists', match: (i) => i.kind === 'artist' },
        { kind: 'albums', title: 'Albums', match: (i) => i.kind === 'album' },
        { kind: 'playlists', title: 'Playlists', match: (i) => i.kind === 'playlist' },
        { kind: 'videos', title: 'Videos', match: (i) => i.kind === 'video' },
      ];
      for (const g of grouped) {
        const hits = dedupeEntities(ungroupedItems.filter(g.match));
        if (hits.length === 0) continue;
        const existing = sections.find((s) => s.kind === g.kind);
        if (existing) {
          existing.items = dedupeEntities([...existing.items, ...hits]);
        } else {
          sections.push({ title: g.title, kind: g.kind, items: hits });
        }
      }
    }

    const contShelf = data?.continuationContents?.musicShelfContinuation;
    if (contShelf) walkShelf(contShelf);

    return {
      items: dedupeEntities(items),
      sections: filter === 'all' && sections.length > 0 ? sections : undefined,
      continuation: nextToken,
    };
  }

  async browse(browseId: string, params?: string): Promise<BrowseResponse> {
    const key = `${browseId}|${params ?? ''}`;
    const page = await this.browseCache.fetchThroughSWR(
      key,
      () => this.browseUncached(browseId, params),
      30 * 60_000,
    );
    return structuredClone(page);
  }

  private async browseUncached(browseId: string, params?: string): Promise<BrowseResponse> {
    const data = await this.post('browse', params ? { browseId, params } : { browseId }, 8000);
    const kind: BrowseResponse['kind'] = browseId.startsWith('UC')
      ? 'artist'
      : browseId.startsWith('MPRE')
        ? 'album'
        : browseId.startsWith('FEmusic_')
          ? 'mood'
          : 'playlist';

    const header =
      data?.header?.musicDetailHeaderRenderer ??
      data?.header?.musicImmersiveHeaderRenderer ??
      data?.header?.musicResponsiveHeaderRenderer ??
      data?.header?.musicHeaderRenderer ??
      data?.contents?.twoColumnBrowseResultsRenderer?.tabs?.[0]?.tabRenderer?.content?.sectionListRenderer?.contents?.[0]?.musicResponsiveHeaderRenderer;

    const title = textOf(header?.title).trim() || (kind === 'mood' ? 'Browse' : 'Tracks');
    const subtitle = textOf(header?.subtitle).trim();
    const headerArtist =
      textOf(header?.straplineTextOne).trim() ||
      (kind === 'artist' ? title : artistFromSubtitle(subtitle));
    const thumbnailUrl = thumbsOf(header);
    const tracks: TrackDto[] = [];
    const shelves: BrowseShelfDto[] = [];

    const classifyLayout = (shelfItems: SearchEntityDto[]): BrowseShelfDto['layout'] => {
      if (shelfItems.length === 0) return 'squares';
      const artistCount = shelfItems.filter((i) => i.kind === 'artist').length;
      if (artistCount >= Math.ceil(shelfItems.length / 2)) return 'circles';
      const songCount = shelfItems.filter((i) => i.kind === 'song' || i.kind === 'video').length;
      if (songCount >= Math.ceil(shelfItems.length / 2)) return 'songs';
      return 'squares';
    };

    const collectTracks = (arr: AnyRecord[] | undefined) => {
      if (!Array.isArray(arr)) return;
      for (const entry of arr) {
        const mri = entry?.musicResponsiveListItemRenderer;
        if (!mri) continue;
        const parsed = parseResponsiveItem(mri, 'song', headerArtist);
        if (parsed?.videoId) {
          tracks.push({
            videoId: parsed.videoId,
            title: parsed.title,
            artist: parsed.subtitle || headerArtist,
            album: kind === 'album' ? title : undefined,
            thumbnailUrl: parsed.thumbnailUrl ?? thumbnailUrl ?? fallbackVideoThumb(parsed.videoId),
            durationMs: parsed.durationMs,
            durationText: parsed.durationText,
            isVideo: parsed.kind === 'video',
            isExplicit: parsed.isExplicit,
          });
        }
      }
    };

    const collectShelf = (sec: AnyRecord) => {
      const carousel = sec?.musicCarouselShelfRenderer;
      if (carousel) {
        const shelfTitle = textOf(
          carousel.header?.musicCarouselShelfBasicHeaderRenderer?.title,
        ).trim();
        const shelfItems: SearchEntityDto[] = [];
        for (const entry of carousel.contents ?? []) {
          const parsed = entry?.musicTwoRowItemRenderer
            ? parseTwoRowItem(entry.musicTwoRowItemRenderer, headerArtist)
            : entry?.musicResponsiveListItemRenderer
              ? parseResponsiveItem(entry.musicResponsiveListItemRenderer, undefined, headerArtist)
              : null;
          if (parsed) shelfItems.push(parsed);
        }
        const dedupedItems = dedupeEntities(shelfItems);
        if (dedupedItems.length > 0) {
          shelves.push({
            title: shelfTitle || 'More',
            layout: classifyLayout(dedupedItems),
            items: dedupedItems,
          });
        }
      }

      const grid = sec?.gridRenderer;
      if (grid) {
        const shelfTitle = textOf(grid.header?.gridHeaderRenderer?.title).trim();
        const shelfItems: SearchEntityDto[] = [];
        for (const entry of grid.items ?? []) {
          const parsed = entry?.musicTwoRowItemRenderer
            ? parseTwoRowItem(entry.musicTwoRowItemRenderer, headerArtist)
            : entry?.musicResponsiveListItemRenderer
              ? parseResponsiveItem(entry.musicResponsiveListItemRenderer, undefined, headerArtist)
              : null;
          if (parsed) shelfItems.push(parsed);
        }
        const dedupedItems = dedupeEntities(shelfItems);
        if (dedupedItems.length > 0) {
          shelves.push({
            title: shelfTitle || 'Featured',
            layout: classifyLayout(dedupedItems),
            items: dedupedItems,
          });
        }
      }
    };

    const twoColSecs: AnyRecord[] =
      data?.contents?.twoColumnBrowseResultsRenderer?.secondaryContents?.sectionListRenderer?.contents ?? [];
    for (const sec of twoColSecs) {
      collectTracks(sec?.musicPlaylistShelfRenderer?.contents);
      collectTracks(sec?.musicShelfRenderer?.contents);
      collectShelf(sec);
    }

    const singleSecs: AnyRecord[] =
      data?.contents?.singleColumnBrowseResultsRenderer?.tabs?.[0]?.tabRenderer?.content?.sectionListRenderer?.contents ?? [];
    for (const sec of singleSecs) {
      collectTracks(sec?.musicPlaylistShelfRenderer?.contents);
      collectTracks(sec?.musicShelfRenderer?.contents);
      collectShelf(sec);
    }

    const deduped = Array.from(new Map(tracks.map((t) => [t.videoId, t])).values());
    return {
      browseId,
      kind,
      title,
      subtitle,
      thumbnailUrl,
      tracks: deduped,
      shelves: shelves.length > 0 ? shelves : undefined,
    };
  }

  async radio(videoId: string): Promise<TrackDto[]> {
    if (!YOUTUBE_ID_RE.test(videoId)) return [];
    return this.radioCache.fetchThroughSWR(videoId, async () => {
    const data = await this.post(
      'next',
      {
        videoId,
        playlistId: `RDAMVM${videoId}`,
        isAudioOnly: true,
        enablePersistentPlaylistPanel: true,
      },
      7000,
    );

    const panel: AnyRecord[] =
      data?.contents?.singleColumnMusicWatchNextResultsRenderer?.tabbedRenderer
        ?.watchNextTabbedResultsRenderer?.tabs?.[0]?.tabRenderer?.content
        ?.musicQueueRenderer?.content?.playlistPanelRenderer?.contents ?? [];

    const out: TrackDto[] = [];
    const seen = new Set<string>([videoId]);
    for (const entry of panel) {
      const v = entry?.playlistPanelVideoRenderer;
      if (!v) continue;
      const track = parsePlaylistPanelVideo(v);
      if (track && !seen.has(track.videoId)) {
        seen.add(track.videoId);
        out.push(track);
      }
    }
    return out;
    }, 30 * 60_000);
  }

  private async fetchShelves(browseId: string): Promise<QuickPickShelf[]> {
    return this.homeCache.fetchThroughSWR(browseId, async () => {
    const data = await this.post('browse', { browseId }, 7000);
    const tabs: AnyRecord[] =
      data?.contents?.singleColumnBrowseResultsRenderer?.tabs ?? [];
    const sections: AnyRecord[] =
      tabs[0]?.tabRenderer?.content?.sectionListRenderer?.contents ?? [];
    const shelves: QuickPickShelf[] = [];

    for (const sec of sections) {
      const carousel = sec?.musicCarouselShelfRenderer;
      if (!carousel) continue;
      const title = textOf(carousel.header?.musicCarouselShelfBasicHeaderRenderer?.title).trim();
      const items: SearchEntityDto[] = [];
      for (const entry of carousel.contents ?? []) {
        const parsed = entry?.musicResponsiveListItemRenderer
          ? parseResponsiveItem(entry.musicResponsiveListItemRenderer)
          : entry?.musicTwoRowItemRenderer
            ? parseTwoRowItem(entry.musicTwoRowItemRenderer)
            : null;
        if (parsed) items.push(parsed);
      }
      if (items.length > 0) shelves.push({ title, items });
    }
    return shelves;
    }, 60 * 60_000);
  }

  async quickPicks(excludeIds: Set<string> = new Set()): Promise<TrackDto[]> {
    const home = await this.fetchShelves('FEmusic_home').catch(() => []);
    const fromHome = quickPicksFromShelves(home, excludeIds);
    if (fromHome.length >= MIN_QUICK_PICKS) return fromHome.slice(0, 16);

    const explore = await this.fetchShelves('FEmusic_new_releases').catch(() => []);
    const fromExplore = quickPicksFromShelves(explore, excludeIds);
    const seen = new Set(fromHome.map((t) => t.videoId));
    const combined = [...fromHome];
    for (const t of fromExplore) {
      if (!seen.has(t.videoId)) {
        seen.add(t.videoId);
        combined.push(t);
      }
    }
    return combined.slice(0, 16);
  }

  async popularCharts(): Promise<PopularChartsResult> {
    const fetched = (await this.chartsCache.fetchThroughSWR('charts', async () => {

    const toTrack = (item: SearchEntityDto): TrackDto | null => {
      if (!item.videoId) return null;
      return {
        videoId: item.videoId,
        title: item.title,
        artist: artistFromSubtitle(item.subtitle) || item.subtitle,
        thumbnailUrl: item.thumbnailUrl ?? fallbackVideoThumb(item.videoId),
        durationMs: item.durationMs,
        durationText: item.durationText,
        isExplicit: item.isExplicit,
        isVideo: item.kind === 'video',
      };
    };

    const [chartsRes, exploreRes] = await Promise.allSettled([
      this.browse('FEmusic_charts'),
      this.browse('FEmusic_explore'),
    ]);

    const chartShelves = chartsRes.status === 'fulfilled' ? chartsRes.value.shelves ?? [] : [];
    const exploreShelves = exploreRes.status === 'fulfilled' ? exploreRes.value.shelves ?? [] : [];

    const topArtistsShelf =
      chartShelves.find((s) => /top artist/i.test(s.title)) ??
      chartShelves.find((s) => s.layout === 'circles');
    const topArtists = dedupeEntities(
      (topArtistsShelf?.items ?? []).filter((i) => i.kind === 'artist' && i.browseId),
    );

    const chartPlaylists = dedupeEntities(
      chartShelves
        .filter((s) => s.layout === 'squares')
        .flatMap((s) => s.items)
        .filter((i) => (i.kind === 'playlist' || i.kind === 'album') && i.browseId),
    );

    const newAlbumsShelf =
      exploreShelves.find((s) => /new album|single|release/i.test(s.title)) ??
      exploreShelves.find((s) => s.layout === 'squares');
    const newAlbums = dedupeEntities(
      (newAlbumsShelf?.items ?? []).filter(
        (i) => (i.kind === 'album' || i.kind === 'playlist') && i.browseId,
      ),
    );

    const trendingShelf =
      exploreShelves.find((s) => /trending/i.test(s.title) && s.layout === 'songs') ??
      exploreShelves.find((s) => s.layout === 'songs');
    let trendingTracks = (trendingShelf?.items ?? [])
      .map(toTrack)
      .filter((x): x is TrackDto => x !== null);

    // Fallback to the first chart playlist when explore trending shelf is absent/thin.
    if (trendingTracks.length < 6 && chartPlaylists[0]?.browseId) {
      const playlist = await this.browse(chartPlaylists[0].browseId).catch(() => null);
      if (playlist?.tracks?.length) {
        const seen = new Set(trendingTracks.map((t) => t.videoId));
        for (const t of playlist.tracks) {
          if (!seen.has(t.videoId)) {
            seen.add(t.videoId);
            trendingTracks.push(t);
          }
        }
      }
    }

    const dedupedTracks = Array.from(
      new Map(trendingTracks.map((t) => [t.videoId, t])).values(),
    ).slice(0, 24);

    const result: PopularChartsResult = {
      trendingTracks: dedupedTracks,
      topArtists: topArtists.slice(0, 20),
      chartPlaylists: chartPlaylists.slice(0, 12),
      newAlbums: newAlbums.slice(0, 16),
    };
    const hasData = dedupedTracks.length > 0 || topArtists.length > 0 || chartPlaylists.length > 0;
    return hasData ? result : undefined;
    }, 60 * 60_000)) as PopularChartsResult | undefined;
    return fetched ?? { trendingTracks: [], topArtists: [], chartPlaylists: [], newAlbums: [] };
  }

  async discoverShelves(
    nowPlaying?: TrackDto | null,
    favoriteArtists: string[] = [],
    guestName?: string,
  ): Promise<BrowseShelfDto[]> {
    const nowPlayingArtist = nowPlaying?.artist
      ? nowPlaying.artist.split(/,| & | x | feat| ft\./i)[0]?.trim() || ''
      : '';
    const guestTopArtist = favoriteArtists.find((a) => a.trim().length > 0)?.trim() || '';
    const seedArtist = guestTopArtist || nowPlayingArtist;
    const fromGuestTaste = Boolean(guestTopArtist);
    const cacheKey = `${seedArtist.toLowerCase()}|${fromGuestTaste ? 'g' : 'n'}|${nowPlayingArtist.toLowerCase()}`;
    const fetched = (await this.discoverCache.fetchThroughSWR(cacheKey, async () => {

    const [homeRes, releasesRes, chartsRes, artistAlbumsRes, relatedArtistsRes] = await Promise.allSettled([
      this.fetchShelves('FEmusic_home'),
      this.fetchShelves('FEmusic_new_releases'),
      this.popularCharts(),
      seedArtist
        ? this.search(seedArtist, 'albums')
        : Promise.resolve({ items: [], continuation: null }),
      seedArtist
        ? this.search(seedArtist, 'artists')
        : Promise.resolve({ items: [], continuation: null }),
    ]);

    const result: BrowseShelfDto[] = [];
    const seenTitles = new Set<string>();
    const addShelf = (shelf: BrowseShelfDto) => {
      const key = shelf.title.toLowerCase();
      if (!shelf.items.length || seenTitles.has(key)) return;
      seenTitles.add(key);
      result.push(shelf);
    };

    if (artistAlbumsRes.status === 'fulfilled' && artistAlbumsRes.value.items.length > 0) {
      addShelf({
        title: `Albums by ${seedArtist}`,
        subtitle: fromGuestTaste
          ? guestName
            ? `Because you sang & queued ${seedArtist}`
            : 'Based on your recent picks'
          : 'Tap any album to browse songs',
        layout: 'squares',
        items: artistAlbumsRes.value.items.slice(0, 12),
      });
    }

    const charts = chartsRes.status === 'fulfilled' ? chartsRes.value : null;
    if (charts && (charts.chartPlaylists.length > 0 || charts.newAlbums.length > 0)) {
      const chartItems = dedupeEntities([...charts.chartPlaylists, ...charts.newAlbums]);
      addShelf({
        title: 'Charts & New Releases',
        subtitle: 'Trending playlists & fresh drops',
        layout: 'squares',
        items: chartItems.slice(0, 12),
      });
    }

    const rawShelves = [
      ...(homeRes.status === 'fulfilled' ? homeRes.value : []),
      ...(releasesRes.status === 'fulfilled' ? releasesRes.value : []),
    ];

    const collectedArtists: SearchEntityDto[] = [];
    for (const s of rawShelves) {
      const browseItems = dedupeEntities(
        s.items.filter((i) => i.kind === 'album' || i.kind === 'playlist'),
      );
      const artistItems = s.items.filter((i) => i.kind === 'artist');
      collectedArtists.push(...artistItems);
      if (browseItems.length >= 3 && result.length < 4) {
        addShelf({
          title: s.title || 'Featured Releases',
          layout: 'squares',
          items: browseItems.slice(0, 12),
        });
      }
    }

    const artistsMerged = dedupeEntities([
      ...(relatedArtistsRes.status === 'fulfilled' ? relatedArtistsRes.value.items : []),
      ...(charts?.topArtists ?? []),
      ...collectedArtists,
    ]).filter((i) => i.kind === 'artist' && i.browseId);

    if (artistsMerged.length >= 2) {
      addShelf({
        title: seedArtist ? `Artists Like ${seedArtist}` : 'Artists to Explore',
        subtitle: 'Browse top songs, albums & more',
        layout: 'circles',
        items: artistsMerged.slice(0, 12),
      });
    }

    return result.length > 0 ? result : undefined;
    }, 60 * 60_000)) as BrowseShelfDto[] | undefined;
    return fetched ?? [];
  }

  async moodGenres(): Promise<MoodGenreItem[]> {
    const fetched = (await this.moodCache.fetchThroughSWR('all', async () => {
    try {
      const data = await this.post('browse', { browseId: 'FEmusic_moods_and_genres' }, 7000);
      const sections: AnyRecord[] =
        data?.contents?.singleColumnBrowseResultsRenderer?.tabs?.[0]?.tabRenderer?.content?.sectionListRenderer?.contents ?? [];
      const moods: MoodGenreItem[] = [];
      for (const sec of sections) {
        const items: AnyRecord[] = sec?.gridRenderer?.items ?? [];
        for (const item of items) {
          const btn = item?.musicNavigationButtonRenderer;
          if (!btn) continue;
          const title = textOf(btn.buttonText).trim();
          const ep = btn.clickCommand?.browseEndpoint;
          if (!title || !ep?.browseId) continue;
          const rawColor = btn.solid?.leftStripeColor;
          const stripeColor =
            typeof rawColor === 'number'
              ? `#${(rawColor & 0xffffff).toString(16).padStart(6, '0')}`
              : undefined;
          moods.push({ title, browseId: ep.browseId, params: ep.params, stripeColor });
        }
      }
      const trimmed = moods.slice(0, 16);
      return trimmed.length > 0 ? trimmed : undefined;
    } catch {
      return undefined;
    }
    }, 60 * 60_000)) as MoodGenreItem[] | undefined;
    return fetched ?? [];
  }

  /** YouTube Music's own Lyrics tab fallback for exact videoId (mirrors YouTubeMusicLyrics). */
  async lyrics(videoId: string): Promise<LyricLineDto[] | null> {
    if (!YOUTUBE_ID_RE.test(videoId)) return null;
    try {
      const next = await this.post('next', { videoId }, 6000);
      const tabs: AnyRecord[] =
        next?.contents?.singleColumnMusicWatchNextResultsRenderer?.tabbedRenderer
          ?.watchNextTabbedResultsRenderer?.tabs ?? [];
      const lyricsTab =
        tabs.find((t) => String(t?.tabRenderer?.title ?? '').toLowerCase() === 'lyrics') ??
        tabs[1];
      const ep = lyricsTab?.tabRenderer?.endpoint?.browseEndpoint;
      const browseId: string | undefined = ep?.browseId;
      if (!browseId) return null;

      const body: AnyRecord = { browseId };
      if (ep?.params) body.params = ep.params;
      const page = await this.post('browse', body, 6000);

      // Extract timedLyricsData if returned.
      const timed = findNestedArray(page, 'timedLyricsData');
      if (timed && timed.length > 0) {
        const lines: LyricLineDto[] = [];
        for (const row of timed) {
          const text = String(row?.lyricLine ?? '').trim();
          const start = Number.parseInt(String(row?.cueRange?.startTimeMilliseconds ?? ''), 10);
          const end = Number.parseInt(String(row?.cueRange?.endTimeMilliseconds ?? ''), 10);
          if (!text || text === '♪' || !Number.isFinite(start)) continue;
          lines.push({
            timeMs: start,
            endTimeMs: Number.isFinite(end) ? end : undefined,
            text,
          });
        }
        if (lines.length > 0) return lines.sort((a, b) => a.timeMs - b.timeMs);
      }

      // Extract plain lyrics shelf (musicDescriptionShelfRenderer).
      const shelf = findNestedObject(page, 'musicDescriptionShelfRenderer');
      const desc = textOf(shelf?.description).trim();
      if (!desc) return null;
      const plain = desc
        .split(/\r?\n/)
        .map((l) => l.trim())
        .filter((l) => l.length > 0 && l !== '♪')
        .map((text): LyricLineDto => ({ timeMs: 0, text }));
      return plain.length > 0 ? plain : null;
    } catch {
      return null;
    }
  }

  /**
   * Timed captions/subtitles for a YouTube video (manual creator captions
   * preferred, falling back to auto-generated ASR captions and transcript).
   * Mirrors BitChord's `YouTubeVideoCaptions.captions(videoId)`.
   */
  async captions(videoId: string): Promise<LyricLineDto[] | null> {
    if (!YOUTUBE_ID_RE.test(videoId)) return null;
    try {
      const playerRes = await fetch(`${YOUTUBE_BASE}/player?prettyPrint=false`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Origin: YOUTUBE_ORIGIN,
          Referer: `${YOUTUBE_ORIGIN}/watch?v=${videoId}`,
          'User-Agent': USER_AGENT,
          'X-YouTube-Client-Name': '1',
          'X-YouTube-Client-Version': YOUTUBE_WEB_CLIENT_VERSION,
          'Accept-Language': 'en-US,en;q=0.9',
        },
        body: JSON.stringify({
          context: {
            client: {
              clientName: 'WEB',
              clientVersion: YOUTUBE_WEB_CLIENT_VERSION,
              hl: 'en',
              gl: 'US',
            },
          },
          videoId,
        }),
        signal: AbortSignal.timeout(6000),
      });

      if (playerRes.ok) {
        const playerJson = (await playerRes.json()) as AnyRecord;
        const rawTracks: AnyRecord[] =
          playerJson?.captions?.playerCaptionsTracklistRenderer?.captionTracks ??
          findNestedArray(playerJson, 'captionTracks') ??
          [];
        const tracks: CaptionTrackInfo[] = rawTracks
          .map((obj) => {
            const baseUrl = typeof obj?.baseUrl === 'string' ? obj.baseUrl.trim() : '';
            if (!baseUrl) return null;
            const languageCode = typeof obj?.languageCode === 'string' ? obj.languageCode.trim() : '';
            const kind = typeof obj?.kind === 'string' ? obj.kind.trim() : '';
            const vssId = typeof obj?.vssId === 'string' ? obj.vssId.trim() : '';
            const isAutoGenerated =
              kind.toLowerCase() === 'asr' || vssId.toLowerCase().startsWith('a.');
            return { baseUrl, languageCode, isAutoGenerated };
          })
          .filter((t): t is CaptionTrackInfo => t !== null);

        const preferred = selectCaptionTrack(tracks, 'en');
        const candidates = preferred
          ? [preferred, ...tracks.filter((t) => t !== preferred).slice(0, 1)]
          : [];
        for (const track of candidates) {
          const url = captionJson3Url(track.baseUrl);
          const capRes = await fetch(url, {
            headers: { 'User-Agent': USER_AGENT, 'Accept-Language': 'en-US,en;q=0.9' },
            signal: AbortSignal.timeout(5000),
          }).catch(() => null);
          if (!capRes?.ok) continue;
          const body = await capRes.text();
          const lines = parseJson3Captions(body) ?? parseXmlCaptions(body);
          if (lines && lines.length > 0) return lines;
        }
      }
    } catch {
      // Fall through to get_transcript below.
    }

    try {
      const trRes = await fetch(`${YOUTUBE_BASE}/get_transcript?prettyPrint=false`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Origin: YOUTUBE_ORIGIN,
          Referer: `${YOUTUBE_ORIGIN}/watch?v=${videoId}`,
          'User-Agent': USER_AGENT,
          'X-YouTube-Client-Name': '1',
          'X-YouTube-Client-Version': YOUTUBE_WEB_CLIENT_VERSION,
          'Accept-Language': 'en-US,en;q=0.9',
        },
        body: JSON.stringify({
          context: {
            client: {
              clientName: 'WEB',
              clientVersion: YOUTUBE_WEB_CLIENT_VERSION,
              hl: 'en',
              gl: 'US',
            },
          },
          params: encodeTranscriptParams(videoId),
        }),
        signal: AbortSignal.timeout(6000),
      });
      if (!trRes.ok) return null;
      const trJson = (await trRes.json()) as AnyRecord;
      return parseTranscriptCues(trJson);
    } catch {
      return null;
    }
  }
}

interface CaptionTrackInfo {
  baseUrl: string;
  languageCode: string;
  isAutoGenerated: boolean;
}

function selectCaptionTrack(tracks: CaptionTrackInfo[], preferredLang: string): CaptionTrackInfo | null {
  if (tracks.length === 0) return null;
  const manual = tracks.filter((t) => !t.isAutoGenerated);
  const pool = manual.length > 0 ? manual : tracks;
  const pref = preferredLang.trim().toLowerCase().replace(/_/g, '-');
  const prefBase = pref.split('-')[0];
  if (pref) {
    const exact = pool.find((t) => t.languageCode.toLowerCase().replace(/_/g, '-') === pref);
    if (exact) return exact;
    const sameBase = pool.find(
      (t) => t.languageCode.toLowerCase().replace(/_/g, '-').split('-')[0] === prefBase,
    );
    if (sameBase) return sameBase;
  }
  const en = pool.find((t) => {
    const code = t.languageCode.toLowerCase().replace(/_/g, '-');
    return code === 'en' || code.startsWith('en-');
  });
  return en ?? pool[0] ?? null;
}

function captionJson3Url(baseUrl: string): string {
  if (/([?&])fmt=[^&]*/.test(baseUrl)) {
    return baseUrl.replace(/([?&])fmt=[^&]*/, '$1fmt=json3');
  }
  return baseUrl.includes('?') ? `${baseUrl}&fmt=json3` : `${baseUrl}?fmt=json3`;
}

function isInstrumentalCaption(text: string): boolean {
  const cleaned = text.replace(/\s+/g, ' ').trim();
  if (!cleaned) return true;
  return /^[♪♫♬\s[\]()•·\-–—music]+$/i.test(cleaned) && /[♪♫♬]/.test(cleaned);
}

function decodeCaptionEntities(input: string): string {
  return input
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;|&#39;|&#x27;/gi, "'")
    .replace(/&#(\d+);/g, (_, n) => {
      const code = Number.parseInt(n, 10);
      return Number.isFinite(code) && code > 0 ? String.fromCodePoint(code) : _;
    })
    .replace(/&#x([0-9a-fA-F]+);/g, (_, hex) => {
      const code = Number.parseInt(hex, 16);
      return Number.isFinite(code) && code > 0 ? String.fromCodePoint(code) : _;
    });
}

function parseJson3Captions(body: string): LyricLineDto[] | null {
  try {
    const root = JSON.parse(body) as AnyRecord;
    const events: AnyRecord[] = Array.isArray(root?.events) ? root.events : [];
    const lines: LyricLineDto[] = [];
    for (const ev of events) {
      const startMs = Number(ev?.tStartMs);
      if (!Number.isFinite(startMs)) continue;
      const durMs = Number(ev?.dDurationMs);
      const segs: AnyRecord[] = Array.isArray(ev?.segs) ? ev.segs : [];
      if (segs.length === 0) continue;
      const raw = segs.map((s) => (typeof s?.utf8 === 'string' ? s.utf8 : '')).join('');
      const text = raw
        .replace(/\r?\n/g, '\n')
        .split('\n')
        .map((l) => l.replace(/[ \t\u00A0]+/g, ' ').trim())
        .filter(Boolean)
        .join('\n');
      if (isInstrumentalCaption(text)) continue;
      lines.push({
        timeMs: Math.max(0, Math.round(startMs)),
        endTimeMs: Number.isFinite(durMs) && durMs > 0 ? Math.round(startMs + durMs) : undefined,
        text,
      });
    }
    return lines.length > 0 ? lines.sort((a, b) => a.timeMs - b.timeMs) : null;
  } catch {
    return null;
  }
}

function parseXmlCaptions(body: string): LyricLineDto[] | null {
  const lines: LyricLineDto[] = [];
  const textRe = /<text\b([^>]*)>([\s\S]*?)<\/text>/gi;
  let match: RegExpExecArray | null;
  while ((match = textRe.exec(body)) !== null) {
    const attrs = match[1] ?? '';
    const startSec = Number.parseFloat(attrs.match(/\bstart="([^"]+)"/i)?.[1] ?? '');
    if (!Number.isFinite(startSec)) continue;
    const durSec = Number.parseFloat(attrs.match(/\bdur="([^"]+)"/i)?.[1] ?? '');
    const text = decodeCaptionEntities((match[2] ?? '').replace(/<[^>]+>/g, ''))
      .replace(/[ \t\u00A0]+/g, ' ')
      .trim();
    if (isInstrumentalCaption(text)) continue;
    const startMs = Math.max(0, Math.round(startSec * 1000));
    lines.push({
      timeMs: startMs,
      endTimeMs: Number.isFinite(durSec) && durSec > 0 ? Math.round(startMs + durSec * 1000) : undefined,
      text,
    });
  }
  if (lines.length === 0) {
    const pRe = /<p\b([^>]*)>([\s\S]*?)<\/p>/gi;
    while ((match = pRe.exec(body)) !== null) {
      const attrs = match[1] ?? '';
      const startMs = Number.parseInt(attrs.match(/\bt="([^"]+)"/i)?.[1] ?? '', 10);
      if (!Number.isFinite(startMs)) continue;
      const durMs = Number.parseInt(attrs.match(/\bd="([^"]+)"/i)?.[1] ?? '', 10);
      const text = decodeCaptionEntities((match[2] ?? '').replace(/<[^>]+>/g, ''))
        .replace(/[ \t\u00A0]+/g, ' ')
        .trim();
      if (isInstrumentalCaption(text)) continue;
      lines.push({
        timeMs: Math.max(0, startMs),
        endTimeMs: Number.isFinite(durMs) && durMs > 0 ? startMs + durMs : undefined,
        text,
      });
    }
  }
  return lines.length > 0 ? lines.sort((a, b) => a.timeMs - b.timeMs) : null;
}

function parseTranscriptCues(root: AnyRecord): LyricLineDto[] | null {
  const cues: AnyRecord[] = [];
  const walk = (node: unknown) => {
    if (!node || typeof node !== 'object') return;
    if (Array.isArray(node)) {
      for (const item of node) walk(item);
      return;
    }
    const obj = node as AnyRecord;
    if (obj.transcriptCueRenderer && typeof obj.transcriptCueRenderer === 'object') {
      cues.push(obj.transcriptCueRenderer);
    }
    for (const v of Object.values(obj)) walk(v);
  };
  walk(root);
  const lines: LyricLineDto[] = [];
  for (const cue of cues) {
    const startMs = Number.parseInt(String(cue?.startOffsetMs ?? ''), 10);
    if (!Number.isFinite(startMs)) continue;
    const durMs = Number.parseInt(String(cue?.durationMs ?? ''), 10);
    const text = textOf(cue?.cue).replace(/[ \t\u00A0]+/g, ' ').trim();
    if (isInstrumentalCaption(text)) continue;
    lines.push({
      timeMs: Math.max(0, startMs),
      endTimeMs: Number.isFinite(durMs) && durMs > 0 ? startMs + durMs : undefined,
      text,
    });
  }
  return lines.length > 0 ? lines.sort((a, b) => a.timeMs - b.timeMs) : null;
}

function encodeTranscriptParams(videoId: string): string {
  // Minimal protobuf encoding for field 1 (string) = videoId.
  const idBytes = Buffer.from(videoId, 'utf8');
  return Buffer.concat([Buffer.from([0x0a, idBytes.length]), idBytes]).toString('base64');
}

function findNestedArray(node: unknown, key: string): AnyRecord[] | null {
  if (!node || typeof node !== 'object') return null;
  if (Array.isArray(node)) {
    for (const item of node) {
      const hit = findNestedArray(item, key);
      if (hit) return hit;
    }
    return null;
  }
  const obj = node as AnyRecord;
  if (Array.isArray(obj[key])) return obj[key];
  for (const val of Object.values(obj)) {
    const hit = findNestedArray(val, key);
    if (hit) return hit;
  }
  return null;
}

function findNestedObject(node: unknown, key: string): AnyRecord | null {
  if (!node || typeof node !== 'object') return null;
  if (Array.isArray(node)) {
    for (const item of node) {
      const hit = findNestedObject(item, key);
      if (hit) return hit;
    }
    return null;
  }
  const obj = node as AnyRecord;
  if (obj[key] && typeof obj[key] === 'object' && !Array.isArray(obj[key])) return obj[key];
  for (const val of Object.values(obj)) {
    const hit = findNestedObject(val, key);
    if (hit) return hit;
  }
  return null;
}
