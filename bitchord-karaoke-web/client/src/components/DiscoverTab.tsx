import { useRef, useState } from 'react';
import { motion } from 'framer-motion';
import { RefreshCw, Sparkles } from 'lucide-react';
import { fetchBrowse } from '../api';
import type { TrackLimitState } from '../playLimits';
import type { BrowseResponse, SearchEntityDto, SuggestionsResponse, TrackDto } from '../types';
import {
  CircleArtistCard,
  entityToTrack,
  HorizontalSongColumns,
  SquareMediaCard,
} from './BrowseCards';
import { BrowseDetailView } from './BrowseDetailView';

interface DiscoverTabProps {
  suggestions: SuggestionsResponse | null;
  loading: boolean;
  nowPlayingTitle?: string;
  getTrackLimits: (track: TrackDto) => TrackLimitState;
  busyMap: Record<string, 'add' | 'next' | null>;
  doneMap: Record<string, 'add' | 'next' | null>;
  onRefresh: () => void;
  onPreview: (track: TrackDto) => void;
  onAdd: (track: TrackDto) => void;
  onPlayNext: (track: TrackDto) => void;
}

/**
 * BitChord / Spotify-inspired Discover feed (NO mood pills — those live in Search):
 * - Swipeable 4-row long song card columns for Suggested & Quick Picks
 * - Horizontal square card carousels for Albums & Playlists
 * - Horizontal circular avatar carousels for Artists
 * - Drills smoothly into Artist / Album / Playlist detail pages with back stack
 */
export function DiscoverTab({
  suggestions,
  loading,
  nowPlayingTitle,
  getTrackLimits,
  busyMap,
  doneMap,
  onRefresh,
  onPreview,
  onAdd,
  onPlayNext,
}: DiscoverTabProps) {
  const [browseStack, setBrowseStack] = useState<BrowseResponse[]>([]);
  const [browseLoading, setBrowseLoading] = useState(false);
  const browseAbortRef = useRef<AbortController | null>(null);

  const openBrowse = async (
    browseId: string,
    params?: string,
    fallbackTitle?: string,
    kind?: BrowseResponse['kind'],
  ) => {
    const placeholder: BrowseResponse = {
      browseId,
      kind,
      title: fallbackTitle ?? 'Loading…',
      subtitle: '',
      tracks: [],
    };
    browseAbortRef.current?.abort();
    const controller = new AbortController();
    browseAbortRef.current = controller;
    setBrowseStack((prev) => [...prev, placeholder]);
    setBrowseLoading(true);
    try {
      const page = await fetchBrowse(browseId, params, controller.signal);
      if (browseAbortRef.current !== controller) return;
      setBrowseStack((prev) => {
        if (prev.length === 0) return prev;
        const copy = [...prev];
        copy[copy.length - 1] = page;
        return copy;
      });
    } catch {
      if (browseAbortRef.current === controller) {
        setBrowseStack((prev) => prev.slice(0, -1));
      }
    } finally {
      if (browseAbortRef.current === controller) setBrowseLoading(false);
    }
  };

  const openEntity = (item: SearchEntityDto) => {
    if (item.browseId) {
      const kind: BrowseResponse['kind'] =
        item.kind === 'artist' ? 'artist' : item.kind === 'album' ? 'album' : 'playlist';
      openBrowse(item.browseId, undefined, item.title, kind);
    } else if (item.videoId) {
      onPreview(entityToTrack(item));
    }
  };

  const activeBrowse = browseStack[browseStack.length - 1];
  if (activeBrowse) {
    return (
      <BrowseDetailView
        page={activeBrowse}
        loading={browseLoading}
        getTrackLimits={getTrackLimits}
        busyMap={busyMap}
        doneMap={doneMap}
        onBack={() => {
          browseAbortRef.current?.abort();
          browseAbortRef.current = null;
          setBrowseLoading(false);
          setBrowseStack((prev) => prev.slice(0, -1));
        }}
        onOpenBrowse={openBrowse}
        onPreview={onPreview}
        onAdd={onAdd}
        onPlayNext={onPlayNext}
      />
    );
  }

  const renderSongShelf = (
    title: string,
    subtitle: string,
    tracks: TrackDto[],
    delayIndex: number,
  ) => {
    if (tracks.length === 0) return null;
    return (
      <motion.section
        initial={{ opacity: 0, y: 14 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.3, delay: delayIndex * 0.05, ease: [0.41, 0, 0.12, 0.99] }}
        className="space-y-2 overflow-x-hidden"
      >
        <div className="px-3">
          <h2 className="text-[20px] font-bold tracking-[-0.025em] text-white">{title}</h2>
          <p className="text-[12px] text-[#8e8e93]">{subtitle}</p>
        </div>
        <HorizontalSongColumns
          tracks={tracks}
          getTrackLimits={getTrackLimits}
          busyMap={busyMap}
          doneMap={doneMap}
          onPreview={onPreview}
          onAdd={onAdd}
          onPlayNext={onPlayNext}
        />
      </motion.section>
    );
  };

  const mixedShelves = suggestions?.shelves ?? [];
  const forYouTracks = suggestions?.forYou ?? [];
  const popularTracks = suggestions?.popular ?? [];
  const singAgainTracks = suggestions?.singAgain ?? [];
  const forYouTitle = suggestions?.personalizedFor
    ? `Picked for ${suggestions.personalizedFor}`
    : 'Picked for You';
  const forYouSubtitle = suggestions?.seedArtist
    ? `Because you sang & queued ${suggestions.seedArtist}`
    : 'Personalized from songs you queue & sing';

  return (
    <div className="space-y-7 pb-8 overflow-x-hidden">
      <div className="flex items-center justify-between px-3">
        <div className="flex items-center gap-2 text-[#fa2d48]">
          <Sparkles className="h-4 w-4" />
          <span className="text-xs font-semibold uppercase tracking-wider text-white/75">
            For This Room
          </span>
        </div>
        <motion.button
          type="button"
          whileTap={{ scale: 0.94 }}
          onClick={onRefresh}
          disabled={loading}
          className="bc-glass-pill flex items-center gap-1.5 rounded-full px-3 py-1.5 text-xs font-medium text-white/85 disabled:opacity-40"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${loading ? 'animate-spin' : ''}`} />
          Refresh
        </motion.button>
      </div>

      {loading && !suggestions ? (
        <div className="space-y-5 px-3">
          <div className="space-y-3">
            {Array.from({ length: 4 }).map((_, i) => (
              <div key={i} className="flex items-center gap-3">
                <div className="h-13 w-13 animate-pulse rounded-xl bg-white/10" />
                <div className="flex-1 space-y-2">
                  <div className="h-4 w-2/3 animate-pulse rounded bg-white/10" />
                  <div className="h-3 w-1/3 animate-pulse rounded bg-white/10" />
                </div>
              </div>
            ))}
          </div>
          <div className="flex gap-3 overflow-hidden">
            {Array.from({ length: 3 }).map((_, i) => (
              <div key={i} className="h-36 w-36 shrink-0 animate-pulse rounded-xl bg-white/10" />
            ))}
          </div>
        </div>
      ) : (
        <>
          {renderSongShelf(forYouTitle, forYouSubtitle, forYouTracks, 0)}

          {renderSongShelf(
            'Most Popular',
            'Room hits & trending karaoke favorites',
            popularTracks,
            1,
          )}

          {mixedShelves.slice(0, 2).map((shelf, idx) => (
            <motion.section
              key={`ds-${shelf.title}`}
              initial={{ opacity: 0, y: 14 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ duration: 0.3, delay: (idx + 2) * 0.05, ease: [0.41, 0, 0.12, 0.99] }}
              className="space-y-2.5 overflow-x-hidden"
            >
              <div className="px-3">
                <h2 className="text-[20px] font-bold tracking-[-0.025em] text-white">
                  {shelf.title}
                </h2>
                {shelf.subtitle && <p className="text-[12px] text-[#8e8e93]">{shelf.subtitle}</p>}
              </div>
              {shelf.layout === 'circles' ? (
                <div className="flex gap-3.5 overflow-x-auto px-3 pb-1 snap-x snap-mandatory no-scrollbar">
                  {shelf.items.map((item) => (
                    <CircleArtistCard
                      key={`${item.kind}-${item.id}`}
                      item={item}
                      onClick={() => openEntity(item)}
                    />
                  ))}
                </div>
              ) : (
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
            </motion.section>
          ))}

          {renderSongShelf(
            'Sing Again',
            "Songs you've queued & sung before",
            singAgainTracks,
            2,
          )}

          {renderSongShelf(
            nowPlayingTitle ? `Songs Like ${nowPlayingTitle}` : 'More Like This',
            'Swipe for more similar songs',
            suggestions?.relatedNowPlaying ?? [],
            3,
          )}

          {renderSongShelf(
            'Suggested for This Room',
            "Matches what's playing on TV",
            suggestions?.queueSuggestions ?? [],
            3,
          )}

          {mixedShelves.slice(2).map((shelf, idx) => (
            <motion.section
              key={`ds2-${shelf.title}`}
              initial={{ opacity: 0, y: 14 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ duration: 0.3, delay: (idx + 4) * 0.05, ease: [0.41, 0, 0.12, 0.99] }}
              className="space-y-2.5 overflow-x-hidden"
            >
              <div className="px-3">
                <h2 className="text-[20px] font-bold tracking-[-0.025em] text-white">
                  {shelf.title}
                </h2>
                {shelf.subtitle && <p className="text-[12px] text-[#8e8e93]">{shelf.subtitle}</p>}
              </div>
              {shelf.layout === 'circles' ? (
                <div className="flex gap-3.5 overflow-x-auto px-3 pb-1 snap-x snap-mandatory no-scrollbar">
                  {shelf.items.map((item) => (
                    <CircleArtistCard
                      key={`${item.kind}-${item.id}`}
                      item={item}
                      onClick={() => openEntity(item)}
                    />
                  ))}
                </div>
              ) : (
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
            </motion.section>
          ))}

          {renderSongShelf(
            'Quick Picks',
            'Crowd favorites ready to sing',
            suggestions?.quickPicks ?? [],
            4,
          )}
        </>
      )}
    </div>
  );
}
