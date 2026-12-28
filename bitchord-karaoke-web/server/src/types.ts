import { z } from 'zod';

export const TrackDtoSchema = z.object({
  videoId: z.string().min(1).max(64),
  title: z.string().min(1).max(300),
  artist: z.string().max(300).default(''),
  album: z.string().max(300).optional(),
  thumbnailUrl: z.string().max(1000).optional(),
  durationMs: z.number().int().nonnegative().optional(),
  durationText: z.string().max(32).optional(),
  isVideo: z.boolean().optional(),
  isExplicit: z.boolean().optional(),
  isPodcast: z.boolean().optional(),
  karaokeReady: z.boolean().optional(),
});

export type TrackDto = z.infer<typeof TrackDtoSchema>;

export const QueueTierSchema = z.enum(['USER_QUEUE', 'CONTEXT', 'AUTOPLAY']);
export type QueueTier = z.infer<typeof QueueTierSchema>;

export const QueueItemDtoSchema = TrackDtoSchema.extend({
  index: z.number().int().nonnegative(),
  tier: QueueTierSchema.default('CONTEXT'),
  addedBy: z.string().max(48).optional(),
  ownerId: z.string().max(64).optional(),
  isPlayNext: z.boolean().optional(),
  isCurrent: z.boolean().optional(),
});

export type QueueItemDto = z.infer<typeof QueueItemDtoSchema>;

export type SearchFilter = 'all' | 'songs' | 'videos' | 'albums' | 'artists' | 'playlists';

export interface SearchEntityDto {
  kind: 'song' | 'video' | 'album' | 'artist' | 'playlist';
  id: string;
  browseId?: string;
  videoId?: string;
  title: string;
  subtitle: string;
  thumbnailUrl?: string;
  durationMs?: number;
  durationText?: string;
  isExplicit?: boolean;
  karaokeReady?: boolean;
}

export interface SearchSectionDto {
  title: string;
  kind: 'top' | 'songs' | 'artists' | 'albums' | 'playlists' | 'videos';
  items: SearchEntityDto[];
}

export interface BrowseShelfDto {
  title: string;
  subtitle?: string;
  layout: 'songs' | 'squares' | 'circles';
  items: SearchEntityDto[];
}

export interface SearchSuggestionsResponse {
  queries: string[];
  items: SearchEntityDto[];
}

export interface SearchPageResponse {
  items: SearchEntityDto[];
  sections?: SearchSectionDto[];
  continuation: string | null;
}

export interface BrowseResponse {
  browseId: string;
  kind?: 'album' | 'playlist' | 'artist' | 'mood';
  title: string;
  subtitle: string;
  thumbnailUrl?: string;
  tracks: TrackDto[];
  shelves?: BrowseShelfDto[];
}

export interface MoodGenreItem {
  title: string;
  browseId: string;
  params?: string;
  stripeColor?: string;
}

export interface LyricWordDto {
  startMs: number;
  endMs: number;
  text: string;
}

export interface LyricLineDto {
  timeMs: number;
  endTimeMs?: number;
  text: string;
  words?: LyricWordDto[];
  isBackground?: boolean;
}

export interface LyricsResultDto {
  syncType: 'syllable' | 'line' | 'plain' | 'none';
  source?: string;
  lines: LyricLineDto[];
}

export interface AudioPreviewDto {
  previewUrl: string;
  artworkUrl?: string;
  appleTrackName?: string;
  appleArtistName?: string;
  durationMs?: number;
  syncedWithLyrics?: boolean;
}

export interface PreviewResponse {
  preview: AudioPreviewDto | null;
  lyrics: LyricsResultDto;
}

export interface GuestPlayNextStatus {
  used: number;
  limit: number;
  pending: number;
  locked: boolean;
  videoIds: string[];
}

export interface TvStateSnapshot {
  connected: boolean;
  deviceName: string;
  lanUrl: string;
  playing: boolean;
  buffering: boolean;
  active: boolean;
  positionMs: number;
  durationMs: number;
  rate: number;
  updatedAtMs: number;
  karaokeAvailable: boolean;
  karaokeActive: boolean;
  karaokeStatus?: 'off' | 'preparing' | 'singing' | 'failed';
  karaokeProgress?: number | null;
  vocalLevel: number;
  allowPlayNext: boolean;
  playNextLimit: number;
  preferMusicOnly: boolean;
  guestCount: number;
  nowPlaying: TrackDto | null;
  nowPlayingOwnerId?: string;
  nowPlayingAddedBy?: string;
  playNextOwners?: Record<string, string>;
  playNextStatus?: Record<string, GuestPlayNextStatus>;
  queue: QueueItemDto[];
  currentIndex: number;
}

export interface SuggestionsResponse {
  personalizedFor?: string;
  seedArtist?: string;
  forYou?: TrackDto[];
  singAgain?: TrackDto[];
  popular?: TrackDto[];
  queueSuggestions: TrackDto[];
  relatedNowPlaying: TrackDto[];
  quickPicks: TrackDto[];
  shelves?: BrowseShelfDto[];
  moods: MoodGenreItem[];
}

export const GuestQueueRequestSchema = z.object({
  track: TrackDtoSchema,
  guestName: z.string().trim().max(32).optional(),
  guestId: z.string().trim().max(64).optional(),
});

export type GuestQueueRequest = z.infer<typeof GuestQueueRequestSchema>;

export const GuestSessionRequestSchema = z.object({
  guestName: z.string().trim().max(24).optional(),
});

export const GuestProfileSchema = z.object({
  guestId: z.string().trim().min(4).max(64).optional(),
  guestName: z.string().trim().min(1).max(24),
});

export type GuestProfile = z.infer<typeof GuestProfileSchema>;

export const GuestOwnerControlSchema = z.object({
  guestId: z.string().trim().min(4).max(64).optional(),
  action: z.enum([
    'play_pause',
    'restart',
    'skip',
    'karaoke_toggle',
    'vocal_level',
    'remove_own',
  ]),
  enabled: z.boolean().optional(),
  level: z.number().finite().min(0).max(1).optional(),
  videoId: z.string().trim().min(1).max(64).optional(),
  index: z.number().int().optional(),
});

export type GuestOwnerControlRequest = z.infer<typeof GuestOwnerControlSchema>;

// Incoming message from the Android TV outbound WebSocket
export const TvIncomingMessageSchema = z.discriminatedUnion('type', [
  z.object({
    type: z.literal('tv_hello'),
    deviceName: z.string().max(120).default('BitChord TV'),
    allowPlayNext: z.boolean().default(true),
    playNextLimit: z.number().int().min(1).max(5).default(1),
    preferMusicOnly: z.boolean().default(false),
    karaokeAvailable: z.boolean().default(false),
    karaokeActive: z.boolean().default(false),
    karaokeStatus: z.enum(['off', 'preparing', 'singing', 'failed']).default('off'),
    karaokeProgress: z.number().finite().min(0).max(1).nullable().optional().default(null),
    vocalLevel: z.number().finite().min(0).max(1).default(0.2),
  }),
  z.object({
    type: z.literal('tv_state'),
    deviceName: z.string().max(120).optional(),
    playing: z.boolean(),
    buffering: z.boolean().default(false),
    active: z.boolean().default(true),
    positionMs: z.number().finite().nonnegative(),
    durationMs: z.number().finite().nonnegative(),
    rate: z.number().finite().positive().max(4).default(1),
    karaokeAvailable: z.boolean().default(false),
    karaokeActive: z.boolean().default(false),
    karaokeStatus: z.enum(['off', 'preparing', 'singing', 'failed']).default('off'),
    karaokeProgress: z.number().finite().min(0).max(1).nullable().optional().default(null),
    vocalLevel: z.number().finite().min(0).max(1).default(0.2),
    allowPlayNext: z.boolean().default(true),
    playNextLimit: z.number().int().min(1).max(5).default(1),
    preferMusicOnly: z.boolean().default(false),
    nowPlaying: TrackDtoSchema.nullable().default(null),
    currentIndex: z.number().int().default(-1),
    queue: z.array(QueueItemDtoSchema).max(200).default([]),
  }),
  z.object({
    type: z.literal('tv_queue_ack'),
    requestId: z.string().min(1),
    ok: z.boolean(),
    error: z.string().optional(),
    queueIndex: z.number().int().optional(),
  }),
]);

export type TvIncomingMessage = z.infer<typeof TvIncomingMessageSchema>;

export function parseDurationTextMs(text: string | undefined): number | undefined {
  if (!text) return undefined;
  const trimmed = text.trim();
  if (!/^\d{1,2}(:\d{2}){1,2}$/.test(trimmed)) return undefined;
  const parts = trimmed.split(':').map((p) => Number.parseInt(p, 10));
  if (parts.some((n) => Number.isNaN(n))) return undefined;
  return parts.reduce((acc, n) => acc * 60 + n, 0) * 1000;
}

export function formatDurationMs(ms: number | undefined): string | undefined {
  if (ms == null || !Number.isFinite(ms) || ms <= 0) return undefined;
  const totalSec = Math.floor(ms / 1000);
  const h = Math.floor(totalSec / 3600);
  const m = Math.floor((totalSec % 3600) / 60);
  const s = totalSec % 60;
  const ss = String(s).padStart(2, '0');
  if (h > 0) return `${h}:${String(m).padStart(2, '0')}:${ss}`;
  return `${m}:${ss}`;
}
