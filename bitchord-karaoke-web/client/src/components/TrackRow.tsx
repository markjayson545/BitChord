import { AnimatePresence, motion } from 'framer-motion';
import { Check, ListEnd, ListPlus, Mic2, Play, Trash2 } from 'lucide-react';
import type { TrackDto } from '../types';

interface TrackRowProps {
  track: TrackDto;
  allowPlayNext: boolean;
  playNextLocked?: boolean;
  inQueue?: boolean;
  isNowPlaying?: boolean;
  addBlockedReason?: string | null;
  playNextBlockedReason?: string | null;
  busyAction?: 'add' | 'next' | null;
  addedAction?: 'add' | 'next' | null;
  badgeText?: string;
  onPreview: (track: TrackDto) => void;
  onAdd: (track: TrackDto) => void;
  onPlayNext: (track: TrackDto) => void;
  onRemove?: (track: TrackDto) => void;
  readOnly?: boolean;
}

export function TrackRow({
  track,
  allowPlayNext,
  playNextLocked = false,
  inQueue,
  isNowPlaying = false,
  addBlockedReason = null,
  playNextBlockedReason = null,
  busyAction,
  addedAction,
  badgeText,
  onPreview,
  onAdd,
  onPlayNext,
  onRemove,
  readOnly = false,
}: TrackRowProps) {
  const effectivePlayNextBlocked =
    playNextBlockedReason ?? (playNextLocked ? 'Play Next limit reached' : null);
  return (
    <div className="group flex items-center gap-3 rounded-2xl px-2 py-2 transition hover:bg-white/[0.05]">
      <motion.button
        type="button"
        whileTap={{ scale: 0.94 }}
        onClick={() => onPreview(track)}
        className="relative h-13 w-13 shrink-0 overflow-hidden rounded-xl bg-white/10 ring-1 ring-white/10"
        aria-label={`Preview ${track.title}`}
      >
        {track.thumbnailUrl ? (
          <img
            src={track.thumbnailUrl}
            alt=""
            referrerPolicy="no-referrer"
            className="h-full w-full object-cover"
            loading="lazy"
          />
        ) : (
          <div className="flex h-full w-full items-center justify-center text-white/30">
            <Mic2 className="h-5 w-5" />
          </div>
        )}
        <div className="absolute inset-0 flex items-center justify-center bg-black/35 opacity-0 transition group-hover:opacity-100">
          <Play className="h-4 w-4 fill-white text-white" />
        </div>
      </motion.button>

      <button
        type="button"
        onClick={() => onPreview(track)}
        className="min-w-0 flex-1 text-left"
      >
        <div className="flex items-center gap-1.5">
          <span className="truncate text-[15px] font-medium text-white/95">{track.title}</span>
          {track.isExplicit && (
            <span className="inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-[4px] bg-white/15 text-[10px] font-semibold text-white/75">
              E
            </span>
          )}
        </div>
        <div className="mt-0.5 flex items-center gap-1.5 text-[13px] text-white/55">
          <span className="truncate">{track.artist}</span>
          {track.durationText && <span className="shrink-0 text-white/35">· {track.durationText}</span>}
        </div>
        {(track.karaokeReady || inQueue || badgeText) && (
          <div className="mt-1 flex flex-wrap items-center gap-1.5">
            {track.karaokeReady && (
              <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/15 px-2 py-0.5 text-[10px] font-semibold tracking-wide text-emerald-300 ring-1 ring-emerald-400/20">
                <Mic2 className="h-2.5 w-2.5" />
                Karaoke Ready
              </span>
            )}
            {inQueue && (
              <span className="rounded-full bg-[#fa2d48]/18 px-2 py-0.5 text-[10px] font-semibold text-[#ff6b81] ring-1 ring-[#fa2d48]/25">
                In Queue
              </span>
            )}
            {badgeText && (
              <span className="rounded-full bg-white/10 px-2 py-0.5 text-[10px] font-medium text-white/70">
                {badgeText}
              </span>
            )}
          </div>
        )}
      </button>

      {readOnly && onRemove && (
        <motion.button
          type="button"
          whileTap={{ scale: 0.9 }}
          onClick={() => onRemove(track)}
          className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-white/[0.08] text-white/70 ring-1 ring-white/10 transition hover:bg-[#fa2d48]/25 hover:text-[#ff6b81]"
          title="Remove your song"
          aria-label={`Remove ${track.title} from queue`}
        >
          <Trash2 className="h-3.5 w-3.5" />
        </motion.button>
      )}

      {!readOnly && (
        <div className="flex shrink-0 items-center gap-1.5">
          {allowPlayNext && (
            <motion.button
              type="button"
              whileTap={{ scale: 0.9 }}
              disabled={busyAction != null}
              onClick={() => onPlayNext(track)}
              className={`flex h-9 w-9 items-center justify-center rounded-full bg-white/[0.08] text-white/85 ring-1 ring-white/10 transition disabled:opacity-40 ${
                effectivePlayNextBlocked
                  ? 'opacity-35 hover:opacity-55'
                  : 'hover:bg-white/[0.15]'
              }`}
              title={effectivePlayNextBlocked ?? 'Play Next'}
              aria-label={
                effectivePlayNextBlocked
                  ? `${effectivePlayNextBlocked} (${track.title})`
                  : `Play ${track.title} next`
              }
            >
              <AnimatePresence mode="wait" initial={false}>
                {addedAction === 'next' ? (
                  <motion.span
                    key="next-ok"
                    initial={{ scale: 0.5, opacity: 0 }}
                    animate={{ scale: 1, opacity: 1 }}
                    exit={{ scale: 0.5, opacity: 0 }}
                    transition={{ type: 'spring', stiffness: 500, damping: 24 }}
                  >
                    <Check className="h-4 w-4 text-emerald-400" />
                  </motion.span>
                ) : (
                  <motion.span
                    key="next-icon"
                    initial={{ scale: 0.8, opacity: 0 }}
                    animate={{ scale: 1, opacity: 1 }}
                    exit={{ scale: 0.8, opacity: 0 }}
                    transition={{ duration: 0.12 }}
                  >
                    <ListPlus className="h-4 w-4" />
                  </motion.span>
                )}
              </AnimatePresence>
            </motion.button>
          )}
          <motion.button
            type="button"
            whileTap={{ scale: 0.93 }}
            disabled={busyAction != null}
            onClick={() => onAdd(track)}
            className={`flex h-9 items-center gap-1 rounded-full px-3 text-[12px] font-semibold shadow-sm transition disabled:opacity-40 ${
              addedAction === 'add'
                ? 'bg-emerald-500 text-white shadow-emerald-950/50'
                : addBlockedReason
                  ? 'bg-white/10 text-white/55 ring-1 ring-white/12'
                  : 'bg-[#fa2d48] text-white shadow-black/40 hover:bg-[#ff425b]'
            }`}
            title={addBlockedReason ?? 'Add to Queue'}
            aria-label={
              addBlockedReason
                ? `${addBlockedReason} (${track.title})`
                : `Add ${track.title} to queue`
            }
          >
            <AnimatePresence mode="wait" initial={false}>
              {addedAction === 'add' ? (
                <motion.span
                  key="add-ok"
                  initial={{ scale: 0.6, opacity: 0 }}
                  animate={{ scale: 1, opacity: 1 }}
                  exit={{ scale: 0.6, opacity: 0 }}
                  className="inline-flex items-center gap-1"
                >
                  <Check className="h-3.5 w-3.5" />
                  <span>Added</span>
                </motion.span>
              ) : addBlockedReason ? (
                <motion.span
                  key="add-blocked"
                  initial={{ scale: 0.85, opacity: 0 }}
                  animate={{ scale: 1, opacity: 1 }}
                  exit={{ scale: 0.85, opacity: 0 }}
                  className="inline-flex items-center gap-1"
                >
                  <span>{isNowPlaying ? 'Playing' : inQueue ? 'Queued' : 'Queue'}</span>
                </motion.span>
              ) : (
                <motion.span
                  key="add-idle"
                  initial={{ scale: 0.85, opacity: 0 }}
                  animate={{ scale: 1, opacity: 1 }}
                  exit={{ scale: 0.85, opacity: 0 }}
                  className="inline-flex items-center gap-1"
                >
                  <ListEnd className="h-3.5 w-3.5" />
                  <span>Queue</span>
                </motion.span>
              )}
            </AnimatePresence>
          </motion.button>
        </div>
      )}
    </div>
  );
}
