import { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { AnimatePresence, MotionConfig, motion } from 'framer-motion';
import { Compass, ListMusic, Mic2, Search, User, Users } from 'lucide-react';
import {
  enqueueTrack,
  ensureGuestSession,
  fetchLyrics,
  fetchSuggestions,
  getGuestId,
  saveGuestProfile,
  sendOwnerControl,
  type OwnerControlAction,
} from './api';
import { DiscoverTab } from './components/DiscoverTab';
import { GuestNameGate } from './components/GuestNameGate';
import { GuestNameModal } from './components/GuestNameModal';
import { MiniNowPlaying } from './components/MiniNowPlaying';
import type { NowPlayingModalMode } from './components/NowPlayingModal';
import { useTvState } from './hooks/useTvState';
import { evaluateTrackLimits } from './playLimits';
import type {
  LyricsResultDto,
  QueueItemDto,
  SuggestionsResponse,
  TrackDto,
} from './types';

type TabId = 'discover' | 'search' | 'queue';

// Secondary tabs and modals load on demand instead of bloating the initial
// bundle every guest phone has to download and parse before first paint.
const loadSearchTab = () => import('./components/SearchTab');
const loadQueueTab = () => import('./components/QueueTab');
const loadNowPlayingModal = () => import('./components/NowPlayingModal');
const loadSongPreviewSheet = () => import('./components/SongPreviewSheet');
const SearchTab = lazy(() => loadSearchTab().then((m) => ({ default: m.SearchTab })));
const QueueTab = lazy(() => loadQueueTab().then((m) => ({ default: m.QueueTab })));
const NowPlayingModal = lazy(() =>
  loadNowPlayingModal().then((m) => ({ default: m.NowPlayingModal })),
);
const SongPreviewSheet = lazy(() =>
  loadSongPreviewSheet().then((m) => ({ default: m.SongPreviewSheet })),
);

const SUGGESTIONS_CACHE_KEY = 'bitchord_suggestions_cache_v1';
const SUGGESTIONS_CACHE_MAX_AGE_MS = 10 * 60_000;

function readCachedSuggestions(guestId: string): SuggestionsResponse | null {
  try {
    const raw = sessionStorage.getItem(SUGGESTIONS_CACHE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as { guestId?: string; savedAt?: number; data?: SuggestionsResponse };
    if (parsed.guestId !== guestId || !parsed.data || !Array.isArray(parsed.data.shelves)) return null;
    if (!parsed.savedAt || Date.now() - parsed.savedAt > SUGGESTIONS_CACHE_MAX_AGE_MS) return null;
    return parsed.data;
  } catch {
    return null;
  }
}

function writeCachedSuggestions(guestId: string, data: SuggestionsResponse): void {
  try {
    sessionStorage.setItem(
      SUGGESTIONS_CACHE_KEY,
      JSON.stringify({ guestId, savedAt: Date.now(), data }),
    );
  } catch {
    // ignore storage errors
  }
}

function readStoredGuestName(): string {
  try {
    const raw = (localStorage.getItem('bitchord_guest_name') || '').trim();
    return raw.toLowerCase() === 'guest' ? '' : raw;
  } catch {
    return '';
  }
}

export default function App() {
  const tvState = useTvState();
  const tvStateRef = useRef(tvState);
  tvStateRef.current = tvState;
  const [tab, setTab] = useState<TabId>('discover');
  const [suggestions, setSuggestions] = useState<SuggestionsResponse | null>(() =>
    readCachedSuggestions(getGuestId()),
  );
  const suggestionsRef = useRef(suggestions);
  suggestionsRef.current = suggestions;
  const suggestionsAbortRef = useRef<AbortController | null>(null);
  const suggestionsRequestRef = useRef(0);
  const liveLyricsAttemptRef = useRef<string | null>(null);
  const [suggestLoading, setSuggestLoading] = useState(false);
  const [liveLyrics, setLiveLyrics] = useState<LyricsResultDto>({ syncType: 'none', lines: [] });
  const [liveLyricsLoading, setLiveLyricsLoading] = useState(false);
  const [lyricsRetryKey, setLyricsRetryKey] = useState(0);
  const [previewTrack, setPreviewTrack] = useState<TrackDto | null>(null);
  const [nowPlayingOpen, setNowPlayingOpen] = useState(false);
  const [nowPlayingMode, setNowPlayingMode] = useState<NowPlayingModalMode>('player');
  const [nowPlayingVocalsOpen, setNowPlayingVocalsOpen] = useState(false);
  const lastTurnTrackRef = useRef<string | null>(null);
  const [nameModalOpen, setNameModalOpen] = useState(false);
  const [guestName, setGuestName] = useState<string>(readStoredGuestName);
  const [myGuestId, setMyGuestId] = useState<string>(() => getGuestId());
  const [toast, setToast] = useState<{ msg: string; error?: boolean } | null>(null);
  const [busyMap, setBusyMap] = useState<Record<string, 'add' | 'next' | null>>({});
  const [doneMap, setDoneMap] = useState<Record<string, 'add' | 'next' | null>>({});

  // Establish or resume persistent per-device token session on load.
  useEffect(() => {
    let active = true;
    const local = readStoredGuestName();
    ensureGuestSession(local || undefined).then((session) => {
      if (!active || !session) return;
      if (session.guestId) setMyGuestId(session.guestId);
      if (session.guestName) {
        setGuestName(session.guestName);
        try {
          localStorage.setItem('bitchord_guest_name', session.guestName);
        } catch {
          // ignore
        }
      }
    });
    return () => {
      active = false;
    };
  }, []);

  const showToast = useCallback((msg: string, error = false) => {
    setToast({ msg, error });
    window.setTimeout(() => {
      setToast((prev) => (prev?.msg === msg ? null : prev));
    }, 2600);
  }, []);

  const loadSuggestions = useCallback(async () => {
    suggestionsAbortRef.current?.abort();
    const controller = new AbortController();
    suggestionsAbortRef.current = controller;
    const requestId = ++suggestionsRequestRef.current;
    setSuggestLoading(true);
    try {
      // Core shelves first (fast, cache-friendly), radio-based lists after.
      const core = await fetchSuggestions('core', controller.signal);
      if (requestId !== suggestionsRequestRef.current) return;
      const prev = suggestionsRef.current;
      const mergedCore: SuggestionsResponse = prev
        ? {
            ...core,
            forYou: prev.forYou,
            queueSuggestions: prev.queueSuggestions,
            relatedNowPlaying: prev.relatedNowPlaying,
          }
        : core;
      setSuggestions(mergedCore);
      writeCachedSuggestions(getGuestId(), mergedCore);
      setSuggestLoading(false);
      try {
        const radio = await fetchSuggestions('radio', controller.signal);
        if (requestId !== suggestionsRequestRef.current) return;
        const merged: SuggestionsResponse = {
          ...(suggestionsRef.current ?? mergedCore),
          forYou: radio.forYou,
          queueSuggestions: radio.queueSuggestions,
          relatedNowPlaying: radio.relatedNowPlaying,
        };
        setSuggestions(merged);
        writeCachedSuggestions(getGuestId(), merged);
      } catch {
        // Keep the core shelves visible if the radio lists fail.
      }
    } catch {
      // Keep prior suggestions visible.
    } finally {
      if (requestId === suggestionsRequestRef.current) setSuggestLoading(false);
    }
  }, []);

  const currentVideoId = tvState.nowPlaying?.videoId ?? '';
  const currentDurationSec = Math.round(
    (tvState.nowPlaying?.durationMs ?? (tvState.durationMs > 0 ? tvState.durationMs : 0)) / 1000,
  );

  const preferMusicOnly = tvState.preferMusicOnly ?? true;

  // Load initial suggestions and refresh gently when TV track, session, or music-only changes.
  useEffect(() => {
    loadSuggestions();
  }, [currentVideoId, myGuestId, preferMusicOnly, loadSuggestions]);

  // Fetch synced lyrics only while the Now Playing modal is open; fetching
  // on every song change wasted bandwidth/CPU when nobody viewed lyrics.
  useEffect(() => {
    const track = tvState.nowPlaying;
    if (!track) {
      setLiveLyrics({ syncType: 'none', lines: [] });
      setLiveLyricsLoading(false);
      return;
    }
    if (!nowPlayingOpen) {
      setLiveLyricsLoading(false);
      return;
    }
    let active = true;
    const controller = new AbortController();
    setLiveLyricsLoading(true);
    const enrichedTrack: TrackDto = {
      ...track,
      durationMs:
        track.durationMs && track.durationMs > 0
          ? track.durationMs
          : tvState.durationMs > 0
            ? tvState.durationMs
            : undefined,
    };
    fetchLyrics(enrichedTrack, controller.signal)
      .then((res) => {
        if (active) setLiveLyrics(res);
      })
      .catch(() => {
        if (active) setLiveLyrics({ syncType: 'none', lines: [] });
      })
      .finally(() => {
        if (active) {
          liveLyricsAttemptRef.current = track.videoId;
          setLiveLyricsLoading(false);
        }
      });
    return () => {
      active = false;
      controller.abort();
    };
  }, [currentVideoId, currentDurationSec > 0 ? 1 : 0, lyricsRetryKey, nowPlayingOpen]);

  // Retry once automatically when opening Now Playing if lyrics were previously empty.
  useEffect(() => {
    if (
      nowPlayingOpen &&
      tvState.nowPlaying &&
      !liveLyricsLoading &&
      liveLyrics.lines.length === 0 &&
      liveLyricsAttemptRef.current === tvState.nowPlaying.videoId
    ) {
      setLyricsRetryKey((k) => k + 1);
    }
  }, [nowPlayingOpen]);

  // Read latest TV state via ref so callbacks stay stable across the frequent
  // position-only state broadcasts (memoized rows can then skip re-renders).
  const getTrackLimits = useCallback(
    (track: TrackDto) => evaluateTrackLimits(track, tvStateRef.current, myGuestId),
    [myGuestId],
  );

  const previewLimits = useMemo(
    () => evaluateTrackLimits(previewTrack, tvState, myGuestId),
    [previewTrack, tvState, myGuestId],
  );

  const previewOwnQueueItem = useMemo(() => {
    if (!previewTrack) return null;
    return (
      tvState.queue.find(
        (q) =>
          q.index > tvState.currentIndex &&
          q.tier === 'USER_QUEUE' &&
          q.videoId === previewTrack.videoId &&
          q.ownerId === myGuestId,
      ) ?? null
    );
  }, [previewTrack, tvState.queue, tvState.currentIndex, myGuestId]);

  const upcomingCount = useMemo(
    () => tvState.queue.filter((q) => !q.isCurrent && q.index > tvState.currentIndex).length,
    [tvState.queue, tvState.currentIndex],
  );

  const handleEnqueue = useCallback(
    async (action: 'add' | 'next', track: TrackDto): Promise<boolean> => {
      const limits = evaluateTrackLimits(track, tvStateRef.current, myGuestId);
      const blockedReason = action === 'next' ? limits.playNextBlockedReason : limits.addBlockedReason;
      if (blockedReason) {
        showToast(blockedReason, true);
        return false;
      }
      setBusyMap((prev) => ({ ...prev, [track.videoId]: action }));
      try {
        await enqueueTrack(action, track, guestName);
        setDoneMap((prev) => ({ ...prev, [track.videoId]: action }));
        showToast(
          action === 'next'
            ? `Playing "${track.title}" next`
            : `Added "${track.title}" to queue`,
        );
        window.setTimeout(() => {
          setDoneMap((prev) => ({ ...prev, [track.videoId]: null }));
        }, 2000);
        window.setTimeout(() => {
          loadSuggestions();
        }, 400);
        return true;
      } catch (err) {
        const message = err instanceof Error ? err.message : 'Could not add song';
        showToast(message, true);
        return false;
      } finally {
        setBusyMap((prev) => ({ ...prev, [track.videoId]: null }));
      }
    },
    [guestName, loadSuggestions, myGuestId, showToast],
  );

  const handleAddTrack = useCallback(
    (track: TrackDto) => {
      void handleEnqueue('add', track);
    },
    [handleEnqueue],
  );

  const handlePlayNextTrack = useCallback(
    (track: TrackDto) => {
      void handleEnqueue('next', track);
    },
    [handleEnqueue],
  );

  const handlePreviewTrack = useCallback((track: TrackDto | null) => {
    if (track) void loadSongPreviewSheet();
    setPreviewTrack(track);
  }, []);

  const saveGuestName = (next: string) => {
    const cleaned = next.trim().slice(0, 24);
    if (!cleaned) return;
    setGuestName(cleaned);
    try {
      localStorage.setItem('bitchord_guest_name', cleaned);
    } catch {
      // ignore
    }
    saveGuestProfile(cleaned).catch(() => {});
  };

  const handleOwnerControl = useCallback(
    (payload: OwnerControlAction) => {
      sendOwnerControl(payload)
        .then(() => {
          if (payload.action === 'skip') showToast('Skipped to next song');
          else if (payload.action === 'restart') showToast('Restarted song');
          else if (payload.action === 'remove_own') showToast('Removed from queue');
        })
        .catch((err) => {
          const message = err instanceof Error ? err.message : 'Action failed';
          showToast(message, true);
        });
    },
    [showToast],
  );

  const handleRemoveOwnQueue = useCallback(
    (item: QueueItemDto) => {
      handleOwnerControl({ action: 'remove_own', videoId: item.videoId, index: item.index });
    },
    [handleOwnerControl],
  );

  const openNowPlaying = (mode: NowPlayingModalMode = 'player', openVocals = false) => {
    void loadNowPlayingModal();
    setNowPlayingMode(mode);
    setNowPlayingVocalsOpen(openVocals);
    setNowPlayingOpen(true);
  };

  // Alert the guest once per song when their queued track starts playing on TV.
  useEffect(() => {
    const videoId = tvState.nowPlaying?.videoId ?? null;
    const isMine = Boolean(videoId && tvState.nowPlayingOwnerId && tvState.nowPlayingOwnerId === myGuestId);
    if (!isMine || !videoId) return;
    if (lastTurnTrackRef.current === videoId) return;
    lastTurnTrackRef.current = videoId;
    const hasVocals = tvState.karaokeAvailable || tvState.karaokeActive;
    showToast(
      hasVocals ? "It's your turn! Tap the mic for vocal controls." : "It's your turn!",
    );
  }, [
    tvState.nowPlaying?.videoId,
    tvState.nowPlayingOwnerId,
    tvState.karaokeAvailable,
    tvState.karaokeActive,
    myGuestId,
    showToast,
  ]);

  const needsName = guestName.trim().length === 0;

  return (
    <MotionConfig reducedMotion="user">
      <div className="relative flex h-full flex-col overflow-hidden bg-black">
        {/* Subtle BitChord artwork tint drifting behind the OLED black pages */}
        <AnimatePresence mode="wait">
          {tvState.nowPlaying?.thumbnailUrl && (
            <motion.div
              key={tvState.nowPlaying.thumbnailUrl}
              initial={{ opacity: 0 }}
              animate={{ opacity: 1 }}
              exit={{ opacity: 0 }}
              transition={{ duration: 0.9, ease: [0.41, 0, 0.12, 0.99] }}
              className="pointer-events-none fixed inset-0 z-0 overflow-hidden"
            >
              <img
                src={tvState.nowPlaying.thumbnailUrl}
                alt=""
                referrerPolicy="no-referrer"
                className="animate-ambient-float h-full w-full object-cover opacity-[0.16] blur-[95px] saturate-150"
              />
              <div className="absolute inset-0 bg-gradient-to-b from-black/50 via-black/82 to-black" />
            </motion.div>
          )}
        </AnimatePresence>

        {/* Top Header */}
        <header className="relative z-10 mx-auto flex w-full max-w-2xl items-center justify-between px-4 pt-[max(0.9rem,var(--safe-top))] pb-2">
          <div className="flex items-center gap-2.5">
            <div className="flex h-8 w-8 items-center justify-center rounded-[10px] bg-[#1c1c1e] shadow-md ring-1 ring-white/12">
              <Mic2 className="h-4.5 w-4.5 text-[#fa2d48]" />
            </div>
            <div>
              <h1 className="text-[16px] leading-tight font-bold tracking-[-0.02em] text-white">
                BitChord
              </h1>
              <div className="flex items-center gap-1.5 text-[11px] text-[#8e8e93]">
                <span className="relative inline-flex h-2 w-2 items-center justify-center">
                  {tvState.connected && (
                    <span className="animate-live-pulse absolute inline-flex h-full w-full rounded-full bg-emerald-400" />
                  )}
                  <span
                    className={`relative inline-block h-1.5 w-1.5 rounded-full ${
                      tvState.connected ? 'bg-emerald-400' : 'bg-amber-400'
                    }`}
                  />
                </span>
                <span className="max-w-[140px] truncate">
                  {tvState.connected ? tvState.deviceName : 'Connecting to TV…'}
                </span>
                {tvState.guestCount > 0 && (
                  <span className="inline-flex items-center gap-0.5 text-white/45">
                    · <Users className="h-2.5 w-2.5" /> {tvState.guestCount}
                  </span>
                )}
              </div>
            </div>
          </div>

          <motion.button
            type="button"
            whileTap={{ scale: 0.94 }}
            onClick={() => setNameModalOpen(true)}
            className="bc-glass-pill flex items-center gap-1.5 rounded-full px-3 py-1.5 text-xs font-semibold text-white/90"
          >
            <User className="h-3.5 w-3.5 text-[#fa2d48]" />
            <span className="max-w-[96px] truncate">{guestName || 'Name'}</span>
          </motion.button>
        </header>

        {/* Main Scroll Area */}
        <main className="relative z-10 flex-1 overflow-y-auto px-2 pt-2 no-scrollbar">
          <div className="mx-auto max-w-2xl pb-4">
            <AnimatePresence mode="wait">
              <motion.div
                key={tab}
                initial={{ opacity: 0, y: 12, scale: 0.99 }}
                animate={{ opacity: 1, y: 0, scale: 1 }}
                exit={{ opacity: 0, y: -8, scale: 0.99 }}
                transition={{ duration: 0.22, ease: [0.41, 0, 0.12, 0.99] }}
              >
                <Suspense
                  fallback={
                    <div className="px-3 py-10 text-center text-sm text-[#8e8e93]">Loading…</div>
                  }
                >
                {tab === 'discover' && (
                  <DiscoverTab
                    suggestions={suggestions}
                    loading={suggestLoading}
                    nowPlayingTitle={tvState.nowPlaying?.title}
                    getTrackLimits={getTrackLimits}
                    busyMap={busyMap}
                    doneMap={doneMap}
                    onRefresh={loadSuggestions}
                    onPreview={handlePreviewTrack}
                    onAdd={handleAddTrack}
                    onPlayNext={handlePlayNextTrack}
                  />
                )}
                {tab === 'search' && (
                  <SearchTab
                    moods={suggestions?.moods ?? []}
                    preferMusicOnly={preferMusicOnly}
                    getTrackLimits={getTrackLimits}
                    busyMap={busyMap}
                    doneMap={doneMap}
                    onPreview={handlePreviewTrack}
                    onAdd={handleAddTrack}
                    onPlayNext={handlePlayNextTrack}
                  />
                )}
                {tab === 'queue' && (
                  <QueueTab
                    state={tvState}
                    myGuestId={myGuestId}
                    onPreview={handlePreviewTrack}
                    onRemoveOwn={handleRemoveOwnQueue}
                    onOpenNowPlaying={() => openNowPlaying('player')}
                  />
                )}
                </Suspense>
              </motion.div>
            </AnimatePresence>
          </div>
        </main>

        {/* BitChord Floating Dock: 56px MiniPlayer Pill + 3-Tab Glass Capsule */}
        <div className="relative z-20 flex flex-col items-center pb-[max(0.6rem,var(--safe-bottom))]">
          <MiniNowPlaying
            state={tvState}
            myGuestId={myGuestId}
            onOpenPlayer={() => openNowPlaying('player')}
            onOpenLyrics={() => openNowPlaying('lyrics')}
            onOpenVocals={() => openNowPlaying('lyrics', true)}
          />
          <nav className="bc-glass-bar mx-3 flex w-[calc(100%-1.5rem)] max-w-2xl items-center justify-around rounded-full px-1.5 py-1.5">
            {[
              { id: 'discover' as const, label: 'Discover', icon: Compass },
              { id: 'search' as const, label: 'Search', icon: Search },
              { id: 'queue' as const, label: 'Queue', icon: ListMusic },
            ].map(({ id, label, icon: Icon }) => {
              const active = tab === id;
              return (
                <motion.button
                  key={id}
                  type="button"
                  whileTap={{ scale: 0.93 }}
                  onClick={() => {
                    if (id === 'search') void loadSearchTab();
                    if (id === 'queue') void loadQueueTab();
                    setTab(id);
                  }}
                  className={`relative flex flex-1 flex-col items-center gap-0.5 rounded-full py-1.5 transition-colors ${
                    active ? 'text-white' : 'text-[#8e8e93] hover:text-white/80'
                  }`}
                >
                  {active && (
                    <motion.span
                      layoutId="bcNavPill"
                      transition={{ type: 'spring', stiffness: 440, damping: 34 }}
                      className="absolute inset-0 rounded-full bg-white/[0.14]"
                    />
                  )}
                  <span className="relative z-10 inline-flex items-center justify-center">
                    <Icon className={`h-5 w-5 ${active ? 'text-[#fa2d48]' : ''}`} />
                    {id === 'queue' && upcomingCount > 0 && (
                      <span className="absolute -top-1 -right-2 flex h-3.5 min-w-[14px] items-center justify-center rounded-full bg-[#fa2d48] px-1 text-[8px] font-bold text-white">
                        {upcomingCount > 9 ? '9+' : upcomingCount}
                      </span>
                    )}
                  </span>
                  <span className="relative z-10 text-[10px] font-semibold tracking-[0.01em]">
                    {label}
                  </span>
                </motion.button>
              );
            })}
          </nav>
        </div>

        {/* Toast Feedback */}
        <AnimatePresence>
          {toast && (
            <motion.div
              key={toast.msg}
              initial={{ opacity: 0, y: -18, scale: 0.9 }}
              animate={{ opacity: 1, y: 0, scale: 1 }}
              exit={{ opacity: 0, y: -12, scale: 0.92 }}
              transition={{ type: 'spring', stiffness: 460, damping: 30 }}
              className={`fixed top-[max(4.5rem,calc(var(--safe-top)+3.5rem))] left-1/2 z-50 -translate-x-1/2 rounded-full px-4 py-2 text-xs font-semibold shadow-2xl backdrop-blur-xl ${
                toast.error
                  ? 'bg-[#fa2d48] text-white'
                  : 'bg-white text-black'
              }`}
            >
              {toast.msg}
            </motion.div>
          )}
        </AnimatePresence>

        {/* Full-Screen BitChord Now Playing Modal (Player · Lyrics · Queue) */}
        <AnimatePresence>
          {nowPlayingOpen && tvState.nowPlaying && (
            <Suspense fallback={null}>
            <NowPlayingModal
              key="bc-now-playing"
              state={tvState}
              myGuestId={myGuestId}
              lyrics={liveLyrics}
              lyricsLoading={liveLyricsLoading}
              initialMode={nowPlayingMode}
              initialVocalsOpen={nowPlayingVocalsOpen}
              onClose={() => {
                setNowPlayingOpen(false);
                setNowPlayingVocalsOpen(false);
              }}
              onRetryLyrics={() => setLyricsRetryKey((k) => k + 1)}
              onPreviewTrack={handlePreviewTrack}
              onOwnerControl={handleOwnerControl}
              onRemoveOwnQueue={handleRemoveOwnQueue}
            />
            </Suspense>
          )}
        </AnimatePresence>

        {/* BitChord Song Preview Sheet (0:00 synced audio + lyrics + Add/Next only) */}
        <Suspense fallback={null}>
          <SongPreviewSheet
            track={previewTrack}
            limits={previewLimits}
            ownQueueItem={previewOwnQueueItem}
            onRemoveOwn={handleRemoveOwnQueue}
            onClose={() => setPreviewTrack(null)}
            onAdd={(t) => handleEnqueue('add', t)}
            onPlayNext={(t) => handleEnqueue('next', t)}
          />
        </Suspense>

        {/* Rename Modal (accessible anytime from top-right pill) */}
        <GuestNameModal
          open={nameModalOpen}
          currentName={guestName}
          onSave={saveGuestName}
          onClose={() => setNameModalOpen(false)}
        />

        {/* Mandatory Onboarding Gate for new users */}
        <AnimatePresence>
          {needsName && (
            <GuestNameGate
              key="name-gate"
              tvState={tvState}
              onSubmit={saveGuestName}
            />
          )}
        </AnimatePresence>
      </div>
    </MotionConfig>
  );
}
