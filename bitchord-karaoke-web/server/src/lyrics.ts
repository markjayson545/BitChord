import { LruCache } from './lru.js';
import type { InnertubeClient } from './innertube.js';
import type { LyricLineDto, LyricWordDto, LyricsResultDto } from './types.js';

const YOUTUBE_ID_RE = /^[A-Za-z0-9_-]{11}$/;

const UPLOAD_TAIL_RE =
  /^(?:official\s*)?(?:music\s*)?(?:video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m\/?v|hd|hq|4k|full\s*song)\b/i;

const UPLOAD_NOISE_PATTERNS = [
  /\s*[(\[【（]\s*(?:official\s*)?(?:music\s*)?(?:video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m\/?v|hd|hq|4k|full\s*song)\s*[)\]】）]/gi,
  /\s*[(\[【（]\s*official\s*[)\]】）]/gi,
  /\s+\b(?:official\s+(?:music\s+)?(?:video|audio)|lyrical\s+video|4k\s+video|hd\s+video)\s*$/gi,
];

const BRACKETED_CREDIT_PATTERNS = [
  /\s*[(\[（]\s*(feat|ft|featuring|with)\.?\s+([^)\]）]+)[)\]）]/gi,
  /\s*[(\[（]\s*(part)\.\s+(?!\d|[ivx]+\b)([^)\]）]+)[)\]）]/gi,
];

// Unbracketed featuring credits: stop before the next bracket or separator so
// "Bad Blood feat. Kendrick Lamar (Taylor's Version)" keeps "(Taylor's Version)".
const UNBRACKETED_CREDIT_RE =
  /\s+(feat|ft|featuring)\.?\s+([^(\[（【|\-–—]+?)(?=\s*(?:[(\[（【|]|\s+[-–—]\s+|$))/gi;

const ARTIST_FEAT_CLAUSE_RE = /\s+(?:feat|ft|featuring)\.?\s+(.+)$/i;

const CREDIT_ARTIST_SEPARATORS_RE = /\s*(?:,|&|;|\/|\s+and\s+|\s+x\s+|\s+with\s+)\s*/i;
const LEADING_MORE_QUALIFIER_RE = /^more\s+/i;
const CREDIT_JUNK_RE = /^(?:\d+|[ivx]+)$/i;

const ANY_BRACKETED_RE = /[(\[（【]([^)\]）】]*)[)\]）】]/g;
const DASH_TAIL_RE = /\s+[-–—]\s+(.+)$/;
const IS_FEAT_SEGMENT_RE = /^(?:feat|ft|featuring|with|part)\.?\s+/i;
const PT_BR_PART_CREDIT_RE = /^part\.\s+(?!\d|[ivx]+\b)/i;
const MINUTE_RE = /\b(\d+)\s*min(?:ute)?s?\b/g;
const PART_NUM_RE = /\b(?:part|pt)\s+(\d+|[ivx]+)\b/g;
const QUALIFIED_VERSION_RE = /\b([a-z0-9]+)\s+(?:version|ver)\b/g;

const ARTIST_SEPARATORS_RE =
  /\s*(?:,|，|&|＆|;|\/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+|\s+featuring\s+|、|・)\s*/i;

const NEUTRAL_SEGMENTS = new Set([
  'album version',
  'original mix',
  'original version',
  'original',
  'deluxe',
  'deluxe edition',
  'expanded edition',
  'bonus track',
  'stereo',
  'mono',
  'standard edition',
  'special edition',
]);
const NEUTRAL_VERSION_QUALIFIERS = new Set(['album', 'original', 'standard', 'the']);
const UPLOAD_SEGMENT_RE =
  /^(?:official\s*)?(?:music\s*)?(?:video|audio|visualizer|visualiser|lyric\s*video|lyrics\s*video|lyrics|mv|m\s*v|hd|hq|4k|full\s*song)$/;
const REMASTER_SEGMENT_RE = /^(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?$/;

const STYLE_TOKEN_MAP: Record<string, string> = {
  live: 'live',
  remix: 'remix',
  remixed: 'remix',
  mix: 'mix',
  mixed: 'mixed',
  acoustic: 'acoustic',
  unplugged: 'unplugged',
  instrumental: 'instrumental',
  karaoke: 'karaoke',
  acapella: 'acapella',
  cappella: 'acapella',
  demo: 'demo',
  edit: 'edit',
  cover: 'cover',
  sped: 'sped',
  slowed: 'slowed',
  reverb: 'reverb',
  nightcore: 'nightcore',
  lofi: 'lofi',
  orchestral: 'orchestral',
  extended: 'extended',
  piano: 'piano',
  guitar: 'guitar',
  stripped: 'stripped',
  reprise: 'reprise',
  dub: 'dub',
  club: 'club',
  mashup: 'mashup',
  medley: 'medley',
  vip: 'vip',
  short: 'short',
  radio: 'radio',
  single: 'single',
  clean: 'clean',
  explicit: 'explicit',
  censored: 'censored',
  solo: 'solo',
  duet: 'duet',
  chopped: 'chopped',
  screwed: 'screwed',
  '8d': '8d',
  vault: 'vault',
};

const LANGUAGE_MAP: Record<string, string> = {
  japanese: 'lang_ja',
  jp: 'lang_ja',
  jpn: 'lang_ja',
  korean: 'lang_ko',
  kr: 'lang_ko',
  kor: 'lang_ko',
  english: 'lang_en',
  eng: 'lang_en',
  spanish: 'lang_es',
  esp: 'lang_es',
  chinese: 'lang_zh',
  mandarin: 'lang_zh',
  cantonese: 'lang_zh',
  cn: 'lang_zh',
  french: 'lang_fr',
  portuguese: 'lang_pt',
  hindi: 'lang_hi',
  tamil: 'lang_ta',
  telugu: 'lang_te',
};

export interface LyricsQuery {
  rawTitle: string;
  rawArtist: string;
  uploadCleanedTitle: string;
  strippedTitle: string;
  searchArtist: string;
  featuredArtists: string[];
  fullArtist: string;
  queryVariants: Array<{ title: string; artist: string }>;
}

export interface TrackCandidate {
  title?: string | null;
  artist?: string | null;
  album?: string | null;
  durationSec?: number | null;
}

export interface ParsedTtmlDocument {
  lines: LyricLineDto[];
  bodyDurationMs?: number;
}

function normalizeMatchText(value: string): string {
  return value
    .normalize('NFD')
    .replace(/\p{Mn}+/gu, '')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

function cleanSpacing(value: string): string {
  return value.replace(/\s+/g, ' ').trim().replace(/[,\-–—]+$/g, '').trim();
}

function stripUploadNoise(title: string): string {
  let name = title;
  const pipeIdx = name.indexOf(' | ');
  if (pipeIdx > 0 && UPLOAD_TAIL_RE.test(name.slice(pipeIdx + 3).trim())) {
    name = name.slice(0, pipeIdx);
  }
  for (const re of UPLOAD_NOISE_PATTERNS) {
    name = name.replace(re, ' ');
  }
  return cleanSpacing(name) || title.trim();
}

function stripFeaturingCredits(title: string): string {
  let name = title;
  for (const re of BRACKETED_CREDIT_PATTERNS) {
    name = name.replace(re, ' ');
  }
  name = name.replace(UNBRACKETED_CREDIT_RE, ' ');
  return cleanSpacing(name);
}

function splitCreditArtists(raw: string): string[] {
  return raw
    .split(CREDIT_ARTIST_SEPARATORS_RE)
    .map((p) => p.trim().replace(/[.,;\-–—]+$/g, '').replace(LEADING_MORE_QUALIFIER_RE, '').trim())
    .filter((p) => p.length > 0 && !CREDIT_JUNK_RE.test(p));
}

function extractFeaturedArtistsFromTitle(title: string): string[] {
  const found: string[] = [];
  for (const re of BRACKETED_CREDIT_PATTERNS) {
    re.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = re.exec(title)) !== null) {
      found.push(...splitCreditArtists(m[2] ?? ''));
    }
  }
  UNBRACKETED_CREDIT_RE.lastIndex = 0;
  let um: RegExpExecArray | null;
  while ((um = UNBRACKETED_CREDIT_RE.exec(title)) !== null) {
    found.push(...splitCreditArtists(um[2] ?? ''));
  }
  return found;
}

function extractFeaturedArtistsFromArtist(artist: string): string[] {
  const m = artist.match(ARTIST_FEAT_CLAUSE_RE);
  return m?.[1] ? splitCreditArtists(m[1]) : [];
}

function artistsOf(artist: string): string[] {
  return artist
    .split(ARTIST_SEPARATORS_RE)
    .map(normalizeMatchText)
    .filter(Boolean);
}

function artistMatches(a: string, b: string): boolean {
  const na = normalizeMatchText(a);
  const nb = normalizeMatchText(b);
  return na.length > 0 && na === nb;
}

function coreOfTitle(title: string): string {
  const withoutBrackets = title.replace(ANY_BRACKETED_RE, ' ');
  const withoutFeats = withoutBrackets.replace(UNBRACKETED_CREDIT_RE, ' ');
  const head = withoutFeats
    .split(' - ')[0]
    .split(' – ')[0]
    .split(' — ')[0]
    .split(' | ')[0];
  return normalizeMatchText(head) || normalizeMatchText(title);
}

function versionTokensOf(title: string): Set<string> {
  const tokens = new Set<string>();
  const segments: string[] = [];
  ANY_BRACKETED_RE.lastIndex = 0;
  let m: RegExpExecArray | null;
  while ((m = ANY_BRACKETED_RE.exec(title)) !== null) {
    segments.push(m[1] ?? '');
  }
  const dash = title.match(DASH_TAIL_RE)?.[1];
  if (dash) segments.push(dash);

  for (const rawSeg of segments) {
    const trimmed = rawSeg.trim();
    if (!trimmed) continue;
    if (IS_FEAT_SEGMENT_RE.test(trimmed)) {
      const creditBody = trimmed.replace(IS_FEAT_SEGMENT_RE, '').trim();
      if (LEADING_MORE_QUALIFIER_RE.test(creditBody)) tokens.add('more');
      continue;
    }
    const norm = normalizeMatchText(trimmed);
    if (!norm) continue;
    if (
      NEUTRAL_SEGMENTS.has(norm) ||
      UPLOAD_SEGMENT_RE.test(norm) ||
      REMASTER_SEGMENT_RE.test(norm) ||
      (norm.startsWith('from ') && !norm.includes('vault'))
    ) {
      continue;
    }

    const before = tokens.size;
    const words = norm.split(' ').filter(Boolean);

    MINUTE_RE.lastIndex = 0;
    let mm: RegExpExecArray | null;
    while ((mm = MINUTE_RE.exec(norm)) !== null) tokens.add(`${mm[1]}min`);
    if (norm.includes('tv size')) tokens.add('tv_size');
    if (norm.includes('from the vault')) tokens.add('vault');
    if (!PT_BR_PART_CREDIT_RE.test(trimmed)) {
      PART_NUM_RE.lastIndex = 0;
      let pm: RegExpExecArray | null;
      while ((pm = PART_NUM_RE.exec(norm)) !== null) tokens.add(`part_${pm[1]}`);
    }
    for (const w of words) {
      if (LANGUAGE_MAP[w]) tokens.add(LANGUAGE_MAP[w]);
      if (STYLE_TOKEN_MAP[w]) tokens.add(STYLE_TOKEN_MAP[w]);
    }

    const normNoApos = normalizeMatchText(trimmed.replace(/['\u2019]/g, ''));
    QUALIFIED_VERSION_RE.lastIndex = 0;
    let qm: RegExpExecArray | null;
    while ((qm = QUALIFIED_VERSION_RE.exec(normNoApos)) !== null) {
      const q = qm[1];
      if (!q || NEUTRAL_VERSION_QUALIFIERS.has(q)) continue;
      if (LANGUAGE_MAP[q] || STYLE_TOKEN_MAP[q]) {
        tokens.add(`${LANGUAGE_MAP[q] ?? STYLE_TOKEN_MAP[q]}_ver`);
      } else {
        tokens.add(`${q} version`);
      }
    }

    if (tokens.size === before && words.some((w) => w === 'version' || w === 'ver')) {
      tokens.add('version');
    }
  }
  return tokens;
}

function setsEqual(a: Set<string>, b: Set<string>): boolean {
  if (a.size !== b.size) return false;
  for (const item of a) if (!b.has(item)) return false;
  return true;
}

/**
 * Parses a YouTube title/artist pair into structured variants that preserve
 * featuring credits and edition qualifiers.
 */
export function parseLyricsQuery(title: string, artist: string): LyricsQuery {
  const uploadCleanedTitle = stripUploadNoise(title);
  const searchArtist = artistForLyricsSearch(artist);
  const rawFeats = [
    ...extractFeaturedArtistsFromTitle(uploadCleanedTitle),
    ...extractFeaturedArtistsFromArtist(searchArtist),
  ];
  const seenFeat = new Set<string>();
  const featuredArtists: string[] = [];
  for (const feat of rawFeats) {
    const key = normalizeMatchText(feat);
    if (key && !seenFeat.has(key)) {
      seenFeat.add(key);
      featuredArtists.push(feat.trim());
    }
  }
  const strippedTitle = stripFeaturingCredits(uploadCleanedTitle) || uploadCleanedTitle;
  const existing = artistsOf(searchArtist);
  const missingFeats = featuredArtists.filter((feat) => {
    const norm = normalizeMatchText(feat);
    return norm && !existing.some((e) => artistMatches(e, norm));
  });
  const fullArtist =
    missingFeats.length === 0
      ? searchArtist
      : searchArtist
        ? `${searchArtist}, ${missingFeats.join(', ')}`
        : missingFeats.join(', ');

  const rawVariants =
    featuredArtists.length === 0
      ? [{ title: uploadCleanedTitle, artist: searchArtist }]
      : [
          { title: uploadCleanedTitle, artist: searchArtist },
          { title: strippedTitle, artist: fullArtist },
        ];
  const seenVar = new Set<string>();
  const queryVariants = rawVariants.filter((v) => {
    if (!v.title.trim()) return false;
    const key = `${v.title.toLowerCase()}|${v.artist.toLowerCase()}`;
    if (seenVar.has(key)) return false;
    seenVar.add(key);
    return true;
  });

  return {
    rawTitle: title,
    rawArtist: artist,
    uploadCleanedTitle,
    strippedTitle,
    searchArtist,
    featuredArtists,
    fullArtist,
    queryVariants,
  };
}

function evaluateCandidate(
  cand: TrackCandidate,
  query: LyricsQuery,
  durationMs?: number,
  album?: string,
  toleranceSec = 4,
): { matchedArtists: number; albumMatch: boolean; distance: number } | null {
  const candTitle = cand.title?.trim();
  if (!candTitle) return null;
  const wantedCore = coreOfTitle(query.rawTitle);
  if (!wantedCore || coreOfTitle(candTitle) !== wantedCore) return null;
  if (!setsEqual(versionTokensOf(candTitle), versionTokensOf(query.rawTitle))) return null;

  const wantedFeats = Array.from(
    new Set([
      ...extractFeaturedArtistsFromTitle(query.rawTitle).map(normalizeMatchText),
      ...extractFeaturedArtistsFromArtist(query.searchArtist).map(normalizeMatchText),
    ].filter(Boolean)),
  );
  const wantedAll = Array.from(new Set([...artistsOf(query.searchArtist), ...wantedFeats]));

  const candFeats = Array.from(
    new Set([
      ...extractFeaturedArtistsFromTitle(candTitle).map(normalizeMatchText),
      ...extractFeaturedArtistsFromArtist(cand.artist ?? '').map(normalizeMatchText),
    ].filter(Boolean)),
  );
  const candAll = Array.from(new Set([...artistsOf(cand.artist ?? ''), ...candFeats]));

  const wantedMain = artistsOf(query.searchArtist);
  const candMain = artistsOf(cand.artist ?? '');
  if (wantedMain.length > 0 && candMain.length > 0 && !wantedMain.some((w) => candMain.some((c) => artistMatches(c, w)))) {
    return null;
  }

  const matchedArtists = wantedAll.filter((w) => candAll.some((c) => artistMatches(c, w))).length;
  if (wantedAll.length > 0 && matchedArtists === 0) return null;

  // Bidirectional featured-artist check.
  if (wantedFeats.length > 0 && !wantedFeats.every((f) => candAll.some((c) => artistMatches(c, f)))) {
    return null;
  }
  if (candFeats.length > 0 && !candFeats.every((f) => wantedAll.some((w) => artistMatches(w, f)))) {
    return null;
  }

  let distance = Number.MAX_SAFE_INTEGER / 2;
  if (durationMs && durationMs > 0 && typeof cand.durationSec === 'number' && cand.durationSec > 0) {
    distance = Math.abs(cand.durationSec - durationMs / 1000);
    if (distance > toleranceSec) return null;
  }

  const wantedAlbum = album ? normalizeMatchText(album) : '';
  const candAlbum = cand.album ? normalizeMatchText(cand.album) : '';
  const albumMatch = Boolean(wantedAlbum && candAlbum && wantedAlbum === candAlbum);
  return { matchedArtists, albumMatch, distance };
}

export function matchesTrackCandidate(
  cand: TrackCandidate,
  query: LyricsQuery,
  durationMs?: number,
  toleranceSec = 4,
  album?: string,
): boolean {
  return evaluateCandidate(cand, query, durationMs, album, toleranceSec) !== null;
}

export function matchesBodyDuration(
  bodyDurationMs: number | undefined,
  trackDurationMs: number | undefined,
  toleranceMs = 6000,
): boolean {
  if (!bodyDurationMs || bodyDurationMs <= 0 || !trackDurationMs || trackDurationMs <= 0) return true;
  return Math.abs(bodyDurationMs - trackDurationMs) <= toleranceMs;
}

export function matchesLyricSpan(
  lines: LyricLineDto[],
  trackDurationMs: number | undefined,
  overflowToleranceMs = 5000,
): boolean {
  if (!trackDurationMs || trackDurationMs <= 0) return true;
  if (!lines.some((l) => l.timeMs > 0)) return true;
  const last = [...lines].reverse().find((l) => l.text.trim().length > 0);
  if (!last) return true;
  return last.timeMs <= trackDurationMs + overflowToleranceMs;
}

/**
 * Mirrors BitChord's `LyricsQuery.forLyricsSearch()`:
 * strips featuring credits and YouTube upload tags while preserving edition qualifiers
 * like `(Remix)`, `(Acoustic)`, `(Live)`, `(Remastered)`, `(Taylor's Version)`.
 */
export function forLyricsSearch(title: string): string {
  return stripFeaturingCredits(stripUploadNoise(title)) || title.trim();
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

export function parseTtmlDocument(ttml: string): ParsedTtmlDocument {
  const bodyDurAttr = ttml.match(/<body\b[^>]*\bdur="([^"]+)"/i)?.[1];
  const parsedBodyDur = bodyDurAttr ? parseTimestampMs(bodyDurAttr) : null;
  const bodyDurationMs = parsedBodyDur !== null && parsedBodyDur > 0 ? parsedBodyDur : undefined;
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
  return { lines: lines.sort((a, b) => a.timeMs - b.timeMs), bodyDurationMs };
}

export function parseTtmlLyrics(ttml: string): LyricLineDto[] {
  return parseTtmlDocument(ttml).lines;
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
  query: LyricsQuery,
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
        const meta = json?.metadata;
        if (typeof meta?.title === 'string' && meta.title.trim()) {
          const rawDur = typeof meta.duration === 'number' ? meta.duration : undefined;
          const durSec = rawDur !== undefined ? (rawDur > 1000 ? rawDur / 1000 : rawDur) : undefined;
          if (
            !matchesTrackCandidate(
              { title: meta.title, artist: meta.artist, durationSec: durSec },
              query,
              durationMs,
              6,
              album,
            )
          ) {
            throw new Error('metadata mismatch');
          }
        }
        const lines = parseLyricsPlusResponse(json);
        if (lines.length === 0) throw new Error('empty');
        if (!matchesLyricSpan(lines, durationMs)) throw new Error('duration span mismatch');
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
    const { lines, bodyDurationMs } = parseTtmlDocument(ttml);
    if (lines.length === 0) return null;
    if (!matchesBodyDuration(bodyDurationMs, durationMs)) return null;
    if (!matchesLyricSpan(lines, durationMs)) return null;
    return { syncType: classifySync(lines), source: 'BetterLyrics', lines };
  } catch {
    return null;
  }
}

export function pickBestLrcLibHit(
  hits: any[],
  query: LyricsQuery,
  durationMs?: number,
  album?: string,
): any | null {
  const candidates = hits.filter(
    (e) =>
      (typeof e?.syncedLyrics === 'string' && e.syncedLyrics.trim()) ||
      (typeof e?.plainLyrics === 'string' && e.plainLyrics.trim()),
  );
  let best: {
    entry: any;
    synced: boolean;
    matchedArtists: number;
    albumMatch: boolean;
    distance: number;
    index: number;
  } | null = null;
  for (let i = 0; i < candidates.length; i++) {
    const entry = candidates[i];
    const score = evaluateCandidate(
      {
        title: entry?.trackName,
        artist: entry?.artistName,
        album: entry?.albumName,
        durationSec: typeof entry?.duration === 'number' ? entry.duration : undefined,
      },
      query,
      durationMs,
      album,
      4,
    );
    if (!score) continue;
    const synced = Boolean(typeof entry?.syncedLyrics === 'string' && entry.syncedLyrics.trim());
    const cand = { entry, synced, ...score, index: i };
    if (
      !best ||
      (cand.synced && !best.synced) ||
      (cand.synced === best.synced &&
        (cand.matchedArtists > best.matchedArtists ||
          (cand.matchedArtists === best.matchedArtists &&
            ((cand.albumMatch && !best.albumMatch) ||
              (cand.albumMatch === best.albumMatch && cand.distance < best.distance)))))
    ) {
      best = cand;
    }
  }
  return best?.entry ?? null;
}

async function fetchLrcLib(
  query: LyricsQuery,
  durationMs?: number,
  album?: string,
): Promise<LyricsResultDto | null> {
  const seconds = durationMs ? Math.round(durationMs / 1000) : 0;
  const pickFromEntry = (entry: any): LyricsResultDto | null => {
    if (typeof entry?.syncedLyrics === 'string' && entry.syncedLyrics.trim()) {
      const lines = parseLrcLyrics(entry.syncedLyrics);
      if (lines.length > 0 && matchesLyricSpan(lines, durationMs)) {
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

  for (const variant of query.queryVariants) {
    try {
      const getParams = new URLSearchParams({
        track_name: variant.title,
        artist_name: variant.artist,
      });
      if (album) getParams.set('album_name', album);
      if (seconds > 0) getParams.set('duration', String(seconds));
      const res = await fetch(`${LRCLIB_BASE}/get?${getParams.toString()}`, {
        signal: AbortSignal.timeout(4500),
      });
      if (res.ok) {
        const entry = await res.json();
        const validMeta =
          typeof entry?.trackName !== 'string' ||
          matchesTrackCandidate(
            {
              title: entry.trackName,
              artist: entry.artistName,
              album: entry.albumName,
              durationSec: typeof entry.duration === 'number' ? entry.duration : undefined,
            },
            query,
            durationMs,
            4,
            album,
          );
        if (validMeta) {
          const picked = pickFromEntry(entry);
          if (picked) return picked;
        }
      }
    } catch {
      // Try next variant or search fallback below.
    }
  }

  for (const variant of query.queryVariants) {
    try {
      const searchParams = new URLSearchParams({
        track_name: variant.title,
        artist_name: variant.artist,
      });
      const res = await fetch(`${LRCLIB_BASE}/search?${searchParams.toString()}`, {
        signal: AbortSignal.timeout(4500),
      });
      if (!res.ok) continue;
      const arr: any[] = await res.json();
      if (!Array.isArray(arr) || arr.length === 0) continue;
      const best = pickBestLrcLibHit(arr, query, durationMs, album);
      if (best) {
        const picked = pickFromEntry(best);
        if (picked) return picked;
      }
    } catch {
      // Continue.
    }
  }
  return null;
}

export class LyricsService {
  private readonly cache = new LruCache<LyricsResultDto>(500, 60 * 60_000);
  private readonly pending = new Map<string, Promise<LyricsResultDto>>();

  constructor(private readonly innertube?: InnertubeClient) {}

  private cacheKeyFor(params: {
    videoId?: string;
    title: string;
    artist: string;
    durationMs?: number;
    isVideo?: boolean;
  }): string {
    const query = parseLyricsQuery(params.title, params.artist);
    const durBucket = params.durationMs && params.durationMs > 0 ? Math.round(params.durationMs / 1000) : 0;
    const mode = params.isVideo ? 'video' : 'audio';
    return `${mode}|${params.videoId ?? ''}|${query.uploadCleanedTitle.toLowerCase()}|${query.fullArtist.toLowerCase()}|${durBucket > 0 ? Math.round(durBucket / 5) : 0}`;
  }

  async lookup(params: {
    videoId?: string;
    title: string;
    artist: string;
    durationMs?: number;
    album?: string;
    isVideo?: boolean;
  }): Promise<LyricsResultDto> {
    const key = this.cacheKeyFor(params);
    const cached = this.cache.get(key);
    if (cached) return cached;
    const inFlight = this.pending.get(key);
    if (inFlight) return inFlight;
    const promise = this.lookupUncached(params).finally(() => {
      this.pending.delete(key);
    });
    this.pending.set(key, promise);
    return promise;
  }

  private async lookupUncached(params: {
    videoId?: string;
    title: string;
    artist: string;
    durationMs?: number;
    album?: string;
    isVideo?: boolean;
  }): Promise<LyricsResultDto> {
    const key = this.cacheKeyFor(params);
    const cached = this.cache.get(key);
    if (cached) return cached;

    // Music videos have scenes/intros/outros that drift against studio lyrics.
    // Use video subtitles/captions ONLY (manual or auto-generated).
    if (params.isVideo) {
      const vid = params.videoId?.trim();
      if (this.innertube && vid && YOUTUBE_ID_RE.test(vid)) {
        const capLines = await this.innertube.captions(vid).catch(() => null);
        if (capLines && capLines.length > 0) {
          const capResult: LyricsResultDto = {
            syncType: classifySync(capLines),
            source: 'YouTube captions',
            lines: capLines,
          };
          this.cache.set(key, capResult);
          return capResult;
        }
      }
      const emptyVideo: LyricsResultDto = { syncType: 'none', lines: [] };
      this.cache.set(key, emptyVideo, 20_000);
      return emptyVideo;
    }

    const query = parseLyricsQuery(params.title, params.artist);
    const variantA = query.queryVariants[0] ?? {
      title: query.uploadCleanedTitle,
      artist: query.searchArtist,
    };
    const variantB = query.queryVariants[1];
    const primaryArtist = primaryArtistOf(params.artist);

    // Overall latency budget: each provider pass has multi-second timeouts,
    // and running all passes sequentially could stack into ~40s when
    // providers hang. Later passes are skipped once the budget is spent;
    // the short miss cache below lets an explicit retry recover quickly.
    const startedAt = Date.now();
    const elapsedMs = () => Date.now() - startedAt;

    // Pass 1: Variant A (feat-in-title / Apple Music style).
    const [lp, bl] = await Promise.all([
      fetchLyricsPlus(variantA.title, variantA.artist, query, params.durationMs, params.album),
      fetchBetterLyrics(variantA.title, variantA.artist, params.durationMs, params.album),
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

    // Pass 2: if track has featured artists, retry with Variant B (feat-in-artist)
    // and NEVER drop to primaryArtist. Only use primaryArtist on non-feat tracks.
    const pass2Variant =
      variantB ??
      (query.featuredArtists.length === 0 &&
      primaryArtist.toLowerCase() !== query.searchArtist.toLowerCase()
        ? { title: query.uploadCleanedTitle, artist: primaryArtist }
        : null);

    if (elapsedMs() < 2_500 && pass2Variant) {
      const [lp2, bl2] = await Promise.all([
        fetchLyricsPlus(pass2Variant.title, pass2Variant.artist, query, params.durationMs, params.album),
        fetchBetterLyrics(pass2Variant.title, pass2Variant.artist, params.durationMs, params.album),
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

    // Pass 3: LRCLIB fallback with full candidate validation.
    const lrc =
      elapsedMs() < 5_000
        ? await fetchLrcLib(query, params.durationMs, params.album)
        : null;
    if (lrc && (lrc.syncType === 'line' || !bestLine)) {
      this.cache.set(key, lrc);
      return lrc;
    }

    if (bestLine && bestLine.lines.length > 0) {
      this.cache.set(key, bestLine);
      return bestLine;
    }

    // Pass 4: YouTube Music's own Lyrics tab for exact videoId (mirrors YouTubeMusicLyrics).
    if (
      elapsedMs() < 8_000 &&
      this.innertube &&
      params.videoId &&
      YOUTUBE_ID_RE.test(params.videoId.trim())
    ) {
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
