import { useEffect, useMemo, useState } from 'react';
import { AnimatePresence, motion, type PanInfo } from 'framer-motion';
import {
  ChevronDown,
  ListMusic,
  MessageSquareQuote,
  Mic,
  Mic2,
  MicOff,
  Minus,
  Pause,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  SkipForward,
  Tv,
} from 'lucide-react';
import type { OwnerControlAction } from '../api';
import type { LyricsResultDto, QueueItemDto, TrackDto, TvStateSnapshot } from '../types';
import { formatTime } from '../types';
import { useLivePosition } from '../hooks/useTvState';
import { getPlayNextSummary } from '../playLimits';
import { BitChordLyricsView } from './BitChordLyricsView';
import { GuestVocalControl } from './GuestVocalControl';
import { TrackRow } from './TrackRow';

export type NowPlayingModalMode = 'player' | 'lyrics' | 'queue';

interface NowPlayingModalProps {
  state: TvStateSnapshot;
  myGuestId: string;
  lyrics: LyricsResultDto;
  lyricsLoading: boolean;
  initialMode: NowPlayingModalMode;
  initialVocalsOpen?: boolean;
  onClose: () => void;
  onRetryLyrics: () => void;
  onPreviewTrack: (track: TrackDto) => void;
  onOwnerControl: (action: OwnerControlAction) => void;
  onRemoveOwnQueue: (item: QueueItemDto) => void;
}

/**
 * Full-screen BitChord-native Now Playing modal (mirrors NowPlayingScreen.kt).
 * - Swipe down on the header grabber or tap the chevron to dismiss
 * - 3 animated modes: Hero Player (`player`), Full Synced Lyrics (`lyrics`), Up Next (`queue`)
 * - Owners of the currently playing song get Play/Pause, Restart, Skip (NO Previous),
 *   and Vocal Control (when karaoke is available). Other guests remain strictly read-only.
 */
export function NowPlayingModal({
  state,
  myGuestId,
  lyrics,
  lyricsLoading,
  initialMode,
  initialVocalsOpen = false,
  onClose,
  onRetryLyrics,
  onPreviewTrack,
  onOwnerControl,
  onRemoveOwnQueue,
}: NowPlayingModalProps) {
  const [mode, setMode] = useState<NowPlayingModalMode>(initialMode);
  const [fontScale, setFontScale] = useState(1);
  const [vocalsOpen, setVocalsOpen] = useState(Boolean(initialVocalsOpen && initialMode === 'lyrics'));
  const pos = useLivePosition(state, true);

  const track = state.nowPlaying;
  const isMySong = Boolean(track && state.nowPlayingOwnerId && state.nowPlayingOwnerId === myGuestId);
  const canControlVocals = isMySong && (state.karaokeAvailable || state.karaokeActive);
  const pct = state.durationMs > 0 ? Math.min(100, (pos / state.durationMs) * 100) : 0;

  useEffect(() => {
    if (!canControlVocals || mode !== 'lyrics') {
      setVocalsOpen(false);
    }
  }, [canControlVocals, mode]);

  const isSynced = lyrics.syncType === 'syllable' || lyrics.syncType === 'line';
  const currentLyricText = useMemo(() => {
    if (!isSynced || lyrics.lines.length === 0) return null;
    let activeIdx = -1;
    for (let i = 0; i < lyrics.lines.length; i++) {
      if (lyrics.lines[i].timeMs <= pos + 120) activeIdx = i;
      else break;
    }
    if (activeIdx < 0) return lyrics.lines[0]?.text ?? null;
    return lyrics.lines[activeIdx]?.text ?? null;
  }, [isSynced, lyrics.lines, pos]);

  const upcoming: QueueItemDto[] = useMemo(
    () => state.queue.filter((item) => !item.isCurrent && item.index > state.currentIndex),
    [state.queue, state.currentIndex],
  );
  const userQueue = useMemo(() => upcoming.filter((i) => i.tier === 'USER_QUEUE'), [upcoming]);
  const continuePlaying = useMemo(() => upcoming.filter((i) => i.tier !== 'USER_QUEUE'), [upcoming]);
  const playNextSummary = useMemo(() => getPlayNextSummary(state, myGuestId), [state, myGuestId]);

  const handleDragEnd = (_: unknown, info: PanInfo) => {
    if (info.offset.y > 110 || info.velocity.y > 500) {
      onClose();
    }
  };

  return (
    <motion.div
      key="bc-now-playing-modal"
      initial={{ y: '100%' }}
      animate={{ y: 0 }}
      exit={{ y: '100%' }}
      transition={{ type: 'spring', stiffness: 320, damping: 34, mass: 0.9 }}
      className="fixed inset-0 z-50 flex flex-col overflow-hidden bg-black"
    >
      {/* Multi-layer BitChord Artwork Mesh Backdrop */}
      <AnimatePresence mode="wait">
        {track?.thumbnailUrl && (
          <motion.div
            key={track.thumbnailUrl}
            initial={{ opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={{ opacity: 0 }}
            transition={{ duration: 0.8, ease: [0.41, 0, 0.12, 0.99] }}
            className="pointer-events-none absolute inset-0 overflow-hidden"
          >
            <img
              src={track.thumbnailUrl}
              alt=""
              referrerPolicy="no-referrer"
              className="animate-ambient-float h-full w-full object-cover opacity-48 blur-[80px] saturate-[1.8]"
            />
            <img
              src={track.thumbnailUrl}
              alt=""
              referrerPolicy="no-referrer"
              className="animate-ambient-alt absolute inset-0 h-full w-full object-cover opacity-26 blur-[110px] saturate-200 mix-blend-screen"
            />
            <div className="absolute inset-0 bg-gradient-to-b from-black/40 via-black/45 to-black/88" />
          </motion.div>
        )}
      </AnimatePresence>

      {/* Draggable Top Chrome & Grabber */}
      <motion.div
        drag="y"
        dragConstraints={{ top: 0, bottom: 260 }}
        dragElastic={{ top: 0, bottom: 0.35 }}
        dragSnapToOrigin
        onDragEnd={handleDragEnd}
        className="relative z-20 shrink-0 touch-none pt-[max(0.6rem,var(--safe-top))] pb-2"
      >
        <div className="mx-auto mb-2.5 h-1.5 w-10 rounded-full bg-white/32" />
        <div className="mx-auto flex w-full max-w-xl items-center justify-between px-5">
          <motion.button
            type="button"
            whileTap={{ scale: 0.88 }}
            onClick={onClose}
            className="flex h-9 w-9 items-center justify-center rounded-full bg-white/12 text-white backdrop-blur-md"
            aria-label="Close now playing"
          >
            <ChevronDown className="h-5 w-5" />
          </motion.button>

          <div className="inline-flex items-center gap-1.5 rounded-full bg-black/30 px-3 py-1.5 text-[11px] font-semibold text-white/85 ring-1 ring-white/12 backdrop-blur-md">
            <span className="relative inline-flex h-2 w-2 items-center justify-center">
              {state.connected && (
                <span className="animate-live-pulse absolute inline-flex h-full w-full rounded-full bg-emerald-400" />
              )}
              <span
                className={`relative inline-block h-1.5 w-1.5 rounded-full ${
                  state.connected ? 'bg-emerald-400' : 'bg-amber-400'
                }`}
              />
            </span>
            <span className="max-w-[140px] truncate">
              {state.connected ? state.deviceName : 'Not Connected'}
            </span>
            {state.karaokeActive && (
              <span className="rounded-full bg-emerald-500/25 px-1.5 py-[1px] text-[9px] font-bold uppercase tracking-wider text-emerald-300">
                Karaoke
              </span>
            )}
          </div>

          <div className="flex w-9 items-center justify-end gap-1">
            {mode === 'lyrics' && (
              <div className="flex items-center gap-1">
                <button
                  type="button"
                  onClick={() => setFontScale((s) => Math.max(0.8, Number((s - 0.1).toFixed(2))))}
                  className="flex h-8 w-8 items-center justify-center rounded-full bg-white/12 text-white/85 active:scale-90"
                  aria-label="Smaller lyrics"
                >
                  <Minus className="h-3.5 w-3.5" />
                </button>
                <button
                  type="button"
                  onClick={() => setFontScale((s) => Math.min(1.35, Number((s + 0.1).toFixed(2))))}
                  className="flex h-8 w-8 items-center justify-center rounded-full bg-white/12 text-white/85 active:scale-90"
                  aria-label="Larger lyrics"
                >
                  <Plus className="h-3.5 w-3.5" />
                </button>
              </div>
            )}
          </div>
        </div>
      </motion.div>

      {/* Main Content Area — 3 Seamless Modes */}
      <div className="relative z-10 mx-auto flex min-h-0 w-full max-w-xl flex-1 flex-col overflow-hidden">
        <AnimatePresence mode="wait">
          {mode === 'player' && (
            <motion.div
              key="mode-player"
              initial={{ opacity: 0, scale: 0.96, y: 12 }}
              animate={{ opacity: 1, scale: 1, y: 0 }}
              exit={{ opacity: 0, scale: 0.96, y: -12 }}
              transition={{ duration: 0.26, ease: [0.41, 0, 0.12, 0.99] }}
              className={`flex min-h-0 flex-1 flex-col justify-between overflow-y-auto no-scrollbar ${
                canControlVocals ? 'px-6 pt-1 pb-2' : 'px-7 pt-2 pb-4'
              }`}
            >
              {/* Hero Square Artwork */}
              <div
                className={`flex min-h-0 flex-1 items-center justify-center ${
                  canControlVocals ? 'py-2' : 'py-4'
                }`}
              >
                <AnimatePresence mode="wait">
                  <motion.div
                    key={track?.videoId ?? 'empty'}
                    initial={{ opacity: 0, scale: state.playing ? 0.92 : 0.88 }}
                    animate={{ opacity: 1, scale: state.playing ? 1 : 0.92 }}
                    exit={{ opacity: 0, scale: 0.9 }}
                    transition={{ type: 'spring', stiffness: 280, damping: 28 }}
                    className={`aspect-square h-full w-auto overflow-hidden rounded-[20px] bg-[#1c1c1e] shadow-[0_32px_70px_rgba(0,0,0,0.68)] ring-1 ring-white/14 ${
                      canControlVocals
                        ? 'max-h-[min(220px,28dvh)] max-w-[min(220px,62vw)]'
                        : isMySong
                          ? 'max-h-[min(270px,35dvh)] max-w-[min(270px,76vw)]'
                          : 'max-h-[min(330px,42dvh)] max-w-[min(330px,84vw)]'
                    }`}
                  >
                    {track?.thumbnailUrl ? (
                      <img
                        src={track.thumbnailUrl}
                        alt=""
                        referrerPolicy="no-referrer"
                        className="h-full w-full object-cover"
                      />
                    ) : (
                      <div className="flex h-full w-full items-center justify-center text-white/25">
                        <Mic2 className="h-20 w-20" />
                      </div>
                    )}
                  </motion.div>
                </AnimatePresence>
              </div>

              {/* Song Info + Live Single-Line Lyric Strip + Read-Only ThinSlider */}
              <div className={`shrink-0 ${canControlVocals ? 'space-y-2.5 pb-1' : 'space-y-4 pb-2'}`}>
                <div>
                  <div className="flex items-center gap-2">
                    <h2 className="truncate text-[23px] leading-tight font-extrabold tracking-[-0.025em] text-white">
                      {track?.title ?? 'Nothing Playing'}
                    </h2>
                    {track?.isExplicit && (
                      <span className="inline-flex h-4.5 w-4.5 shrink-0 items-center justify-center rounded-[4px] bg-white/20 text-[10px] font-bold text-white/85">
                        E
                      </span>
                    )}
                  </div>
                  <p className="mt-0.5 truncate text-[17px] font-medium text-white/65">
                    {track?.artist ?? (state.connected ? 'Add a song from Discover or Search' : 'Waiting for TV')}
                  </p>
                </div>

                {/* BitChord CurrentLyricStrip directly above the scrubber */}
                <button
                  type="button"
                  onClick={() => setMode('lyrics')}
                  className="flex min-h-[28px] w-full items-center text-left transition active:opacity-75"
                >
                  <AnimatePresence mode="wait">
                    <motion.span
                      key={currentLyricText ?? (lyricsLoading ? 'loading' : 'none')}
                      initial={{ opacity: 0, y: 6 }}
                      animate={{ opacity: 1, y: 0 }}
                      exit={{ opacity: 0, y: -6 }}
                      transition={{ duration: 0.22 }}
                      className={`line-clamp-1 text-[15px] font-semibold tracking-[-0.01em] ${
                        currentLyricText ? 'text-white/92' : 'text-white/45'
                      }`}
                    >
                      {currentLyricText
                        ? currentLyricText
                        : lyricsLoading
                          ? 'Loading lyrics…'
                          : track
                            ? 'Tap for lyrics'
                            : ''}
                    </motion.span>
                  </AnimatePresence>
                </button>

                {/* Read-only ThinSlider */}
                <div>
                  <div className="h-[5px] w-full overflow-hidden rounded-full bg-white/22">
                    <div
                      className="h-full rounded-full bg-white transition-[width] duration-150"
                      style={{ width: `${pct}%` }}
                    />
                  </div>
                  <div className="mt-2 flex items-center justify-between text-[11px] font-semibold tabular-nums text-white/55">
                    <span>{formatTime(pos)}</span>
                    <span className="inline-flex items-center gap-1.5 text-white/45">
                      {isMySong ? (
                        <span className="rounded-full bg-[#fa2d48]/22 px-2 py-0.5 text-[10px] font-bold uppercase tracking-wider text-[#ff6b81] ring-1 ring-[#fa2d48]/40">
                          Your Turn
                        </span>
                      ) : (
                        <>
                          <Tv className="h-3 w-3" />
                          {state.nowPlayingAddedBy
                            ? `Added by ${state.nowPlayingAddedBy}`
                            : state.playing
                              ? 'Playing on TV'
                              : 'Paused on TV'}
                        </>
                      )}
                    </span>
                    <span>
                      {state.durationMs > 0
                        ? `-${formatTime(Math.max(0, state.durationMs - pos))}`
                        : '--:--'}
                    </span>
                  </div>
                </div>

                {/* Owner-only controls (NO Previous button!) */}
                {isMySong && (
                  <div className={canControlVocals ? 'space-y-2.5 pt-0.5' : 'space-y-3 pt-1'}>
                    <div
                      className={`flex items-center justify-center ${
                        canControlVocals ? 'gap-6' : 'gap-7'
                      }`}
                    >
                      <motion.button
                        type="button"
                        whileTap={{ scale: 0.88 }}
                        onClick={() => onOwnerControl({ action: 'restart' })}
                        className={`flex items-center justify-center rounded-full bg-white/12 text-white/90 backdrop-blur-md ring-1 ring-white/12 transition hover:bg-white/18 ${
                          canControlVocals ? 'h-11 w-11' : 'h-12 w-12'
                        }`}
                        aria-label="Restart song"
                        title="Restart"
                      >
                        <RotateCcw className="h-5 w-5" />
                      </motion.button>
                      <motion.button
                        type="button"
                        whileTap={{ scale: 0.92 }}
                        onClick={() => onOwnerControl({ action: 'play_pause' })}
                        className={`flex items-center justify-center rounded-full bg-white text-black shadow-2xl shadow-black/50 ${
                          canControlVocals ? 'h-14 w-14' : 'h-16 w-16'
                        }`}
                        aria-label={state.playing ? 'Pause' : 'Play'}
                      >
                        {state.playing ? (
                          <Pause className={canControlVocals ? 'h-6 w-6 fill-black' : 'h-7 w-7 fill-black'} />
                        ) : (
                          <Play
                            className={
                              canControlVocals
                                ? 'h-6 w-6 translate-x-[1.5px] fill-black'
                                : 'h-7 w-7 translate-x-[1.5px] fill-black'
                            }
                          />
                        )}
                      </motion.button>
                      <motion.button
                        type="button"
                        whileTap={{ scale: 0.88 }}
                        onClick={() => onOwnerControl({ action: 'skip' })}
                        className={`flex items-center justify-center rounded-full bg-white/12 text-white/90 backdrop-blur-md ring-1 ring-white/12 transition hover:bg-white/18 ${
                          canControlVocals ? 'h-11 w-11' : 'h-12 w-12'
                        }`}
                        aria-label="Skip song"
                        title="Skip"
                      >
                        <SkipForward className="h-5 w-5 fill-white/90" />
                      </motion.button>
                    </div>

                    {canControlVocals && (
                      <GuestVocalControl
                        compact
                        karaokeActive={state.karaokeActive}
                        karaokeStatus={state.karaokeStatus}
                        karaokeProgress={state.karaokeProgress}
                        vocalLevel={state.vocalLevel}
                        onToggleKaraoke={(enabled) =>
                          onOwnerControl({ action: 'karaoke_toggle', enabled })
                        }
                        onChangeVocalLevel={(level) =>
                          onOwnerControl({ action: 'vocal_level', level })
                        }
                      />
                    )}
                  </div>
                )}
              </div>
            </motion.div>
          )}

          {mode === 'lyrics' && (
            <motion.div
              key="mode-lyrics"
              initial={{ opacity: 0, y: 16 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: 12 }}
              transition={{ duration: 0.24, ease: [0.41, 0, 0.12, 0.99] }}
              className="flex min-h-0 flex-1 flex-col"
            >
              {/* Compact Tappable Mini Track Header (tap returns to Hero Player) */}
              <button
                type="button"
                onClick={() => setMode('player')}
                className="mx-5 mt-1 mb-1 flex items-center gap-3 rounded-2xl p-1.5 text-left transition hover:bg-white/[0.06] active:scale-[0.99]"
              >
                {track?.thumbnailUrl ? (
                  <img
                    src={track.thumbnailUrl}
                    alt=""
                    referrerPolicy="no-referrer"
                    className="h-12 w-12 shrink-0 rounded-[10px] object-cover shadow-lg ring-1 ring-white/14"
                  />
                ) : (
                  <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-[10px] bg-white/10">
                    <Mic2 className="h-5 w-5 text-white/45" />
                  </div>
                )}
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[16px] font-bold tracking-[-0.015em] text-white">
                    {track?.title ?? 'Nothing Playing'}
                  </div>
                  <div className="flex items-center gap-2 text-[13px] text-white/65">
                    <span className="truncate">{track?.artist ?? state.deviceName}</span>
                    {lyrics.syncType === 'syllable' && (
                      <span className="shrink-0 rounded-full bg-white/15 px-2 py-0.5 text-[10px] font-semibold text-white/90">
                        Sing-Along
                      </span>
                    )}
                    {lyrics.syncType === 'line' && (
                      <span className="shrink-0 rounded-full bg-white/15 px-2 py-0.5 text-[10px] font-semibold text-white/85">
                        Synced
                      </span>
                    )}
                  </div>
                </div>
              </button>

              {/* Full BitChord Synced Lyrics */}
              <div className="relative flex min-h-0 flex-1 flex-col">
                <BitChordLyricsView
                  lyrics={lyrics}
                  loading={lyricsLoading}
                  positionMs={pos}
                  isPlaying={state.playing}
                  syncActive={true}
                  variant="stage"
                  fontScale={fontScale}
                />
                {!lyricsLoading && lyrics.lines.length === 0 && track && (
                  <div className="absolute right-0 bottom-8 left-0 flex justify-center">
                    <motion.button
                      type="button"
                      whileTap={{ scale: 0.94 }}
                      onClick={onRetryLyrics}
                      className="bc-glass-pill inline-flex items-center gap-1.5 rounded-full px-4 py-2 text-xs font-semibold text-white"
                    >
                      <RefreshCw className="h-3.5 w-3.5" />
                      Try Again
                    </motion.button>
                  </div>
                )}
              </div>

              {/* Compact Read-Only Progress Bar */}
              <div className="px-6 pt-1 pb-2">
                <div className="h-[4px] w-full overflow-hidden rounded-full bg-white/20">
                  <div
                    className="h-full rounded-full bg-white transition-[width] duration-150"
                    style={{ width: `${pct}%` }}
                  />
                </div>
                <div className="mt-1.5 flex items-center justify-between text-[11px] font-semibold tabular-nums text-white/50">
                  <span>{formatTime(pos)}</span>
                  <span>
                    {state.durationMs > 0
                      ? `-${formatTime(Math.max(0, state.durationMs - pos))}`
                      : '--:--'}
                  </span>
                </div>
              </div>
            </motion.div>
          )}

          {mode === 'queue' && (
            <motion.div
              key="mode-queue"
              initial={{ opacity: 0, y: 16 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: 12 }}
              transition={{ duration: 0.24, ease: [0.41, 0, 0.12, 0.99] }}
              className="flex min-h-0 flex-1 flex-col"
            >
              <button
                type="button"
                onClick={() => setMode('player')}
                className="mx-5 mt-1 mb-2 flex items-center gap-3 rounded-2xl p-1.5 text-left transition hover:bg-white/[0.06] active:scale-[0.99]"
              >
                {track?.thumbnailUrl ? (
                  <img
                    src={track.thumbnailUrl}
                    alt=""
                    referrerPolicy="no-referrer"
                    className="h-12 w-12 shrink-0 rounded-[10px] object-cover shadow-lg ring-1 ring-white/14"
                  />
                ) : (
                  <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-[10px] bg-white/10">
                    <Mic2 className="h-5 w-5 text-white/45" />
                  </div>
                )}
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[16px] font-bold tracking-[-0.015em] text-white">
                    {track?.title ?? 'Nothing Playing'}
                  </div>
                  <div className="truncate text-[13px] text-white/65">
                    {track?.artist ?? state.deviceName}
                  </div>
                </div>
              </button>

              <div className="flex-1 overflow-y-auto px-3 pb-4 no-scrollbar">
                {playNextSummary.allowPlayNext &&
                  (playNextSummary.used > 0 || playNextSummary.limit > 1) && (
                    <div className="mb-3 px-1">
                      <div
                        className={`flex items-center justify-between gap-2 rounded-2xl px-3.5 py-2 text-xs ring-1 ${
                          playNextSummary.locked
                            ? 'bg-[#fa2d48]/14 text-[#ff9aa8] ring-[#fa2d48]/30'
                            : 'bg-white/[0.06] text-white/75 ring-white/10'
                        }`}
                      >
                        <span className="font-semibold">
                          Play Next: {playNextSummary.used}/{playNextSummary.limit} used
                        </span>
                        <span className="text-[11px] opacity-85">
                          {playNextSummary.locked
                            ? playNextSummary.limit <= 1
                              ? 'Wait for yours to finish'
                              : 'All must finish to reset'
                            : `${playNextSummary.remaining} left`}
                        </span>
                      </div>
                    </div>
                  )}
                {userQueue.length > 0 && (
                  <div className="mb-5 space-y-1">
                    <div className="px-2 pb-1">
                      <h3 className="text-[15px] font-bold text-white">Up Next</h3>
                    </div>
                    {userQueue.map((item) => {
                      const isMine = Boolean(item.ownerId && item.ownerId === myGuestId);
                      return (
                        <TrackRow
                          key={`npu-${item.index}-${item.videoId}`}
                          track={item}
                          allowPlayNext={false}
                          readOnly
                          badgeText={
                            isMine
                              ? item.isPlayNext
                                ? 'Play Next · You'
                                : 'Added by You'
                              : item.addedBy
                                ? item.isPlayNext
                                  ? `Play Next · ${item.addedBy}`
                                  : `Added by ${item.addedBy}`
                                : item.isPlayNext
                                  ? 'Play Next'
                                  : 'Requested'
                          }
                          onPreview={onPreviewTrack}
                          onAdd={() => {}}
                          onPlayNext={() => {}}
                          onRemove={isMine ? () => onRemoveOwnQueue(item) : undefined}
                        />
                      );
                    })}
                  </div>
                )}
                <div className="space-y-1">
                  <div className="px-2 pb-1">
                    <h3 className="text-[15px] font-bold text-white">Playing Next</h3>
                    <p className="text-[12px] text-white/45">
                      {upcoming.length === 0
                        ? 'Queue is empty — add songs from Discover or Search!'
                        : 'Plays automatically after requests'}
                    </p>
                  </div>
                  {continuePlaying.map((item) => (
                    <TrackRow
                      key={`npc-${item.index}-${item.videoId}`}
                      track={item}
                      allowPlayNext={false}
                      readOnly
                      onPreview={onPreviewTrack}
                      onAdd={() => {}}
                      onPlayNext={() => {}}
                    />
                  ))}
                </div>
              </div>
            </motion.div>
          )}
        </AnimatePresence>
      </div>

      {/* Floating Vocal Control Popover in Lyrics Mode (Owner Only) */}
      <AnimatePresence>
        {mode === 'lyrics' && vocalsOpen && canControlVocals && (
          <motion.div
            key="bc-lyrics-vocal-popover"
            initial={{ opacity: 0, y: 18, scale: 0.96 }}
            animate={{ opacity: 1, y: 0, scale: 1 }}
            exit={{ opacity: 0, y: 14, scale: 0.96 }}
            transition={{ type: 'spring', stiffness: 420, damping: 32 }}
            className="relative z-30 mx-auto w-full max-w-xl shrink-0 px-4 pb-2"
          >
            <GuestVocalControl
              compact
              karaokeActive={state.karaokeActive}
              karaokeStatus={state.karaokeStatus}
              karaokeProgress={state.karaokeProgress}
              vocalLevel={state.vocalLevel}
              onClose={() => setVocalsOpen(false)}
              onToggleKaraoke={(enabled) =>
                onOwnerControl({ action: 'karaoke_toggle', enabled })
              }
              onChangeVocalLevel={(level) =>
                onOwnerControl({ action: 'vocal_level', level })
              }
            />
          </motion.div>
        )}
      </AnimatePresence>

      {/* Bottom BitChord Mode Dock (Lyrics Quote · Status · Up Next) */}
      <div className="relative z-20 mx-auto flex w-full max-w-xl items-center justify-around px-8 pt-2 pb-[max(1.25rem,var(--safe-bottom))]">
        <motion.button
          type="button"
          whileTap={{ scale: 0.9 }}
          onClick={() => setMode((m) => (m === 'lyrics' ? 'player' : 'lyrics'))}
          className={`flex h-11 w-11 items-center justify-center rounded-full transition ${
            mode === 'lyrics'
              ? 'bg-white text-black shadow-lg'
              : 'bg-white/12 text-white/85 hover:bg-white/18'
          }`}
          aria-label="Toggle lyrics"
        >
          <MessageSquareQuote className="h-5 w-5" />
        </motion.button>

        {isMySong && mode === 'lyrics' ? (
          <div className="flex items-center gap-2">
            {canControlVocals && (
              <motion.button
                type="button"
                whileTap={{ scale: 0.92 }}
                onClick={() => setVocalsOpen((open) => !open)}
                className={`flex h-10 items-center gap-1.5 rounded-full px-3 text-[11px] font-bold transition ${
                  vocalsOpen || state.karaokeActive
                    ? 'bg-[#fa2d48]/24 text-white ring-1 ring-[#fa2d48]/60'
                    : 'bg-white/12 text-white/85 hover:bg-white/18'
                }`}
                aria-label="Open vocal controls"
                aria-expanded={vocalsOpen}
              >
                {state.karaokeActive && state.vocalLevel <= 0.01 ? (
                  <MicOff className="h-4 w-4 text-[#ff6b81]" />
                ) : (
                  <Mic className="h-4 w-4 text-[#ff6b81]" />
                )}
                <span className="tabular-nums">
                  {state.karaokeStatus === 'preparing'
                    ? 'Prep…'
                    : state.karaokeActive
                      ? `${Math.round(state.vocalLevel * 100)}%`
                      : 'Vocals'}
                </span>
              </motion.button>
            )}
            <motion.button
              type="button"
              whileTap={{ scale: 0.9 }}
              onClick={() => onOwnerControl({ action: 'play_pause' })}
              className="flex h-10 w-10 items-center justify-center rounded-full bg-white text-black shadow-lg"
              aria-label={state.playing ? 'Pause' : 'Play'}
            >
              {state.playing ? (
                <Pause className="h-4.5 w-4.5 fill-black" />
              ) : (
                <Play className="h-4.5 w-4.5 translate-x-[1px] fill-black" />
              )}
            </motion.button>
            <motion.button
              type="button"
              whileTap={{ scale: 0.9 }}
              onClick={() => onOwnerControl({ action: 'skip' })}
              className="flex h-9 w-9 items-center justify-center rounded-full bg-white/14 text-white"
              aria-label="Skip song"
            >
              <SkipForward className="h-4 w-4 fill-white" />
            </motion.button>
          </div>
        ) : (
          <div className="text-[11px] font-semibold tracking-wide text-white/50">
            {isMySong
              ? 'Your Turn'
              : state.karaokeActive
                ? 'Karaoke Mode'
                : 'Listening Only'}
          </div>
        )}

        <motion.button
          type="button"
          whileTap={{ scale: 0.9 }}
          onClick={() => setMode((m) => (m === 'queue' ? 'player' : 'queue'))}
          className={`relative flex h-11 w-11 items-center justify-center rounded-full transition ${
            mode === 'queue'
              ? 'bg-white text-black shadow-lg'
              : 'bg-white/12 text-white/85 hover:bg-white/18'
          }`}
          aria-label="Toggle queue"
        >
          <ListMusic className="h-5 w-5" />
          {upcoming.length > 0 && mode !== 'queue' && (
            <span className="absolute -top-0.5 -right-0.5 flex h-4 min-w-[16px] items-center justify-center rounded-full bg-[#fa2d48] px-1 text-[9px] font-bold text-white">
              {upcoming.length > 9 ? '9+' : upcoming.length}
            </span>
          )}
        </motion.button>
      </div>
    </motion.div>
  );
}
