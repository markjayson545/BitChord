import { motion } from 'framer-motion';
import { ChevronLeft, Disc3, ListMusic, Loader2, User } from 'lucide-react';
import type { TrackLimitState } from '../playLimits';
import type { BrowseResponse, SearchEntityDto, TrackDto } from '../types';
import { CircleArtistCard, entityToTrack, SquareMediaCard } from './BrowseCards';
import { TrackRow } from './TrackRow';

interface BrowseDetailViewProps {
  page: BrowseResponse;
  loading: boolean;
  getTrackLimits: (track: TrackDto) => TrackLimitState;
  busyMap: Record<string, 'add' | 'next' | null>;
  doneMap: Record<string, 'add' | 'next' | null>;
  onBack: () => void;
  onOpenBrowse: (browseId: string, params?: string, fallbackTitle?: string, kind?: BrowseResponse['kind']) => void;
  onPreview: (track: TrackDto) => void;
  onAdd: (track: TrackDto) => void;
  onPlayNext: (track: TrackDto) => void;
}

/**
 * Reusable BitChord detail view for Artists, Albums, Playlists, and Mood/Genre pages.
 * Enforces all guest queue & Play Next limits on every song row and nested shelf.
 */
export function BrowseDetailView({
  page,
  loading,
  getTrackLimits,
  busyMap,
  doneMap,
  onBack,
  onOpenBrowse,
  onPreview,
  onAdd,
  onPlayNext,
}: BrowseDetailViewProps) {
  const isArtist = page.kind === 'artist' || page.browseId.startsWith('UC');
  const isAlbum = page.kind === 'album' || page.browseId.startsWith('MPRE');
  const isMood = page.kind === 'mood' || page.browseId.startsWith('FEmusic_');

  const openEntity = (item: SearchEntityDto) => {
    if (item.browseId) {
      const kind: BrowseResponse['kind'] =
        item.kind === 'artist' ? 'artist' : item.kind === 'album' ? 'album' : 'playlist';
      onOpenBrowse(item.browseId, undefined, item.title, kind);
    } else if (item.videoId) {
      onPreview(entityToTrack(item));
    }
  };

  return (
    <motion.div
      initial={{ opacity: 0, x: 16 }}
      animate={{ opacity: 1, x: 0 }}
      transition={{ duration: 0.22, ease: [0.41, 0, 0.12, 0.99] }}
      className="space-y-6 pb-8"
    >
      {/* Back Bar */}
      <div className="flex items-center gap-2 px-2">
        <motion.button
          type="button"
          whileTap={{ scale: 0.9 }}
          onClick={onBack}
          className="bc-glass-pill flex h-9 w-9 shrink-0 items-center justify-center rounded-full text-white"
          aria-label="Back"
        >
          <ChevronLeft className="h-5 w-5" />
        </motion.button>
        <span className="text-xs font-semibold uppercase tracking-wider text-white/55">
          {isArtist ? 'Artist' : isAlbum ? 'Album' : isMood ? 'Mood & Genre' : 'Playlist'}
        </span>
      </div>

      {/* Hero Header */}
      <div className="flex items-center gap-4 px-3">
        {!isMood && (
          <div
            className={`h-22 w-22 shrink-0 overflow-hidden bg-[#1c1c1e] shadow-2xl ring-1 ring-white/14 ${
              isArtist ? 'rounded-full' : 'rounded-[16px]'
            }`}
          >
            {page.thumbnailUrl ? (
              <img src={page.thumbnailUrl} alt="" referrerPolicy="no-referrer" className="h-full w-full object-cover" />
            ) : (
              <div className="flex h-full w-full items-center justify-center text-white/30">
                {isArtist ? (
                  <User className="h-9 w-9" />
                ) : isAlbum ? (
                  <Disc3 className="h-9 w-9" />
                ) : (
                  <ListMusic className="h-9 w-9" />
                )}
              </div>
            )}
          </div>
        )}
        <div className="min-w-0 flex-1">
          <h2 className="line-clamp-2 text-[22px] leading-tight font-extrabold tracking-[-0.025em] text-white">
            {page.title}
          </h2>
          {page.subtitle && (
            <p className="mt-1 line-clamp-2 text-[13px] text-[#8e8e93]">{page.subtitle}</p>
          )}
        </div>
      </div>

      {loading ? (
        <div className="flex justify-center py-12">
          <Loader2 className="h-6 w-6 animate-spin text-[#fa2d48]" />
        </div>
      ) : (
        <>
          {/* Primary Song List (Top Songs / Album Tracks / Playlist Tracks) */}
          {page.tracks.length > 0 && (
            <section className="space-y-1">
              {isArtist && (
                <div className="px-3 pb-1">
                  <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">
                    Top Songs
                  </h3>
                </div>
              )}
              {page.tracks.map((track) => {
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
            </section>
          )}

          {/* Nested Mixed Shelves (Albums, Singles, Playlists, Related Artists, Songs) */}
          {page.shelves?.map((shelf) => (
            <section key={shelf.title} className="space-y-2.5 overflow-x-hidden">
              <div className="px-3">
                <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">
                  {shelf.title}
                </h3>
                {shelf.subtitle && (
                  <p className="text-[12px] text-[#8e8e93]">{shelf.subtitle}</p>
                )}
              </div>

              {shelf.layout === 'squares' && (
                <div className="flex gap-3 overflow-x-auto px-3 pb-1 snap-x snap-mandatory no-scrollbar">
                  {shelf.items.map((item) => (
                    <SquareMediaCard
                      key={`${item.kind}-${item.id}`}
                      item={item}
                      onClick={() => openEntity(item)}
                    />
                  ))}
                </div>
              )}

              {shelf.layout === 'circles' && (
                <div className="flex gap-3.5 overflow-x-auto px-3 pb-1 snap-x snap-mandatory no-scrollbar">
                  {shelf.items.map((item) => (
                    <CircleArtistCard
                      key={`${item.kind}-${item.id}`}
                      item={item}
                      onClick={() => openEntity(item)}
                    />
                  ))}
                </div>
              )}

              {shelf.layout === 'songs' && (
                <div className="space-y-0.5">
                  {shelf.items
                    .filter((item) => item.videoId)
                    .map((item) => {
                      const track = entityToTrack(item);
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
              )}
            </section>
          ))}

          {page.tracks.length === 0 && (!page.shelves || page.shelves.length === 0) && (
            <p className="py-12 text-center text-sm text-white/45">No songs found here.</p>
          )}
        </>
      )}
    </motion.div>
  );
}
