import { LruCache } from './lru.js';
import type { AudioPreviewDto } from './types.js';

const YOUTUBE_ID_RE = /^[A-Za-z0-9_-]{11}$/;
export const IOS_PLAYER_USER_AGENT =
  'com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)';
const IOS_CLIENT_VERSION = '20.10.4';

export interface ResolvedAudioStream {
  url: string;
  contentType: string;
  contentLength?: number;
  durationMs?: number;
}

export interface BufferedPreviewClip {
  buffer: Buffer;
  contentType: string;
  durationMs?: number;
}

const PREVIEW_CAP_BYTES = 1_048_576; // YouTube IOS client allows bytes 0..1048575 without a PoToken.

/**
 * Finds the end of the last complete top-level fMP4 `mdat` box inside `buf`
 * so browsers receive a cleanly terminated ~60s MP4 preview with zero decode/EOF errors.
 */
export function trimToCompleteFmp4(buf: Buffer): Buffer {
  let off = 0;
  let lastCompleteMdatEnd = 0;
  while (off + 8 <= buf.length) {
    const size = buf.readUInt32BE(off);
    const type = buf.toString('ascii', off + 4, off + 8);
    if (size < 8 || off + size > buf.length) break;
    if (type === 'mdat') lastCompleteMdatEnd = off + size;
    off += size;
  }
  return lastCompleteMdatEnd > 0 ? buf.subarray(0, lastCompleteMdatEnd) : buf;
}

export function isValidVideoId(id: string): boolean {
  return YOUTUBE_ID_RE.test(id.trim());
}

const ALLOWED_PREVIEW_HOSTS = [
  /^audio-ssl\.itunes\.apple\.com$/i,
  /^[a-z0-9-]+\.mzstatic\.com$/i,
  /^(?:e-)?cdn[st]-preview-[a-z0-9]+\.dzcdn\.net$/i,
  /^cdnt-preview\.dzcdn\.net$/i,
];

export function isAllowedPreviewAudioUrl(rawUrl: string): boolean {
  try {
    const url = new URL(rawUrl);
    if (url.protocol !== 'https:') return false;
    if (url.username || url.password) return false;
    return ALLOWED_PREVIEW_HOSTS.some((re) => re.test(url.hostname));
  } catch {
    return false;
  }
}

export function toProxiedPreviewUrl(rawUrl: string): string {
  return `/api/guest/preview/audio?url=${encodeURIComponent(rawUrl)}`;
}

export function cleanSearchTerm(s: string): string {
  return s
    .replace(/\s*-\s*topic\s*$/i, '')
    .replace(/\((?:official|lyric|lyrics|audio|music\s+video|visualizer|remaster(?:ed)?|live|feat\.?|ft\.?)[^)]*\)/gi, '')
    .replace(/\[[^\]]*\]/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function norm(s: string): string {
  return cleanSearchTerm(s)
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s]/gu, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

function scoreCandidate(params: {
  candTitle: string;
  candArtist: string;
  candDurationMs?: number;
  cleanTitle: string;
  cleanArtist: string;
  durationMs?: number;
}): number {
  const rTitle = norm(params.candTitle);
  const rArtist = norm(params.candArtist);
  let score = 0;

  if (params.cleanTitle && rTitle === params.cleanTitle) score += 50;
  else if (params.cleanTitle && (rTitle.includes(params.cleanTitle) || params.cleanTitle.includes(rTitle))) score += 25;

  if (params.cleanArtist && rArtist === params.cleanArtist) score += 40;
  else if (params.cleanArtist && (rArtist.includes(params.cleanArtist) || params.cleanArtist.includes(rArtist))) score += 20;

  if (params.durationMs && typeof params.candDurationMs === 'number') {
    const diff = Math.abs(params.durationMs - params.candDurationMs);
    if (diff < 4000) score += 15;
    else if (diff < 12_000) score += 5;
  }
  return score;
}

export class PreviewService {
  private readonly cache = new LruCache<AudioPreviewDto | null>(400, 6 * 3600_000);
  private readonly streamCache = new LruCache<ResolvedAudioStream>(200, 30 * 60_000);
  private readonly clipCache = new LruCache<BufferedPreviewClip>(16, 15 * 60_000);
  private readonly pendingClips = new Map<string, Promise<BufferedPreviewClip | null>>();

  invalidateYoutubeAudio(videoId: string): void {
    const id = videoId.trim();
    this.streamCache.delete(id);
    this.clipCache.delete(id);
  }

  /**
   * Fetches and caches the first ~60s of a YouTube `itag=140` fMP4 stream starting at 0:00,
   * trimmed cleanly on a complete `mdat` box boundary so any browser Range seek succeeds with 206.
   */
  async getYoutubePreviewClip(videoId: string): Promise<BufferedPreviewClip | null> {
    const cleanId = videoId.trim();
    if (!isValidVideoId(cleanId)) return null;
    const cached = this.clipCache.get(cleanId);
    if (cached) return cached;
    const inFlight = this.pendingClips.get(cleanId);
    if (inFlight) return inFlight;
    const promise = this.downloadYoutubePreviewClip(cleanId).finally(() => {
      this.pendingClips.delete(cleanId);
    });
    this.pendingClips.set(cleanId, promise);
    return promise;
  }

  private async downloadYoutubePreviewClip(videoId: string): Promise<BufferedPreviewClip | null> {
    const cleanId = videoId.trim();
    if (!isValidVideoId(cleanId)) return null;
    const cached = this.clipCache.get(cleanId);
    if (cached) return cached;

    for (let attempt = 0; attempt < 2; attempt++) {
      const stream = await this.resolveYoutubeAudio(cleanId);
      if (!stream) return null;
      const total = stream.contentLength;
      const end =
        total !== undefined ? Math.min(PREVIEW_CAP_BYTES - 1, total - 1) : PREVIEW_CAP_BYTES - 1;
      try {
        const res = await fetch(stream.url, {
          headers: {
            'User-Agent': IOS_PLAYER_USER_AGENT,
            Range: `bytes=0-${end}`,
          },
          signal: AbortSignal.timeout(10_000),
        });
        if (res.status === 403 || res.status === 410) {
          this.streamCache.delete(cleanId);
          continue;
        }
        if (res.status !== 200 && res.status !== 206) return null;
        const raw = Buffer.from(await res.arrayBuffer());
        if (raw.length < 1024) return null;
        const trimmed = stream.contentType === 'audio/mp4' ? trimToCompleteFmp4(raw) : raw;
        const estimatedDurMs =
          stream.durationMs && total && total > 0
            ? Math.max(10_000, Math.round((stream.durationMs * trimmed.length) / total))
            : stream.durationMs;
        const clip: BufferedPreviewClip = {
          buffer: trimmed,
          contentType: stream.contentType,
          durationMs: estimatedDurMs,
        };
        this.clipCache.set(cleanId, clip, 15 * 60_000);
        return clip;
      } catch {
        return null;
      }
    }
    return null;
  }

  async resolveYoutubeAudio(videoId: string): Promise<ResolvedAudioStream | null> {
    const cleanId = videoId.trim();
    if (!isValidVideoId(cleanId)) return null;
    const cached = this.streamCache.get(cleanId);
    if (cached && cached.url) return cached;

    try {
      const res = await fetch('https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'User-Agent': IOS_PLAYER_USER_AGENT,
          'X-YouTube-Client-Name': '5',
          'X-YouTube-Client-Version': IOS_CLIENT_VERSION,
        },
        body: JSON.stringify({
          videoId: cleanId,
          context: {
            client: {
              clientName: 'IOS',
              clientVersion: IOS_CLIENT_VERSION,
              deviceMake: 'Apple',
              deviceModel: 'iPhone16,2',
              osName: 'iPhone',
              osVersion: '18.3.2.22D82',
              hl: 'en',
              gl: 'US',
            },
          },
        }),
        signal: AbortSignal.timeout(5500),
      });
      if (!res.ok) return null;
      const data = (await res.json()) as {
        playabilityStatus?: { status?: string };
        streamingData?: { adaptiveFormats?: any[] };
      };
      if (data?.playabilityStatus?.status !== 'OK') return null;
      const formats = Array.isArray(data?.streamingData?.adaptiveFormats)
        ? data.streamingData!.adaptiveFormats
        : [];
      const audioFormats = formats.filter(
        (f) => typeof f?.mimeType === 'string' && f.mimeType.startsWith('audio/') && typeof f?.url === 'string' && f.url,
      );
      if (audioFormats.length === 0) return null;

      const pick =
        audioFormats.find((f) => f.itag === 140) ??
        audioFormats.find((f) => String(f.mimeType).includes('audio/mp4')) ??
        audioFormats.find((f) => f.itag === 251) ??
        audioFormats.find((f) => f.itag === 250) ??
        audioFormats.find((f) => f.itag === 249) ??
        audioFormats[0];

      const mimeRaw = String(pick.mimeType || 'audio/mp4').toLowerCase();
      const contentType = mimeRaw.includes('webm') ? 'audio/webm' : 'audio/mp4';
      const parsedLen = pick.contentLength !== undefined ? Number.parseInt(String(pick.contentLength), 10) : NaN;
      const parsedDur = pick.approxDurationMs !== undefined ? Number.parseInt(String(pick.approxDurationMs), 10) : NaN;
      const resolved: ResolvedAudioStream = {
        url: String(pick.url),
        contentType,
        contentLength: Number.isFinite(parsedLen) && parsedLen > 0 ? parsedLen : undefined,
        durationMs: Number.isFinite(parsedDur) && parsedDur > 0 ? parsedDur : undefined,
      };
      this.streamCache.set(cleanId, resolved, 30 * 60_000);
      return resolved;
    } catch {
      return null;
    }
  }

  async lookup(params: {
    videoId?: string;
    title: string;
    artist: string;
    durationMs?: number;
  }): Promise<AudioPreviewDto | null> {
    if (params.videoId && isValidVideoId(params.videoId)) {
      const cleanId = params.videoId.trim();
      const cachedClip = this.clipCache.get(cleanId);
      if (cachedClip) {
        return {
          previewUrl: `/api/guest/preview/stream?videoId=${encodeURIComponent(cleanId)}`,
          durationMs: cachedClip.durationMs ?? params.durationMs,
          syncedWithLyrics: true,
        };
      }
      // Resolve the stream URL only; the ~1MB clip download happens lazily
      // when the client actually requests the stream endpoint, so opening
      // the preview sheet no longer waits on it.
      const stream = await this.resolveYoutubeAudio(cleanId);
      if (stream) {
        return {
          previewUrl: `/api/guest/preview/stream?videoId=${encodeURIComponent(cleanId)}`,
          durationMs: stream.durationMs ?? params.durationMs,
          syncedWithLyrics: true,
        };
      }
    }

    const searchTitle = cleanSearchTerm(params.title);
    const searchArtist = cleanSearchTerm(params.artist);
    const cleanTitle = norm(params.title);
    const cleanArtist = norm(params.artist);
    const key = `${cleanTitle}|${cleanArtist}`;
    const cached = this.cache.get(key);
    if (cached !== undefined) return cached;

    try {
      const fullTerm = `${searchTitle} ${searchArtist}`.trim();
      const itunesResult =
        (await this.searchItunes(fullTerm, cleanTitle, cleanArtist, params.durationMs, 20)) ??
        (searchTitle && searchTitle !== fullTerm
          ? await this.searchItunes(searchTitle, cleanTitle, cleanArtist, params.durationMs, 25)
          : null);

      const matched =
        itunesResult ??
        (await this.searchDeezer(fullTerm, cleanTitle, cleanArtist, params.durationMs, 20)) ??
        (searchTitle && searchTitle !== fullTerm
          ? await this.searchDeezer(searchTitle, cleanTitle, cleanArtist, params.durationMs, 25)
          : null);

      if (!matched) {
        this.cache.set(key, null, 5 * 60_000);
        return null;
      }

      const finalPreview: AudioPreviewDto = isAllowedPreviewAudioUrl(matched.previewUrl)
        ? { ...matched, previewUrl: toProxiedPreviewUrl(matched.previewUrl), syncedWithLyrics: false }
        : { ...matched, syncedWithLyrics: false };
      this.cache.set(key, finalPreview);
      return finalPreview;
    } catch {
      this.cache.set(key, null, 5 * 60_000);
      return null;
    }
  }

  private async searchItunes(
    term: string,
    cleanTitle: string,
    cleanArtist: string,
    durationMs: number | undefined,
    minScore: number,
  ): Promise<AudioPreviewDto | null> {
    if (!term) return null;
    try {
      const url = `https://itunes.apple.com/search?term=${encodeURIComponent(term)}&media=music&entity=song&limit=6`;
      const res = await fetch(url, { signal: AbortSignal.timeout(4500) });
      if (!res.ok) return null;
      const data = (await res.json()) as { results?: any[] };
      const results = Array.isArray(data?.results) ? data.results : [];
      let bestScore = -1;
      let best: any = null;

      for (const r of results) {
        if (typeof r?.previewUrl !== 'string' || !r.previewUrl) continue;
        const score = scoreCandidate({
          candTitle: String(r.trackName ?? ''),
          candArtist: String(r.artistName ?? ''),
          candDurationMs: typeof r.trackTimeMillis === 'number' ? r.trackTimeMillis : undefined,
          cleanTitle,
          cleanArtist,
          durationMs,
        });
        if (score > bestScore) {
          bestScore = score;
          best = r;
        }
      }

      if (!best || bestScore < minScore) return null;

      const artworkUrl =
        typeof best.artworkUrl100 === 'string'
          ? best.artworkUrl100.replace('100x100bb', '600x600bb')
          : undefined;
      return {
        previewUrl: best.previewUrl,
        artworkUrl,
        appleTrackName: best.trackName,
        appleArtistName: best.artistName,
        durationMs: typeof best.trackTimeMillis === 'number' ? best.trackTimeMillis : undefined,
      };
    } catch {
      return null;
    }
  }

  private async searchDeezer(
    term: string,
    cleanTitle: string,
    cleanArtist: string,
    durationMs: number | undefined,
    minScore: number,
  ): Promise<AudioPreviewDto | null> {
    if (!term) return null;
    try {
      const url = `https://api.deezer.com/search?q=${encodeURIComponent(term)}&limit=6`;
      const res = await fetch(url, { signal: AbortSignal.timeout(4500) });
      if (!res.ok) return null;
      const data = (await res.json()) as { data?: any[] };
      const results = Array.isArray(data?.data) ? data.data : [];
      let bestScore = -1;
      let best: any = null;

      for (const r of results) {
        if (typeof r?.preview !== 'string' || !r.preview) continue;
        const candDurationMs = typeof r.duration === 'number' ? r.duration * 1000 : undefined;
        const score = scoreCandidate({
          candTitle: String(r.title ?? ''),
          candArtist: String(r.artist?.name ?? ''),
          candDurationMs,
          cleanTitle,
          cleanArtist,
          durationMs,
        });
        if (score > bestScore) {
          bestScore = score;
          best = r;
        }
      }

      if (!best || bestScore < minScore) return null;

      const artworkUrl =
        typeof best.album?.cover_xl === 'string'
          ? best.album.cover_xl
          : typeof best.album?.cover_big === 'string'
            ? best.album.cover_big
            : undefined;
      return {
        previewUrl: best.preview,
        artworkUrl,
        appleTrackName: best.title,
        appleArtistName: best.artist?.name,
        durationMs: typeof best.duration === 'number' ? best.duration * 1000 : undefined,
      };
    } catch {
      return null;
    }
  }
}
