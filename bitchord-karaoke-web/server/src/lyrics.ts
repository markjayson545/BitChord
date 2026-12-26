import { LruCache } from './lru.js';
import type { InnertubeClient } from './innertube.js';
import type { LyricLineDto, LyricWordDto, LyricsResultDto } from './types.js';

const YOUTUBE_ID_RE = /^[A-Za-z0-9_-]{11}$/;

const LYRICS_CREDIT_PATTERNS = [
  /\s*[(\[]\s*(?:feat|ft|featuring|with)\b[^)\]]*[)\]]/gi,
  /\s+(?:feat|ft|featuring)\.?\s+.*$/gi,
  /\s*[(\[]\s*(?:official\s*)?(?:music\s*)?(?:video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m\/?v|hd|hq|4k|full\s*song)\s*[)\]]/gi,
  /\s*[(\[]\s*official\s*[)\]]/gi,
];

/**
 * Mirrors BitChord's `LyricsQuery.forLyricsSearch()`:
 * strips featuring credits and YouTube upload tags while preserving edition qualifiers
 * like `(Remix)`, `(Acoustic)`, `(Live)`, `(Remastered)`.
 */
export function forLyricsSearch(title: string): string {
  let name = title;
  for (const re of LYRICS_CREDIT_PATTERNS) {
    name = name.replace(re, ' ');
  }
  const cleaned = name
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/[,\-–—]+$/g, '')
    .trim();
  return cleaned || title.trim();
}

const PLACEHOLDER_ARTISTS = new Set([
  'song',
  'video',
  'album',
  'single',
  'ep',
  'playlist',
  'artist',
  'unknown',
]);

/** Mirrors BitChord's `LyricsQuery.artistForLyricsSearch()`. */
export function artistForLyricsSearch(artist: string): string {
  const cleaned = artist.replace(/\s*-\s*Topic$/i, '').trim();
  if (!cleaned || PLACEHOLDER_ARTISTS.has(cleaned.toLowerCase())) return '';
  return cleaned;
}

function primaryArtistOf(artist: string): string {
  const base = artistForLyricsSearch(artist);
  const first = base.split(/\s*(?:,|&|\bx\b|\bfeat\.?\b|\bft\.?\b|\band\b)\s*/i)[0]?.trim();
  return first || base;
}

const LYRICS_PLUS_MIRRORS = [
  'https://lyricsplus.prjktla.my.id',
  'https://lyricsplus.atomix.one',
  'https://lyricsplus.binimum.org',
  'https://lyricsplus.prjktla.workers.dev',
  'https://lyricsplus-seven.vercel.app',
  'https://lyrics-plus-backend.vercel.app',
];

const BETTER_LYRICS_BASE = 'https://lyrics-api.boidu.dev/getLyrics';
const LRCLIB_BASE = 'https://lrclib.net/api';

let lastGoodLyricsPlusMirror: string | null = null;

function parseTimestampMs(raw: string): number | null {
  const s = raw.trim();
  if (!s) return null;
  if (/^\d+(\.\d+)?s$/.test(s)) return Math.round(Number.parseFloat(s) * 1000);
  if (/^\d+(\.\d+)?ms$/.test(s)) return Math.round(Number.parseFloat(s));
  const match = s.match(/^(?:(\d+):)?(?:(\d+):)?(\d+(?:\.\d+)?)$/);
  if (!match) return null;
  const hasHours = match[2] !== undefined;
  const h = hasHours ? Number.parseInt(match[1] ?? '0', 10) : 0;
  const m = hasHours ? Number.parseInt(match[2] ?? '0', 10) : Number.parseInt(match[1] ?? '0', 10);
  const sec = Number.parseFloat(match[3] ?? '0');
  return Math.round((h * 3600 + m * 60 + sec) * 1000);
}

function decodeXmlEntities(text: string): string {
  return text
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'");
}

function mergeLyricsPlusSyllables(raw: any[]): LyricWordDto[] {
  const words: LyricWordDto[] = [];
  let prevEndedWithSpace = true;
  for (const syl of raw) {
    const text = typeof syl?.text === 'string' ? syl.text : '';
    const time = typeof syl?.time === 'number' ? syl.time : null;
    const dur = typeof syl?.duration === 'number' ? syl.duration : 0;
    if (!text || time === null) continue;
    const trimmed = text.trim();
    if (!trimmed) {
      prevEndedWithSpace = true;
      continue;
    }
    const startMs = Math.round(time);
    const endMs = Math.max(startMs, Math.round(time + dur));
    const startsWithSpace = /^\s/.test(text);
    const endsWithSpace = /\s$/.test(text);
    const prev = words[words.length - 1];
    if (prev && !prevEndedWithSpace && !startsWithSpace) {
      prev.text += trimmed;
      prev.endMs = Math.max(prev.endMs, endMs);
    } else {
      words.push({ startMs, endMs, text: trimmed });
    }
    prevEndedWithSpace = endsWithSpace;
  }
  return words;
}

export function parseLyricsPlusResponse(payload: any): LyricLineDto[] {
  const arr: any[] = Array.isArray(payload?.lyrics) ? payload.lyrics : [];
  const lines: LyricLineDto[] = [];
  for (const row of arr) {
    const time = typeof row?.time === 'number' ? Math.round(row.time) : null;
    if (time === null) continue;
    const dur = typeof row?.duration === 'number' ? Math.round(row.duration) : 0;
    const words = Array.isArray(row?.syllabus) ? mergeLyricsPlusSyllables(row.syllabus) : [];
    const isBackground = Boolean(row?.isBackground || row?.element?.isBackground);
    if (words.length > 0) {
      lines.push({
        timeMs: Math.min(time, words[0].startMs),
        endTimeMs: Math.max(time + dur, words[words.length - 1].endMs) || undefined,
        text: words.map((w) => w.text).join(' '),
        words,
        isBackground,
      });
    } else if (typeof row?.text === 'string' && row.text.trim()) {
      lines.push({
        timeMs: time,
        endTimeMs: dur > 0 ? time + dur : undefined,
        text: row.text.trim(),
        isBackground,
      });
    }
  }
  return lines.sort((a, b) => a.timeMs - b.timeMs);
}

export function parseTtmlLyrics(ttml: string): LyricLineDto[] {
  const lines: LyricLineDto[] = [];
  const pRegex = /<p\b([^>]*)>([\s\S]*?)<\/p>/gi;
  let pMatch: RegExpExecArray | null;
  while ((pMatch = pRegex.exec(ttml)) !== null) {
    const attrs = pMatch[1] ?? '';
    const inner = pMatch[2] ?? '';
    const beginAttr = attrs.match(/\bbegin="([^"]+)"/i)?.[1];
    const endAttr = attrs.match(/\bend="([^"]+)"/i)?.[1];
    const isBackground = /ttm:role="x-bg"/i.test(attrs);
    const pStart = beginAttr ? parseTimestampMs(beginAttr) : null;
    const pEnd = endAttr ? parseTimestampMs(endAttr) : null;

    const words: LyricWordDto[] = [];
    const spanRegex = /<span\b([^>]*)>([\s\S]*?)<\/span>(\s*)/gi;
    let sMatch: RegExpExecArray | null;
    while ((sMatch = spanRegex.exec(inner)) !== null) {
      const sAttrs = sMatch[1] ?? '';
      if (/ttm:role="x-bg"/i.test(sAttrs)) continue;
      const sb = sAttrs.match(/\bbegin="([^"]+)"/i)?.[1];
      const se = sAttrs.match(/\bend="([^"]+)"/i)?.[1];
      const sStart = sb ? parseTimestampMs(sb) : null;
      const sEnd = se ? parseTimestampMs(se) : sStart;
      const rawText = decodeXmlEntities((sMatch[2] ?? '').replace(/<[^>]+>/g, ''));
      const trailingSpace = (sMatch[3] ?? '').length > 0;
      const trimmed = rawText.trim();
      if (!trimmed || sStart === null) continue;
      const prev = words[words.length - 1];
      if (prev && !(prev as any)._closed && !/^\s/.test(rawText)) {
        prev.text += trimmed;
        prev.endMs = Math.max(prev.endMs, sEnd ?? sStart);
      } else {
        const w: LyricWordDto & { _closed?: boolean } = {
          startMs: sStart,
          endMs: Math.max(sStart, sEnd ?? sStart),
          text: trimmed,
        };
        words.push(w);
      }
      if (trailingSpace && words.length > 0) {
        (words[words.length - 1] as any)._closed = true;
      }
    }
    for (const w of words) delete (w as any)._closed;

    if (words.length > 0) {
      lines.push({
        timeMs: pStart !== null ? Math.min(pStart, words[0].startMs) : words[0].startMs,
        endTimeMs: pEnd ?? words[words.length - 1].endMs,
        text: words.map((w) => w.text).join(' '),
        words,
        isBackground,
      });
    } else if (pStart !== null) {
      const plain = decodeXmlEntities(inner.replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ')).trim();
      if (plain) {
        lines.push({
          timeMs: pStart,
          endTimeMs: pEnd ?? undefined,
          text: plain,
          isBackground,
        });
      }
    }
  }
  return lines.sort((a, b) => a.timeMs - b.timeMs);
}

export function parseLrcLyrics(lrc: string): LyricLineDto[] {
  const lines: LyricLineDto[] = [];
  const lineRe = /\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
  for (const rawLine of lrc.split(/\r?\n/)) {
    const timestamps: number[] = [];
    let match: RegExpExecArray | null;
    lineRe.lastIndex = 0;
    while ((match = lineRe.exec(rawLine)) !== null) {
      const mins = Number.parseInt(match[1], 10);
      const secs = Number.parseInt(match[2], 10);
      const fracRaw = match[3] ?? '0';
      const ms = Number.parseInt(fracRaw.padEnd(3, '0').slice(0, 3), 10);
      timestamps.push(mins * 60_000 + secs * 1000 + ms);
    }
    const text = rawLine.replace(lineRe, '').trim();
    if (!text) continue;
    for (const ts of timestamps) {
      lines.push({ timeMs: ts, text });
    }
  }
  lines.sort((a, b) => a.timeMs - b.timeMs);
  for (let i = 0; i < lines.length - 1; i++) {
    lines[i].endTimeMs = lines[i + 1].timeMs;
  }
  return lines;
}

function classifySync(lines: LyricLineDto[]): LyricsResultDto['syncType'] {
  if (lines.length === 0) return 'none';
  if (lines.some((l) => l.words && l.words.length > 0)) return 'syllable';
  if (lines.some((l) => l.timeMs > 0)) return 'line';
  return 'plain';
}

async function fetchLyricsPlus(
  title: string,
  artist: string,
  durationMs?: number,
  album?: string,
): Promise<LyricsResultDto | null> {
  const mirrors = lastGoodLyricsPlusMirror
    ? [
        lastGoodLyricsPlusMirror,
        ...LYRICS_PLUS_MIRRORS.filter((m) => m !== lastGoodLyricsPlusMirror),
      ]
    : LYRICS_PLUS_MIRRORS;

  const params = new URLSearchParams({ title, artist });
  const seconds = durationMs ? Math.floor(durationMs / 1000) : 0;
  if (seconds > 0) params.set('duration', String(seconds));
  if (album) params.set('album', album);

  const ac = new AbortController();
  try {
    return await Promise.any(
      mirrors.map(async (host) => {
        const res = await fetch(`${host}/v2/lyrics/get?${params.toString()}`, {
          signal: AbortSignal.any([ac.signal, AbortSignal.timeout(4000)]),
        });
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const json = await res.json();
        const lines = parseLyricsPlusResponse(json);
        if (lines.length === 0) throw new Error('empty');
        lastGoodLyricsPlusMirror = host;
        ac.abort();
        return { syncType: classifySync(lines), source: 'LyricsPlus', lines };
      }),
    );
  } catch {
    return null;
  }
}

async function fetchBetterLyrics(
  title: string,
  artist: string,
  durationMs?: number,
  album?: string,
): Promise<LyricsResultDto | null> {
  const params = new URLSearchParams({ s: title, a: artist });
  const seconds = durationMs ? Math.floor(durationMs / 1000) : 0;
  if (seconds > 0) params.set('d', String(seconds));
  if (album) params.set('al', album);
  try {
    const res = await fetch(`${BETTER_LYRICS_BASE}?${params.toString()}`, {
      signal: AbortSignal.timeout(4500),
    });
    if (!res.ok) return null;
    const raw = await res.text();
    let ttml = raw;
    try {
      const parsed = JSON.parse(raw);
      if (typeof parsed?.ttml === 'string') ttml = parsed.ttml;
      else if (typeof parsed?.lyrics === 'string') ttml = parsed.lyrics;
    } catch {
      // Raw TTML
    }
    const lines = parseTtmlLyrics(ttml);
    if (lines.length === 0) return null;
    return { syncType: classifySync(lines), source: 'BetterLyrics', lines };
  } catch {
    return null;
  }
}

async function fetchLrcLib(
  title: string,
  artist: string,
  durationMs?: number,
  album?: string,
): Promise<LyricsResultDto | null> {
  const seconds = durationMs ? Math.round(durationMs / 1000) : 0;
  const pickFromEntry = (entry: any): LyricsResultDto | null => {
    if (typeof entry?.syncedLyrics === 'string' && entry.syncedLyrics.trim()) {
      const lines = parseLrcLyrics(entry.syncedLyrics);
      if (lines.length > 0) {
        return { syncType: 'line', source: 'LRCLIB', lines };
      }
    }
    if (typeof entry?.plainLyrics === 'string' && entry.plainLyrics.trim()) {
      const lines = entry.plainLyrics
        .split(/\r?\n/)
        .map((t: string) => t.trim())
        .filter(Boolean)
        .map((text: string) => ({ timeMs: 0, text }));
      if (lines.length > 0) {
        return { syncType: 'plain', source: 'LRCLIB', lines };
      }
    }
    return null;
  };

  try {
    const getParams = new URLSearchParams({ track_name: title, artist_name: artist });
    if (album) getParams.set('album_name', album);
    if (seconds > 0) getParams.set('duration', String(seconds));
    const res = await fetch(`${LRCLIB_BASE}/get?${getParams.toString()}`, {
      signal: AbortSignal.timeout(4500),
    });
    if (res.ok) {
      const picked = pickFromEntry(await res.json());
      if (picked) return picked;
    }
  } catch {
    // Try search fallback below.
  }

  try {
    const searchParams = new URLSearchParams({ q: `${title} ${artist}`.trim() });
    const res = await fetch(`${LRCLIB_BASE}/search?${searchParams.toString()}`, {
      signal: AbortSignal.timeout(4500),
    });
    if (!res.ok) return null;
    const arr: any[] = await res.json();
    if (!Array.isArray(arr) || arr.length === 0) return null;
    const synced = arr.find((e) => typeof e?.syncedLyrics === 'string' && e.syncedLyrics.trim());
    return pickFromEntry(synced ?? arr[0]);
  } catch {
    return null;
  }
}

export class LyricsService {
  private readonly cache = new LruCache<LyricsResultDto>(500, 60 * 60_000);

  constructor(private readonly innertube?: InnertubeClient) {}

  async lookup(params: {
    videoId?: string;
    title: string;
    artist: string;
    durationMs?: number;
    album?: string;
  }): Promise<LyricsResultDto> {
    const searchTitle = forLyricsSearch(params.title);
    const searchArtist = artistForLyricsSearch(params.artist);
    const primaryArtist = primaryArtistOf(params.artist);
    const durBucket = params.durationMs && params.durationMs > 0 ? Math.round(params.durationMs / 1000) : 0;
    const key = `${params.videoId ?? ''}|${searchTitle.toLowerCase()}|${searchArtist.toLowerCase()}|${durBucket > 0 ? Math.round(durBucket / 5) : 0}`;
    const cached = this.cache.get(key);
    if (cached) return cached;

    // Pass 1: cleaned title + artist (matches BitChord's LyricsRepository.kt).
    const [lp, bl] = await Promise.all([
      fetchLyricsPlus(searchTitle, searchArtist, params.durationMs, params.album),
      fetchBetterLyrics(searchTitle, searchArtist, params.durationMs, params.album),
    ]);

    const pickSyllable = (a: LyricsResultDto | null, b: LyricsResultDto | null) =>
      a?.syncType === 'syllable' ? a : b?.syncType === 'syllable' ? b : null;

    const firstSyllable = pickSyllable(lp, bl);
    if (firstSyllable) {
      this.cache.set(key, firstSyllable);
      return firstSyllable;
    }

    let bestLine: LyricsResultDto | null =
      lp?.syncType === 'line' ? lp : bl?.syncType === 'line' ? bl : lp ?? bl;

    // Pass 2: retry with primary artist / raw title if pass 1 missed syllable sync.
    if (primaryArtist.toLowerCase() !== searchArtist.toLowerCase() || searchTitle !== params.title) {
      const [lp2, bl2] = await Promise.all([
        fetchLyricsPlus(searchTitle, primaryArtist, params.durationMs, params.album),
        fetchBetterLyrics(searchTitle, primaryArtist, params.durationMs, params.album),
      ]);
      const retrySyllable = pickSyllable(lp2, bl2);
      if (retrySyllable) {
        this.cache.set(key, retrySyllable);
        return retrySyllable;
      }
      if (!bestLine || bestLine.syncType !== 'line') {
        bestLine = lp2?.syncType === 'line' ? lp2 : bl2?.syncType === 'line' ? bl2 : bestLine ?? lp2 ?? bl2;
      }
    }

    if (bestLine && bestLine.syncType === 'line') {
      this.cache.set(key, bestLine);
      return bestLine;
    }

    // Pass 3: LRCLIB fallback (cleaned title + artist, then primary artist).
    const lrc =
      (await fetchLrcLib(searchTitle, searchArtist, params.durationMs, params.album)) ??
      (primaryArtist.toLowerCase() !== searchArtist.toLowerCase()
        ? await fetchLrcLib(searchTitle, primaryArtist, params.durationMs, params.album)
        : null);
    if (lrc && (lrc.syncType === 'line' || !bestLine)) {
      this.cache.set(key, lrc);
      return lrc;
    }

    if (bestLine && bestLine.lines.length > 0) {
      this.cache.set(key, bestLine);
      return bestLine;
    }

    // Pass 4: YouTube Music's own Lyrics tab for exact videoId (mirrors YouTubeMusicLyrics).
    if (this.innertube && params.videoId && YOUTUBE_ID_RE.test(params.videoId.trim())) {
      const ytLines = await this.innertube.lyrics(params.videoId.trim()).catch(() => null);
      if (ytLines && ytLines.length > 0) {
        const ytResult: LyricsResultDto = {
          syncType: classifySync(ytLines),
          source: 'YouTube Music',
          lines: ytLines,
        };
        this.cache.set(key, ytResult);
        return ytResult;
      }
    }

    const empty: LyricsResultDto = { syncType: 'none', lines: [] };
    // Short miss cache so transient provider/network glitches recover quickly.
    this.cache.set(key, empty, 20_000);
    return empty;
  }
}
