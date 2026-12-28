import { motion } from 'framer-motion';
import { Disc3, ListMusic, User } from 'lucide-react';
import { sizedThumb } from '../thumb';
import type { TrackLimitState } from '../playLimits';
import type { MoodGenreItem, SearchEntityDto, TrackDto } from '../types';
import { TrackRow } from './TrackRow';

export function entityToTrack(item: SearchEntityDto): TrackDto {
  return {
    videoId: item.videoId ?? item.id,
    title: item.title,
    artist: item.subtitle,
    thumbnailUrl: item.thumbnailUrl,
    durationMs: item.durationMs,
    durationText: item.durationText,
    isVideo: item.kind === 'video',
    isExplicit: item.isExplicit,
    karaokeReady: item.karaokeReady,
  };
}

interface SquareMediaCardProps {
  item: SearchEntityDto;
  onClick: () => void;
  fullWidth?: boolean;
}

/**
 * Square card for Albums & Playlists (mirrors BitChord HomeScreen & Spotify browse cards).
 */
export function SquareMediaCard({ item, onClick, fullWidth = false }: SquareMediaCardProps) {
  const isAlbum = item.kind === 'album';
  return (
    <motion.button
      type="button"
      whileTap={{ scale: 0.96 }}
      onClick={onClick}
      className={`group flex flex-col text-left ${fullWidth ? 'w-full' : 'w-[144px] shrink-0 snap-start'}`}
    >
      <div className="relative aspect-square w-full overflow-hidden rounded-[12px] bg-[#1c1c1e] shadow-lg ring-1 ring-white/10">
        {item.thumbnailUrl ? (
          <img
            src={sizedThumb(item.thumbnailUrl, 288)}
            alt=""
            referrerPolicy="no-referrer"
            className="h-full w-full object-cover transition duration-300 group-hover:scale-[1.03]"
            loading="lazy"
            decoding="async"
          />
        ) : (
          <div className="flex h-full w-full items-center justify-center text-white/25">
            {isAlbum ? <Disc3 className="h-10 w-10" /> : <ListMusic className="h-10 w-10" />}
          </div>
        )}
        <span className="absolute bottom-2 left-2 rounded-full bg-black/62 px-2 py-0.5 text-[9px] font-bold uppercase tracking-wider text-white/85 backdrop-blur-md">
          {isAlbum ? 'Album' : 'Playlist'}
        </span>
      </div>
      <div className="mt-2 line-clamp-2 text-[13.5px] leading-snug font-semibold tracking-[-0.01em] text-white/95">
        {item.title}
      </div>
      {item.subtitle && (
        <div className="mt-0.5 line-clamp-1 text-[12px] text-[#8e8e93]">{item.subtitle}</div>
      )}
    </motion.button>
  );
}

interface CircleArtistCardProps {
  item: SearchEntityDto;
  onClick: () => void;
  fullWidth?: boolean;
}

/**
 * Circular avatar card for Artists (mirrors BitChord / Spotify artist shelves).
 */
export function CircleArtistCard({ item, onClick, fullWidth = false }: CircleArtistCardProps) {
  return (
    <motion.button
      type="button"
      whileTap={{ scale: 0.95 }}
      onClick={onClick}
      className={`group flex flex-col items-center text-center ${
        fullWidth ? 'w-full' : 'w-[112px] shrink-0 snap-start'
      }`}
    >
      <div className="aspect-square w-full overflow-hidden rounded-full bg-[#1c1c1e] shadow-lg ring-1 ring-white/12">
        {item.thumbnailUrl ? (
          <img
            src={sizedThumb(item.thumbnailUrl, 224)}
            alt=""
            referrerPolicy="no-referrer"
            className="h-full w-full object-cover transition duration-300 group-hover:scale-[1.04]"
            loading="lazy"
            decoding="async"
          />
        ) : (
          <div className="flex h-full w-full items-center justify-center text-white/30">
            <User className="h-9 w-9" />
          </div>
        )}
      </div>
      <div className="mt-2 line-clamp-1 w-full text-[13px] font-semibold tracking-[-0.01em] text-white/95">
        {item.title}
      </div>
      <div className="mt-0.5 text-[11px] text-[#8e8e93]">Artist</div>
    </motion.button>
  );
}

interface MoodGenreTileProps {
  mood: MoodGenreItem;
  onClick: () => void;
}

/**
 * Mood & Genre tile mirroring BitChord's ExploreScreen.kt MoodGenreSleeve:
 * colored left stripe + rich dark duotone background + bold white title.
 */
export function MoodGenreTile({ mood, onClick }: MoodGenreTileProps) {
  const accent = mood.stripeColor ?? '#fa2d48';
  return (
    <motion.button
      type="button"
      whileTap={{ scale: 0.96 }}
      onClick={onClick}
      className="relative flex aspect-[16/9] w-full overflow-hidden rounded-[14px] text-left ring-1 ring-white/10 shadow-md"
      style={{
        background: `linear-gradient(135deg, ${accent}3d 0%, #17171b 65%, #111114 100%)`,
      }}
    >
      <span className="h-full w-[6px] shrink-0" style={{ backgroundColor: accent }} />
      <div className="relative flex flex-1 flex-col justify-between p-3">
        <span className="line-clamp-2 text-[14px] leading-tight font-bold tracking-[-0.015em] text-white drop-shadow-sm">
          {mood.title}
        </span>
        <span
          className="h-1 w-7 rounded-full opacity-65"
          style={{ backgroundColor: accent }}
        />
      </div>
      <div
        className="pointer-events-none absolute -right-5 -bottom-6 h-20 w-20 rounded-full opacity-22 blur-xl"
        style={{ backgroundColor: accent }}
      />
    </motion.button>
  );
}

interface HorizontalSongColumnsProps {
  tracks: TrackDto[];
  rowsPerColumn?: number;
  getTrackLimits: (track: TrackDto) => TrackLimitState;
  busyMap: Record<string, 'add' | 'next' | null>;
  doneMap: Record<string, 'add' | 'next' | null>;
  onPreview: (track: TrackDto) => void;
  onAdd: (track: TrackDto) => void;
  onPlayNext: (track: TrackDto) => void;
}

/**
 * BitChord HomeScreen.kt RecentShelf / Quick Picks pattern:
 * long song cards chunked into swipeable horizontal columns (4 rows per column).
 */
export function HorizontalSongColumns({
  tracks,
  rowsPerColumn = 4,
  getTrackLimits,
  busyMap,
  doneMap,
  onPreview,
  onAdd,
  onPlayNext,
}: HorizontalSongColumnsProps) {
  if (tracks.length === 0) return null;
  const effectiveRows = tracks.length <= rowsPerColumn ? tracks.length : rowsPerColumn;
  const columns: TrackDto[][] = [];
  for (let i = 0; i < tracks.length; i += effectiveRows) {
    columns.push(tracks.slice(i, i + effectiveRows));
  }

  return (
    <div className="flex gap-3 overflow-x-auto px-2 pb-1 snap-x snap-mandatory no-scrollbar">
      {columns.map((col, colIdx) => (
        <div
          key={`col-${colIdx}-${col[0]?.videoId ?? ''}`}
          className={`flex shrink-0 snap-start flex-col space-y-0.5 ${
            columns.length === 1 ? 'w-full' : 'w-[86vw] max-w-[356px]'
          }`}
        >
          {col.map((track) => {
            const limits = getTrackLimits(track);
            return (
              <TrackRow
                key={track.videoId}
                track={track}
                allowPlayNext={limits.allowPlayNext}
                playNextLocked={limits.playNextLocked}
                inQueue={limits.inUserQueue}
                isNowPlaying={limits.isNowPlaying}
                addBlockedReason={limits.addBlockedReason}
                playNextBlockedReason={limits.playNextBlockedReason}
                busyAction={busyMap[track.videoId] ?? null}
                addedAction={doneMap[track.videoId] ?? null}
                onPreview={onPreview}
                onAdd={onAdd}
                onPlayNext={onPlayNext}
              />
            );
          })}
        </div>
      ))}
    </div>
  );
}
