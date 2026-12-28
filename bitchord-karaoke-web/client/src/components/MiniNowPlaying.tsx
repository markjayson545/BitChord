import { AnimatePresence, motion } from 'framer-motion';
import { MessageSquareQuote, Mic, Mic2, MicOff } from 'lucide-react';
import type { TvStateSnapshot } from '../types';
import { sizedThumb } from '../thumb';
import { useLivePosition } from '../hooks/useTvState';

interface MiniNowPlayingProps {
  state: TvStateSnapshot;
  myGuestId: string;
  onOpenPlayer: () => void;
  onOpenLyrics: () => void;
  onOpenVocals: () => void;
}

/**
 * Floating 56px full-pill Mini Player matching BitChord's MiniPlayer.kt & GlassNavBar.kt.
 * Read-only for non-owners; highlights "Your Turn" + quick Vocal button when the guest's song plays.
 */
export function MiniNowPlaying({
  state,
  myGuestId,
  onOpenPlayer,
  onOpenLyrics,
  onOpenVocals,
}: MiniNowPlayingProps) {
  const pos = useLivePosition(state, Boolean(state.nowPlaying));
  const pct = state.durationMs > 0 ? Math.min(100, (pos / state.durationMs) * 100) : 0;
  const isMySong = Boolean(
    state.nowPlaying && state.nowPlayingOwnerId && state.nowPlayingOwnerId === myGuestId,
  );
  const canControlVocals = isMySong && (state.karaokeAvailable || state.karaokeActive);

  return (
    <AnimatePresence>
      {state.nowPlaying && (
        <motion.div
          key="bc-mini-player"
          initial={{ opacity: 0, y: 20, scale: 0.94 }}
          animate={{ opacity: 1, y: 0, scale: 1 }}
          exit={{ opacity: 0, y: 18, scale: 0.94 }}
          transition={{ type: 'spring', stiffness: 400, damping: 32 }}
          className={`bc-glass-bar relative mx-3 mb-2.5 flex h-[56px] w-[calc(100%-1.5rem)] max-w-2xl items-center gap-3 overflow-hidden rounded-full px-3 ${
            isMySong ? 'ring-1 ring-[#fa2d48]/45' : ''
          }`}
        >
          {/* Main tappable pill area -> opens full-screen NowPlayingModal */}
          <motion.button
            type="button"
            whileTap={{ scale: 0.985 }}
            onClick={onOpenPlayer}
            className="flex min-w-0 flex-1 items-center gap-3 text-left"
          >
            <div className="h-[40px] w-[40px] shrink-0 overflow-hidden rounded-[8px] bg-[#1c1c1e] ring-1 ring-white/14 shadow-md">
              <AnimatePresence mode="wait">
                {state.nowPlaying.thumbnailUrl ? (
                  <motion.img
                    key={state.nowPlaying.thumbnailUrl}
                    src={sizedThumb(state.nowPlaying.thumbnailUrl, 96)}
                    alt=""
                    decoding="async"
                    referrerPolicy="no-referrer"
                    initial={{ opacity: 0, scale: 0.88 }}
                    animate={{ opacity: 1, scale: 1 }}
                    exit={{ opacity: 0, scale: 1.05 }}
                    transition={{ duration: 0.28, ease: [0.41, 0, 0.12, 0.99] }}
                    className="h-full w-full object-cover"
                  />
                ) : (
                  <div className="flex h-full w-full items-center justify-center text-white/35">
                    <Mic2 className="h-4.5 w-4.5" />
                  </div>
                )}
              </AnimatePresence>
            </div>
            <div className="min-w-0 flex-1">
              <AnimatePresence mode="wait">
                <motion.div
                  key={state.nowPlaying.videoId}
                  initial={{ opacity: 0, y: 4 }}
                  animate={{ opacity: 1, y: 0 }}
                  exit={{ opacity: 0, y: -4 }}
                  transition={{ duration: 0.2 }}
                >
                  <div className="truncate text-[14px] leading-tight font-semibold tracking-[-0.01em] text-white">
                    {state.nowPlaying.title}
                  </div>
                  <div className="mt-0.5 flex items-center gap-1.5 text-[12px] leading-tight text-[#8e8e93]">
                    <span className="truncate">{state.nowPlaying.artist}</span>
                    {isMySong ? (
                      <span className="shrink-0 rounded-full bg-[#fa2d48]/24 px-1.5 py-[1px] text-[9px] font-bold uppercase tracking-wider text-[#ff6b81]">
                        Your Turn
                      </span>
                    ) : (
                      state.karaokeActive && (
                        <span className="shrink-0 rounded-full bg-emerald-500/20 px-1.5 py-[1px] text-[9px] font-bold uppercase tracking-wider text-emerald-300">
                          Karaoke
                        </span>
                      )
                    )}
                  </div>
                </motion.div>
              </AnimatePresence>
            </div>
          </motion.button>

          {/* Animated equalizer + owner vocal shortcut + quick lyrics button */}
          <div className="flex shrink-0 items-center gap-1.5">
            {state.playing && (
              <div className="mr-0.5 flex h-3.5 items-end gap-[2px]" aria-hidden="true">
                <span className="animate-eq-1 h-3.5 w-[2.5px] origin-bottom rounded-full bg-[#fa2d48]" />
                <span className="animate-eq-2 h-3.5 w-[2.5px] origin-bottom rounded-full bg-[#fa2d48]" />
                <span className="animate-eq-3 h-3.5 w-[2.5px] origin-bottom rounded-full bg-[#fa2d48]" />
              </div>
            )}
            {canControlVocals && (
              <motion.button
                type="button"
                whileTap={{ scale: 0.88 }}
                onClick={onOpenVocals}
                className={`flex h-9 w-9 items-center justify-center rounded-full transition ${
                  state.karaokeActive
                    ? 'bg-[#fa2d48]/24 text-[#ff6b81] ring-1 ring-[#fa2d48]/50'
                    : 'bg-white/10 text-white/90 hover:bg-white/16'
                }`}
                aria-label="Open vocal controls"
              >
                {state.karaokeActive && state.vocalLevel <= 0.01 ? (
                  <MicOff className="h-4 w-4" />
                ) : (
                  <Mic className="h-4 w-4" />
                )}
              </motion.button>
            )}
            <motion.button
              type="button"
              whileTap={{ scale: 0.88 }}
              onClick={onOpenLyrics}
              className="flex h-9 w-9 items-center justify-center rounded-full bg-white/10 text-white/90 transition hover:bg-white/16"
              aria-label="Open live lyrics"
            >
              <MessageSquareQuote className="h-4 w-4" />
            </motion.button>
          </div>

          {/* Subtle progress hairline along bottom inner curve */}
          <div className="pointer-events-none absolute right-6 bottom-0 left-6 h-[2px] overflow-hidden rounded-full bg-white/10">
            <div
              className="h-full rounded-full bg-white/85 transition-[width] duration-150"
              style={{ width: `${pct}%` }}
            />
          </div>
        </motion.div>
      )}
    </AnimatePresence>
  );
}
