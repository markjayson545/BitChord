import { useEffect, useMemo, useRef, useState } from 'react';
import { motion } from 'framer-motion';
import {
  ArrowUpLeft,
  ChevronRight,
  Clock,
  Disc3,
  ListEnd,
  ListMusic,
  ListPlus,
  Loader2,
  Search,
  User,
  X,
} from 'lucide-react';
import { fetchBrowse, fetchSearch, fetchSearchSuggestions } from '../api';
import { sizedThumb } from '../thumb';
import type { TrackLimitState } from '../playLimits';
import type {
  BrowseResponse,
  MoodGenreItem,
  SearchEntityDto,
  SearchFilter,
  SearchSectionDto,
  SearchSuggestionsResponse,
  TrackDto,
} from '../types';
import {
  CircleArtistCard,
  entityToTrack,
  MoodGenreTile,
  SquareMediaCard,
} from './BrowseCards';
import { BrowseDetailView } from './BrowseDetailView';
import { TrackRow } from './TrackRow';

const FILTERS: Array<{ id: SearchFilter; label: string }> = [
  { id: 'all', label: 'All' },
  { id: 'songs', label: 'Songs' },
  { id: 'artists', label: 'Artists' },
  { id: 'albums', label: 'Albums' },
  { id: 'playlists', label: 'Playlists' },
  { id: 'videos', label: 'Videos' },
];

const HISTORY_KEY = 'bitchord_guest_search_history';

function readSearchHistory(): string[] {
  try {
    const raw = localStorage.getItem(HISTORY_KEY);
    const parsed = raw ? (JSON.parse(raw) as unknown) : [];
    return Array.isArray(parsed)
      ? parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0).slice(0, 6)
      : [];
  } catch {
    return [];
  }
}

function saveSearchHistory(next: string[]): void {
  try {
    localStorage.setItem(HISTORY_KEY, JSON.stringify(next.slice(0, 6)));
  } catch {
    // ignore
  }
}

interface SearchTabProps {
  moods: MoodGenreItem[];
  preferMusicOnly: boolean;
  getTrackLimits: (track: TrackDto) => TrackLimitState;
  busyMap: Record<string, 'add' | 'next' | null>;
  doneMap: Record<string, 'add' | 'next' | null>;
  onPreview: (track: TrackDto) => void;
  onAdd: (track: TrackDto) => void;
  onPlayNext: (track: TrackDto) => void;
}

/**
 * BitChord-inspired Search tab:
 * - Default 'All' results with Top Result card + Songs + Artists + Albums + Playlists
 * - Artist rows (circular) & dedicated Artist/Album/Playlist detail pages
 * - 2-column grid of square cards for Albums & Playlists filters
 * - Empty state holds Recent Searches + BitChord Explore-style Moods & Genres grid
 */
export function SearchTab({
  moods,
  preferMusicOnly,
  getTrackLimits,
  busyMap,
  doneMap,
  onPreview,
  onAdd,
  onPlayNext,
}: SearchTabProps) {
  const [query, setQuery] = useState('');
  const [submittedQuery, setSubmittedQuery] = useState('');
  const [filter, setFilter] = useState<SearchFilter>('all');
  const [history, setHistory] = useState<string[]>(readSearchHistory);
  const [suggest, setSuggest] = useState<SearchSuggestionsResponse>({ queries: [], items: [] });
  const [results, setResults] = useState<SearchEntityDto[]>([]);
  const [sections, setSections] = useState<SearchSectionDto[]>([]);
  const [continuation, setContinuation] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [browseStack, setBrowseStack] = useState<BrowseResponse[]>([]);
  const [browseLoading, setBrowseLoading] = useState(false);
  const prevMusicOnlyRef = useRef(preferMusicOnly);
  const searchAbortRef = useRef<AbortController | null>(null);
  const browseAbortRef = useRef<AbortController | null>(null);

  const visibleFilters = useMemo(
    () => (preferMusicOnly ? FILTERS.filter((f) => f.id !== 'videos') : FILTERS),
    [preferMusicOnly],
  );

  // Live debounced typeahead suggestions
  useEffect(() => {
    const q = query.trim();
    if (!q || q === submittedQuery) {
      setSuggest({ queries: [], items: [] });
      return;
    }
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      fetchSearchSuggestions(q, controller.signal).then(setSuggest).catch(() => {});
    }, 240);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [query, submittedQuery]);

  const pushHistory = (term: string) => {
    const clean = term.trim();
    if (!clean) return;
    setHistory((prev) => {
      const next = [clean, ...prev.filter((h) => h.toLowerCase() !== clean.toLowerCase())].slice(0, 6);
      saveSearchHistory(next);
      return next;
    });
  };

  const runSearch = async (q: string, nextFilter: SearchFilter = filter) => {
    const trimmed = q.trim();
    if (!trimmed) return;
    setBrowseStack([]);
    setSubmittedQuery(trimmed);
    setQuery(trimmed);
    setFilter(nextFilter);
    setSuggest({ queries: [], items: [] });
    pushHistory(trimmed);
    searchAbortRef.current?.abort();
    const controller = new AbortController();
    searchAbortRef.current = controller;
    setLoading(true);
    try {
      const page = await fetchSearch(trimmed, nextFilter, undefined, controller.signal);
      if (searchAbortRef.current !== controller) return;
      setResults(page.items);
      setSections(page.sections ?? []);
      setContinuation(page.continuation);
    } catch {
      // Aborted (superseded) or failed search; keep prior results visible.
    } finally {
      if (searchAbortRef.current === controller) setLoading(false);
    }
  };

  // Refresh active search results and hide the Videos filter immediately when TV toggles music-only.
  useEffect(() => {
    const changed = prevMusicOnlyRef.current !== preferMusicOnly;
    prevMusicOnlyRef.current = preferMusicOnly;
    if (preferMusicOnly && filter === 'videos') {
      if (submittedQuery) {
        runSearch(submittedQuery, 'all');
      } else {
        setFilter('all');
      }
      return;
    }
    if (changed && submittedQuery) {
      runSearch(submittedQuery, filter);
    }
  }, [preferMusicOnly]);

  const loadMore = async () => {
    if (!continuation || loadingMore) return;
    searchAbortRef.current?.abort();
    const controller = new AbortController();
    searchAbortRef.current = controller;
    setLoadingMore(true);
    try {
      const page = await fetchSearch(submittedQuery, filter, continuation, controller.signal);
      if (searchAbortRef.current !== controller) return;
      setResults((prev) => [...prev, ...page.items]);
      setContinuation(page.continuation);
    } catch {
      // Aborted or failed pagination; keep current results.
    } finally {
      if (searchAbortRef.current === controller) setLoadingMore(false);
    }
  };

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

  const renderTrackRow = (item: SearchEntityDto, keyPrefix = '') => {
    const track = entityToTrack(item);
    const limits = getTrackLimits(track);
    return (
      <TrackRow
        key={`${keyPrefix}${item.kind}-${item.id}`}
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
  };

  const renderBrowseRow = (item: SearchEntityDto, keyPrefix = '') => {
    const isArtist = item.kind === 'artist';
    const isAlbum = item.kind === 'album';
    return (
      <button
        key={`${keyPrefix}${item.kind}-${item.id}`}
        type="button"
        onClick={() => openEntity(item)}
        className="flex w-full items-center gap-3 rounded-2xl px-2 py-2 text-left transition hover:bg-white/[0.06]"
      >
        <div
          className={`h-13 w-13 shrink-0 overflow-hidden bg-[#1c1c1e] ring-1 ring-white/10 ${
            isArtist ? 'rounded-full' : 'rounded-xl'
          }`}
        >
          {item.thumbnailUrl ? (
            <img src={sizedThumb(item.thumbnailUrl, 176)} alt="" referrerPolicy="no-referrer" className="h-full w-full object-cover" loading="lazy" decoding="async" />
          ) : (
            <div className="flex h-full w-full items-center justify-center text-white/35">
              {isArtist ? (
                <User className="h-5 w-5" />
              ) : isAlbum ? (
                <Disc3 className="h-5 w-5" />
              ) : (
                <ListMusic className="h-5 w-5" />
              )}
            </div>
          )}
        </div>
        <div className="min-w-0 flex-1">
          <div className="truncate text-[15px] font-semibold text-white">{item.title}</div>
          <div className="truncate text-[13px] text-[#8e8e93]">
            {item.subtitle || (isArtist ? 'Artist' : isAlbum ? 'Album' : 'Playlist')}
          </div>
        </div>
        <ChevronRight className="h-4 w-4 shrink-0 text-white/35" />
      </button>
    );
  };

  const renderTopResult = (item: SearchEntityDto) => {
    const isArtist = item.kind === 'artist';
    const isSong = Boolean(item.videoId);
    const track = isSong ? entityToTrack(item) : null;
    const limits = track ? getTrackLimits(track) : null;

    return (
      <div className="mx-2 rounded-[22px] bg-[#1c1c1e]/82 p-4 ring-1 ring-white/10 backdrop-blur-md">
        <div className="mb-2.5 text-[11px] font-bold uppercase tracking-wider text-white/55">
          Top Result
        </div>
        <button
          type="button"
          onClick={() => openEntity(item)}
          className="flex w-full items-center gap-3.5 text-left"
        >
          <div
            className={`h-[72px] w-[72px] shrink-0 overflow-hidden bg-black/40 shadow-xl ring-1 ring-white/14 ${
              isArtist ? 'rounded-full' : 'rounded-[12px]'
            }`}
          >
            {item.thumbnailUrl ? (
              <img src={sizedThumb(item.thumbnailUrl, 176)} alt="" referrerPolicy="no-referrer" className="h-full w-full object-cover" loading="lazy" decoding="async" />
            ) : (
              <div className="flex h-full w-full items-center justify-center text-white/35">
                {isArtist ? <User className="h-7 w-7" /> : <Disc3 className="h-7 w-7" />}
              </div>
            )}
          </div>
          <div className="min-w-0 flex-1">
            <div className="line-clamp-2 text-[20px] leading-tight font-bold tracking-[-0.02em] text-white">
              {item.title}
            </div>
            <div className="mt-1 truncate text-[13px] text-[#8e8e93]">
              {item.subtitle || (isArtist ? 'Artist' : item.kind === 'album' ? 'Album' : 'Song')}
            </div>
          </div>
        </button>

        {isSong && track && limits ? (
          <div className="mt-3.5 flex gap-2">
            {limits.allowPlayNext && (
              <motion.button
                type="button"
                whileTap={{ scale: 0.96 }}
                onClick={() => onPlayNext(track)}
                className={`flex flex-1 items-center justify-center gap-1.5 rounded-full py-2 text-xs font-semibold ring-1 transition ${
                  !limits.canPlayNext
                    ? 'bg-white/[0.06] text-white/50 ring-white/10'
                    : 'bg-white/12 text-white ring-white/15 hover:bg-white/18'
                }`}
              >
                <ListPlus className="h-3.5 w-3.5" />
                <span>{limits.inMyPlayNext ? 'In Play Next' : 'Play Next'}</span>
              </motion.button>
            )}
            <motion.button
              type="button"
              whileTap={{ scale: 0.96 }}
              onClick={() => onAdd(track)}
              className={`flex flex-1 items-center justify-center gap-1.5 rounded-full py-2 text-xs font-semibold transition ${
                !limits.canAdd
                  ? 'bg-white/10 text-white/55 ring-1 ring-white/12'
                  : 'bg-[#fa2d48] text-white hover:bg-[#ff425b]'
              }`}
            >
              <ListEnd className="h-3.5 w-3.5" />
              <span>
                {limits.isNowPlaying
                  ? 'Playing'
                  : limits.inUserQueue
                    ? 'Queued'
                    : 'Add to Queue'}
              </span>
            </motion.button>
          </div>
        ) : (
          <div className="mt-3.5 flex">
            <motion.button
              type="button"
              whileTap={{ scale: 0.96 }}
              onClick={() => openEntity(item)}
              className="inline-flex items-center gap-1.5 rounded-full bg-white/14 px-4 py-2 text-xs font-semibold text-white ring-1 ring-white/12 hover:bg-white/20"
            >
              <span>Open {isArtist ? 'Artist' : item.kind === 'album' ? 'Album' : 'Playlist'}</span>
              <ChevronRight className="h-3.5 w-3.5" />
            </motion.button>
          </div>
        )}
      </div>
    );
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

  return (
    <div className="space-y-4 pb-8 overflow-x-hidden">
      {/* Search Box */}
      <form
        onSubmit={(e) => {
          e.preventDefault();
          runSearch(query);
        }}
        className="px-2"
      >
        <div className="flex items-center gap-2.5 rounded-2xl bg-[#1c1c1e] px-3.5 py-2.5 ring-1 ring-white/10 focus-within:ring-white/45">
          <Search className="h-4.5 w-4.5 shrink-0 text-white/50" />
          <input
            type="text"
            inputMode="search"
            enterKeyHint="search"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Songs, artists, albums, or playlists…"
            className="w-full bg-transparent text-[15px] text-white placeholder:text-white/40 focus:outline-none"
          />
          {query && (
            <button
              type="button"
              onClick={() => {
                setQuery('');
                setSubmittedQuery('');
                setResults([]);
                setSections([]);
                setSuggest({ queries: [], items: [] });
              }}
              className="flex h-6 w-6 items-center justify-center rounded-full bg-white/15 text-white/75"
              aria-label="Clear search"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
        </div>
      </form>

      {/* Live Typeahead Dropdown (BitChord SuggestionRow + Media Hits) */}
      {(suggest.queries.length > 0 || suggest.items.length > 0) && (
        <div className="mx-2 space-y-1.5 rounded-2xl bg-[#141418]/92 p-2 ring-1 ring-white/10 backdrop-blur-xl">
          {suggest.queries.length > 0 && (
            <div className="space-y-0.5">
              {suggest.queries.slice(0, 4).map((q) => (
                <div key={q} className="flex items-center gap-2 rounded-xl px-2 py-1.5 hover:bg-white/[0.06]">
                  <button
                    type="button"
                    onClick={() => runSearch(q)}
                    className="flex min-w-0 flex-1 items-center gap-3 text-left"
                  >
                    <Search className="h-4 w-4 shrink-0 text-white/45" />
                    <span className="truncate text-[14px] font-medium text-white/92">{q}</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => setQuery(q)}
                    className="flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-white/45 hover:bg-white/10 hover:text-white"
                    aria-label={`Fill search with ${q}`}
                  >
                    <ArrowUpLeft className="h-4 w-4" />
                  </button>
                </div>
              ))}
            </div>
          )}
          {suggest.items.length > 0 && (
            <div className="space-y-0.5 border-t border-white/10 pt-1.5">
              {suggest.items.slice(0, 6).map((item) =>
                item.videoId ? renderTrackRow(item, 'ta-') : renderBrowseRow(item, 'ta-'),
              )}
            </div>
          )}
        </div>
      )}

      {/* Filter Chips (All · Songs · Artists · Albums · Playlists [· Videos]) */}
      {submittedQuery && (
        <div className="flex gap-2 overflow-x-auto px-2 no-scrollbar">
          {visibleFilters.map((f) => {
            const active = filter === f.id;
            return (
              <motion.button
                key={f.id}
                type="button"
                whileTap={{ scale: 0.94 }}
                onClick={() => runSearch(submittedQuery, f.id)}
                className={`relative shrink-0 rounded-full px-3.5 py-1.5 text-xs font-semibold transition-colors ${
                  active ? 'text-black' : 'bg-white/[0.08] text-white/75 hover:bg-white/[0.14]'
                }`}
              >
                {active && (
                  <motion.span
                    layoutId="searchFilterPill"
                    transition={{ type: 'spring', stiffness: 450, damping: 32 }}
                    className="absolute inset-0 rounded-full bg-white"
                  />
                )}
                <span className="relative z-10">{f.label}</span>
              </motion.button>
            );
          })}
        </div>
      )}

      {/* Search Results */}
      {loading ? (
        <div className="flex justify-center py-12">
          <Loader2 className="h-6 w-6 animate-spin text-[#fa2d48]" />
        </div>
      ) : submittedQuery && filter === 'all' && sections.length > 0 ? (
        <div className="space-y-6">
          {sections.map((section, idx) => {
            if (section.kind === 'top' && section.items[0]) {
              return <div key={`sec-top-${idx}`}>{renderTopResult(section.items[0])}</div>;
            }
            if (section.kind === 'artists') {
              return (
                <section key={`sec-art-${idx}`} className="space-y-2.5 overflow-x-hidden">
                  <div className="px-3">
                    <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">
                      {section.title}
                    </h3>
                  </div>
                  <div className="flex gap-3.5 overflow-x-auto px-3 pb-1 snap-x snap-mandatory no-scrollbar">
                    {section.items.map((item) => (
                      <CircleArtistCard
                        key={`${item.kind}-${item.id}`}
                        item={item}
                        onClick={() => openEntity(item)}
                      />
                    ))}
                  </div>
                </section>
              );
            }
            if (section.kind === 'albums' || section.kind === 'playlists') {
              return (
                <section key={`sec-sq-${idx}`} className="space-y-2.5 overflow-x-hidden">
                  <div className="px-3">
                    <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">
                      {section.title}
                    </h3>
                  </div>
                  <div className="flex gap-3 overflow-x-auto px-3 pb-1 snap-x snap-mandatory no-scrollbar">
                    {section.items.map((item) => (
                      <SquareMediaCard
                        key={`${item.kind}-${item.id}`}
                        item={item}
                        onClick={() => openEntity(item)}
                      />
                    ))}
                  </div>
                </section>
              );
            }
            return (
              <section key={`sec-song-${idx}`} className="space-y-0.5">
                <div className="px-3 pb-1">
                  <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">
                    {section.title}
                  </h3>
                </div>
                {section.items.map((item) =>
                  item.videoId ? renderTrackRow(item, `s${idx}-`) : renderBrowseRow(item, `s${idx}-`),
                )}
              </section>
            );
          })}
        </div>
      ) : results.length > 0 ? (
        <div className="space-y-3">
          {filter === 'albums' || filter === 'playlists' ? (
            <div className="grid grid-cols-2 gap-3.5 px-3">
              {results.map((item) => (
                <SquareMediaCard
                  key={`${item.kind}-${item.id}`}
                  item={item}
                  fullWidth
                  onClick={() => openEntity(item)}
                />
              ))}
            </div>
          ) : (
            <div className="space-y-0.5">
              {results.map((item) =>
                item.videoId ? renderTrackRow(item) : renderBrowseRow(item),
              )}
            </div>
          )}
          {continuation && (
            <div className="pt-2 text-center">
              <button
                type="button"
                onClick={loadMore}
                disabled={loadingMore}
                className="bc-glass-pill inline-flex items-center gap-2 rounded-full px-5 py-2 text-xs font-semibold text-white/85"
              >
                {loadingMore && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
                Load More
              </button>
            </div>
          )}
        </div>
      ) : submittedQuery ? (
        <p className="py-10 text-center text-sm text-white/45">No matches found.</p>
      ) : suggest.queries.length === 0 && suggest.items.length === 0 ? (
        <div className="space-y-6 px-3 pt-1">
          {/* Recent Searches */}
          {history.length > 0 && (
            <section className="space-y-2.5">
              <div className="flex items-center justify-between">
                <h3 className="text-[16px] font-bold tracking-[-0.015em] text-white">
                  Recent Searches
                </h3>
                <button
                  type="button"
                  onClick={() => {
                    setHistory([]);
                    saveSearchHistory([]);
                  }}
                  className="text-xs font-semibold text-[#fa2d48]"
                >
                  Clear
                </button>
              </div>
              <div className="flex flex-wrap gap-2">
                {history.map((term) => (
                  <button
                    key={term}
                    type="button"
                    onClick={() => runSearch(term)}
                    className="bc-glass-pill inline-flex items-center gap-1.5 rounded-full px-3 py-1.5 text-xs font-medium text-white/85"
                  >
                    <Clock className="h-3 w-3 text-white/45" />
                    <span>{term}</span>
                  </button>
                ))}
              </div>
            </section>
          )}

          {/* Moods & Genres Grid (moved from Discover, styled like BitChord ExploreScreen.kt) */}
          {moods.length > 0 && (
            <section className="space-y-3">
              <div>
                <h3 className="text-[19px] font-bold tracking-[-0.02em] text-white">
                  Browse Moods &amp; Genres
                </h3>
                <p className="text-[12px] text-[#8e8e93]">
                  Tap a mood to explore playlists and songs
                </p>
              </div>
              <div className="grid grid-cols-2 gap-2.5">
                {moods.map((mood) => (
                  <MoodGenreTile
                    key={`${mood.browseId}-${mood.title}`}
                    mood={mood}
                    onClick={() => openBrowse(mood.browseId, mood.params, mood.title, 'mood')}
                  />
                ))}
              </div>
            </section>
          )}
        </div>
      ) : null}
    </div>
  );
}
