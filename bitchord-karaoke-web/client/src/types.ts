export interface TrackDto {
  videoId: string;
  title: string;
  artist: string;
  album?: string;
  thumbnailUrl?: string;
  durationMs?: number;
  durationText?: string;
  isVideo?: boolean;
  isExplicit?: boolean;
  karaokeReady?: boolean;
}

export interface QueueItemDto extends TrackDto {
  index: number;
  tier: 'USER_QUEUE' | 'CONTEXT' | 'AUTOPLAY';
  addedBy?: string;
  ownerId?: string;
  isPlayNext?: boolean;
  isCurrent?: boolean;
}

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
  receivedAtMono?: number;
  karaokeAvailable: boolean;
  karaokeActive: boolean;
  karaokeStatus?: 'off' | 'preparing' | 'singing' | 'failed';
  karaokeProgress?: number | null;
  vocalLevel: number;
  allowPlayNext: boolean;
  playNextLimit?: number;
  preferMusicOnly?: boolean;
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

export function formatTime(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '0:00';
  const totalSec = Math.floor(ms / 1000);
  const m = Math.floor(totalSec / 60);
  const s = totalSec % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}
