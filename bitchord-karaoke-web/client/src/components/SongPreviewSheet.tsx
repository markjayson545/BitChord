import { useCallback, useEffect, useRef, useState, type MouseEvent } from 'react';
import { AnimatePresence, motion, type PanInfo } from 'framer-motion';
import { Check, ListEnd, ListPlus, Loader2, Mic2, Pause, Play, Trash2, Volume2, X } from 'lucide-react';
import { fetchPreview } from '../api';
import { sizedThumb } from '../thumb';
import type { TrackLimitState } from '../playLimits';
import type { AudioPreviewDto, LyricsResultDto, QueueItemDto, TrackDto } from '../types';
import { BitChordLyricsView } from './BitChordLyricsView';

interface SongPreviewSheetProps {
  track: TrackDto | null;
  limits: TrackLimitState;
  ownQueueItem?: QueueItemDto | null;
  onRemoveOwn?: (item: QueueItemDto) => void;
  onClose: () => void;
  onAdd: (track: TrackDto) => Promise<boolean>;
  onPlayNext: (track: TrackDto) => Promise<boolean>;
}

function formatSec(sec: number): string {
  const safe = Math.max(0, Math.floor(sec));
  const m = Math.floor(safe / 60);
  const s = safe % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

/**
 * Apple Music / BitChord-styled song preview sheet:
 * - Plays the full track starting at 0:00 on the guest's phone (never interrupts TV)
 * - Live 60fps word-by-word synced lyrics rendered with BitChordLyricsView
 * - Tap any synced lyric line to jump straight to that moment in the preview
 * - Strict karaoke-machine actions: Add to Queue / Play Next only
 */
export function SongPreviewSheet({
  track,
  limits,
  ownQueueItem = null,
  onRemoveOwn,
  onClose,
  onAdd,
  onPlayNext,
}: SongPreviewSheetProps) {
  const [loading, setLoading] = useState(false);
  const [preview, setPreview] = useState<AudioPreviewDto | null>(null);
  const [lyrics, setLyrics] = useState<LyricsResultDto>({ syncType: 'none', lines: [] });
  const [isPlayingPreview, setIsPlayingPreview] = useState(false);
  const [isBuffering, setIsBuffering] = useState(false);
  const [audioError, setAudioError] = useState<string | null>(null);
  const [positionMs, setPositionMs] = useState(0);
  const [durationSec, setDurationSec] = useState(30);
  const [busy, setBusy] = useState<'add' | 'next' | null>(null);
  const [done, setDone] = useState<'add' | 'next' | null>(null);
  const audioRef = useRef<HTMLAudioElement | null>(null);

  useEffect(() => {
    if (!track) {
      audioRef.current?.pause();
      setIsPlayingPreview(false);
      setIsBuffering(false);
      setAudioError(null);
      setPositionMs(0);
      return;
    }
    let active = true;
    const controller = new AbortController();
    setLoading(true);
    setPreview(null);
    setLyrics({ syncType: 'none', lines: [] });
    setIsPlayingPreview(false);
    setIsBuffering(false);
    setAudioError(null);
    setPositionMs(0);
    setDurationSec(track.durationMs && track.durationMs > 0 ? track.durationMs / 1000 : 30);
    setDone(null);

    fetchPreview(track, controller.signal)
      .then((res) => {
        if (!active) return;
        setPreview(res.preview);
        setLyrics(res.lyrics);
        if (res.preview?.durationMs && res.preview.durationMs > 0) {
          setDurationSec(res.preview.durationMs / 1000);
        }
      })
      .finally(() => {
        if (active) setLoading(false);
      });

    return () => {
      active = false;
      controller.abort();
      audioRef.current?.pause();
    };
  }, [track]);

  // 60fps preview lyric clock driven straight off the <audio> playhead.
  useEffect(() => {
    if (!isPlayingPreview) return;
    let rafId = 0;
    const tick = () => {
      const el = audioRef.current;
      if (el) {
        setPositionMs(el.currentTime * 1000);
        if (!preview?.durationMs && Number.isFinite(el.duration) && el.duration > 0) {
          setDurationSec(el.duration);
        }
      }
      rafId = window.requestAnimationFrame(tick);
    };
    rafId = window.requestAnimationFrame(tick);
    return () => window.cancelAnimationFrame(rafId);
  }, [isPlayingPreview]);

  const toggleAudioPreview = () => {
    const audio = audioRef.current;
    if (!audio || !preview?.previewUrl) return;
    setAudioError(null);
    if (!audio.paused) {
      audio.pause();
      return;
    }
    setIsBuffering(true);
    const playPromise = audio.play();
    if (playPromise && typeof playPromise.then === 'function') {
      playPromise
        .then(() => {
          setIsBuffering(false);
          setIsPlayingPreview(true);
        })
        .catch(() => {
          setIsBuffering(false);
          setIsPlayingPreview(false);
          setAudioError("Couldn't play preview on this device.");
        });
    }
  };

  const seekPreview = (e: MouseEvent<HTMLDivElement>) => {
    const audio = audioRef.current;
    if (!audio || !durationSec || durationSec <= 0) return;
    const rect = e.currentTarget.getBoundingClientRect();
    const ratio = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
    const targetSec = ratio * durationSec;
    audio.currentTime = targetSec;
    setPositionMs(targetSec * 1000);
  };

  const handleSeekToLine = useCallback(
    (timeMs: number) => {
      const audio = audioRef.current;
      if (!audio) return;
      const maxSec = preview?.durationMs ? Math.max(1, preview.durationMs / 1000 - 0.5) : durationSec;
      const requestedSec = Math.max(0, timeMs / 1000);
      if (requestedSec >= maxSec) {
        setAudioError(`Preview covers the first ${formatSec(maxSec)}. Add to queue for the full song.`);
        return;
      }
      setAudioError(null);
      audio.currentTime = requestedSec;
      setPositionMs(requestedSec * 1000);
      if (audio.paused) {
        setIsBuffering(true);
        const p = audio.play();
        if (p && typeof p.then === 'function') {
          p.then(() => {
            setIsBuffering(false);
            setIsPlayingPreview(true);
          }).catch(() => {
            setIsBuffering(false);
            setIsPlayingPreview(false);
          });
        }
      }
    },
    [preview?.durationMs, durationSec],
  );

  const triggerQueue = async (action: 'add' | 'next') => {
    if (!track) return;
    const allowed = action === 'next' ? limits.canPlayNext : limits.canAdd;
    if (!allowed) {
      await (action === 'next' ? onPlayNext(track) : onAdd(track));
      return;
    }
    setBusy(action);
    try {
      const ok = await (action === 'next' ? onPlayNext(track) : onAdd(track));
      if (ok) setDone(action);
    } catch {
      // Errors are surfaced via toast in App.tsx.
    } finally {
      setBusy(null);
    }
  };

  const currentTimeSec = positionMs / 1000;
  const previewProgress = durationSec > 0 ? Math.min(100, (currentTimeSec / durationSec) * 100) : 0;
  const ringRadius = 21;
  const ringCircumference = 2 * Math.PI * ringRadius;
  const ringOffset = ringCircumference * (1 - previewProgress / 100);

  const artwork = sizedThumb(preview?.artworkUrl ?? track?.thumbnailUrl, 288);
  const isPreviewSynced =
    Boolean(preview?.syncedWithLyrics) &&
    (lyrics.syncType === 'syllable' || lyrics.syncType === 'line');
  const syncLabel =
    lyrics.syncType === 'syllable'
      ? 'Sing-Along'
      : lyrics.syncType === 'line'
        ? 'Synced'
        : lyrics.syncType === 'plain'
          ? 'Lyrics'
          : null;

  return (
    <AnimatePresence>
      {track && (
        <motion.div
          key="preview-sheet-backdrop"
          initial={{ opacity: 0 }}
          animate={{ opacity: 1 }}
          exit={{ opacity: 0 }}
          transition={{ duration: 0.22 }}
          className="fixed inset-0 z-50 flex items-end justify-center bg-black/68 backdrop-blur-sm"
          onClick={onClose}
        >
          <motion.div
            key={`preview-sheet-${track.videoId}`}
            initial={{ y: '100%' }}
            animate={{ y: 0 }}
            exit={{ y: '100%' }}
            transition={{ type: 'spring', stiffness: 360, damping: 34 }}
            className="relative flex max-h-[90vh] h-[88vh] w-full max-w-xl flex-col overflow-hidden rounded-t-[30px] border border-white/10 bg-[#0d0d0f] shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            {/* Full-bleed BitChord artwork ambient mesh backdrop */}
            {artwork && (
              <div className="pointer-events-none absolute inset-0 overflow-hidden">
                <img
                  src={artwork}
                  alt=""
                  referrerPolicy="no-referrer"
                  className="animate-ambient-float h-full w-full object-cover opacity-38 blur-[72px] saturate-160"
                />
                <div className="absolute inset-0 bg-gradient-to-b from-black/45 via-black/48 to-black/92" />
              </div>
            )}

            <motion.div
              drag="y"
              dragConstraints={{ top: 0, bottom: 220 }}
              dragElastic={{ top: 0, bottom: 0.35 }}
              dragSnapToOrigin
              onDragEnd={(_: unknown, info: PanInfo) => {
                if (info.offset.y > 100 || info.velocity.y > 480) onClose();
              }}
              className="relative z-10 w-full touch-none pt-2.5 pb-1"
            >
              <div className="mx-auto h-1.5 w-10 rounded-full bg-white/28" />
            </motion.div>

            {/* Header */}
            <div className="relative z-10 flex items-start gap-3.5 px-5 pt-3.5 pb-3">
              <motion.div
                initial={{ opacity: 0, scale: 0.9 }}
                animate={{ opacity: 1, scale: 1 }}
                transition={{ duration: 0.25 }}
                className="relative h-16 w-16 shrink-0 overflow-hidden rounded-2xl bg-white/10 shadow-xl ring-1 ring-white/15"
              >
                {artwork ? (
                  <img src={artwork} alt="" referrerPolicy="no-referrer" className="h-full w-full object-cover" />
                ) : (
                  <div className="flex h-full w-full items-center justify-center text-white/30">
                    <Mic2 className="h-6 w-6" />
                  </div>
                )}
              </motion.div>
              <div className="min-w-0 flex-1 pt-0.5">
                <h2 className="truncate text-lg font-bold tracking-tight text-white">{track.title}</h2>
                <p className="truncate text-sm text-white/65">{track.artist}</p>
                <div className="mt-1.5 flex flex-wrap items-center gap-1.5">
                  {track.karaokeReady && (
                    <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/20 px-2 py-0.5 text-[10px] font-semibold text-emerald-300">
                      <Mic2 className="h-3 w-3" /> Karaoke Ready
                    </span>
                  )}
                  {limits.isNowPlaying && (
                    <span className="rounded-full bg-[#fa2d48]/22 px-2 py-0.5 text-[10px] font-semibold text-[#ff6b81]">
                      Playing Now
                    </span>
                  )}
                  {!limits.isNowPlaying && limits.inUserQueue && (
                    <span className="rounded-full bg-rose-500/20 px-2 py-0.5 text-[10px] font-semibold text-rose-200">
                      {ownQueueItem
                        ? ownQueueItem.isPlayNext
                          ? 'In Your Play Next'
                          : 'In Your Queue'
                        : 'In Queue'}
                    </span>
                  )}
                </div>
              </div>
              <motion.button
                type="button"
                whileTap={{ scale: 0.9 }}
                onClick={onClose}
                className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-white/12 text-white/80"
                aria-label="Close preview"
              >
                <X className="h-4 w-4" />
              </motion.button>
            </div>

            {/* Preview Player Bar */}
            <div className="relative z-10 px-5 pb-3">
              {preview?.previewUrl ? (
                <div className="flex flex-col gap-2 rounded-2xl bg-white/[0.08] p-3 ring-1 ring-white/12 backdrop-blur-md">
                  <audio
                    key={preview.previewUrl}
                    ref={audioRef}
                    src={preview.previewUrl}
                    preload="auto"
                    playsInline
                    onLoadStart={() => setAudioError(null)}
                    onWaiting={() => setIsBuffering(true)}
                    onCanPlay={() => setIsBuffering(false)}
                    onLoadedMetadata={(e) => {
                      const d = e.currentTarget.duration;
                      if (preview?.durationMs && preview.durationMs > 0) {
                        setDurationSec(preview.durationMs / 1000);
                      } else if (Number.isFinite(d) && d > 0) {
                        setDurationSec(d);
                      }
                    }}
                    onPlaying={() => {
                      setIsBuffering(false);
                      setIsPlayingPreview(true);
                    }}
                    onPlay={() => setIsPlayingPreview(true)}
                    onPause={() => {
                      setIsBuffering(false);
                      setIsPlayingPreview(false);
                      setPositionMs(audioRef.current ? audioRef.current.currentTime * 1000 : 0);
                    }}
                    onEnded={() => {
                      setIsBuffering(false);
                      setIsPlayingPreview(false);
                      setPositionMs(0);
                    }}
                    onTimeUpdate={(e) => {
                      const el = e.currentTarget;
                      const capSec = preview?.durationMs ? preview.durationMs / 1000 : Infinity;
                      if (!isPlayingPreview) {
                        setPositionMs(Math.min(el.currentTime, capSec) * 1000);
                      }
                      if (el.currentTime >= capSec - 0.15 && capSec < Infinity && !el.paused) {
                        el.pause();
                        el.currentTime = 0;
                        setPositionMs(0);
                      }
                    }}
                    onError={() => {
                      setIsBuffering(false);
                      setIsPlayingPreview(false);
                      setAudioError("Couldn't play preview on this device.");
                    }}
                  />
                  <div className="flex items-center gap-3">
                    <motion.button
                      type="button"
                      whileTap={{ scale: 0.92 }}
                      onClick={toggleAudioPreview}
                      className="relative flex h-12 w-12 shrink-0 items-center justify-center rounded-full bg-white text-black shadow-md"
                      aria-label={isPlayingPreview ? 'Pause preview' : 'Play song preview'}
                    >
                      <svg
                        className="pointer-events-none absolute inset-0 h-12 w-12 -rotate-90"
                        viewBox="0 0 48 48"
                      >
                        <circle
                          cx="24"
                          cy="24"
                          r={ringRadius}
                          fill="none"
                          stroke="rgba(0,0,0,0.08)"
                          strokeWidth="2.5"
                        />
                        <circle
                          cx="24"
                          cy="24"
                          r={ringRadius}
                          fill="none"
                          stroke="#fa2d48"
                          strokeWidth="2.5"
                          strokeLinecap="round"
                          strokeDasharray={ringCircumference}
                          strokeDashoffset={ringOffset}
                        />
                      </svg>
                      {isBuffering ? (
                        <Loader2 className="h-4.5 w-4.5 animate-spin text-rose-500" />
                      ) : isPlayingPreview ? (
                        <Pause className="h-4 w-4 fill-black" />
                      ) : (
                        <Play className="h-4 w-4 translate-x-[1px] fill-black" />
                      )}
                    </motion.button>
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center justify-between text-[12px] font-medium text-white/90">
                        <span className="flex items-center gap-1.5 truncate">
                          <Volume2 className="h-3.5 w-3.5 shrink-0 text-rose-400" />
                          <span>Song Preview</span>
                          <span className="truncate text-[11px] font-normal text-white/50">
                            · Plays on your phone
                          </span>
                        </span>
                        {isPlayingPreview && (
                          <span className="flex h-3 shrink-0 items-end gap-[2px]">
                            <span className="animate-eq-1 h-3 w-[2px] origin-bottom rounded-full bg-rose-400" />
                            <span className="animate-eq-2 h-3 w-[2px] origin-bottom rounded-full bg-rose-400" />
                            <span className="animate-eq-3 h-3 w-[2px] origin-bottom rounded-full bg-rose-400" />
                          </span>
                        )}
                      </div>
                      <div
                        role="progressbar"
                        aria-valuemin={0}
                        aria-valuemax={Math.round(durationSec)}
                        aria-valuenow={Math.round(currentTimeSec)}
                        onClick={seekPreview}
                        className="mt-2 h-2 w-full cursor-pointer overflow-hidden rounded-full bg-white/15"
                      >
                        <div
                          className="h-full rounded-full bg-gradient-to-r from-[#fa2d48] to-[#ff6b81]"
                          style={{ width: `${previewProgress}%` }}
                        />
                      </div>
                      <div className="mt-1 flex items-center justify-between text-[10px] font-medium tabular-nums text-white/50">
                        <span>{formatSec(currentTimeSec)}</span>
                        <span>{formatSec(durationSec)}</span>
                      </div>
                    </div>
                  </div>
                  {audioError && (
                    <p className="px-1 text-[11px] font-medium text-rose-300">{audioError}</p>
                  )}
                </div>
              ) : loading ? (
                <div className="h-18 animate-pulse rounded-2xl bg-white/[0.06]" />
              ) : (
                <div className="rounded-2xl bg-white/[0.05] px-3.5 py-2.5 text-xs text-white/55 ring-1 ring-white/8">
                  Audio preview isn't available for this song.
                </div>
              )}
            </div>

            {/* Actions */}
            <div className="relative z-10 flex gap-2.5 px-5 pb-3">
              {ownQueueItem && onRemoveOwn ? (
                <motion.button
                  type="button"
                  whileTap={{ scale: 0.97 }}
                  onClick={() => {
                    onRemoveOwn(ownQueueItem);
                    onClose();
                  }}
                  className="flex flex-1 items-center justify-center gap-2 rounded-full bg-white/10 py-2.5 text-sm font-semibold text-[#ff6b81] ring-1 ring-[#fa2d48]/35 transition hover:bg-[#fa2d48]/20"
                >
                  <Trash2 className="h-4 w-4" />
                  <span>Remove from Queue</span>
                </motion.button>
              ) : (
                <>
                  {limits.allowPlayNext && (
                    <motion.button
                      type="button"
                      whileTap={{ scale: 0.97 }}
                      disabled={busy != null}
                      onClick={() => triggerQueue('next')}
                      title={limits.playNextBlockedReason ?? 'Play Next'}
                      className={`flex flex-1 items-center justify-center gap-2 rounded-2xl py-2.5 text-sm font-semibold ring-1 transition disabled:opacity-40 ${
                        !limits.canPlayNext
                          ? 'bg-white/[0.06] text-white/50 ring-white/10'
                          : 'bg-white/12 text-white ring-white/15 hover:bg-white/18'
                      }`}
                    >
                      <AnimatePresence mode="wait" initial={false}>
                        {done === 'next' ? (
                          <motion.span
                            key="next-done"
                            initial={{ scale: 0.7, opacity: 0 }}
                            animate={{ scale: 1, opacity: 1 }}
                            className="inline-flex items-center gap-2"
                          >
                            <Check className="h-4 w-4 text-emerald-400" />
                            <span>Playing Next</span>
                          </motion.span>
                        ) : (
                          <motion.span
                            key="next-idle"
                            initial={{ scale: 0.9, opacity: 0 }}
                            animate={{ scale: 1, opacity: 1 }}
                            className="inline-flex items-center gap-2"
                          >
                            <ListPlus className="h-4 w-4" />
                            <span>
                              {limits.isNowPlaying
                                ? 'Playing Now'
                                : limits.inMyPlayNext
                                  ? 'In Play Next'
                                  : limits.inUserQueue
                                    ? 'Already Queued'
                                    : limits.playNextLocked
                                      ? `Play Next (${limits.playNextLimit}/${limits.playNextLimit} Used)`
                                      : limits.playNextLimit > 1
                                        ? `Play Next (${Math.max(0, limits.playNextLimit - limits.playNextUsed)}/${limits.playNextLimit} left)`
                                        : 'Play Next'}
                            </span>
                          </motion.span>
                        )}
                      </AnimatePresence>
                    </motion.button>
                  )}
                  <motion.button
                    type="button"
                    whileTap={{ scale: 0.97 }}
                    disabled={busy != null}
                    onClick={() => triggerQueue('add')}
                    title={limits.addBlockedReason ?? 'Add to Queue'}
                    className={`flex flex-1 items-center justify-center gap-2 rounded-full py-2.5 text-sm font-semibold shadow-lg transition disabled:opacity-40 ${
                      done === 'add'
                        ? 'bg-emerald-500 text-white shadow-emerald-950/50'
                        : !limits.canAdd
                          ? 'bg-white/10 text-white/55 ring-1 ring-white/12 shadow-none'
                          : 'bg-[#fa2d48] text-white shadow-black/40 hover:bg-[#ff425b]'
                    }`}
                  >
                    <AnimatePresence mode="wait" initial={false}>
                      {done === 'add' ? (
                        <motion.span
                          key="add-done"
                          initial={{ scale: 0.7, opacity: 0 }}
                          animate={{ scale: 1, opacity: 1 }}
                          className="inline-flex items-center gap-2"
                        >
                          <Check className="h-4 w-4" />
                          <span>Added to Queue</span>
                        </motion.span>
                      ) : (
                        <motion.span
                          key="add-idle"
                          initial={{ scale: 0.9, opacity: 0 }}
                          animate={{ scale: 1, opacity: 1 }}
                          className="inline-flex items-center gap-2"
                        >
                          <ListEnd className="h-4 w-4" />
                          <span>
                            {limits.isNowPlaying
                              ? 'Playing Now'
                              : limits.inUserQueue
                                ? 'Already in Queue'
                                : 'Add to Queue'}
                          </span>
                        </motion.span>
                      )}
                    </AnimatePresence>
                  </motion.button>
                </>
              )}
            </div>

            {/* Lyrics Header */}
            <div className="relative z-10 flex items-center justify-between border-t border-white/10 px-5 pt-3 pb-1">
              <div className="flex items-center gap-2">
                <h3 className="text-[11px] font-bold uppercase tracking-wider text-white/55">
                  Lyrics
                </h3>
                {isPreviewSynced && (
                  <span className="text-[11px] text-white/40">· Tap a line to jump</span>
                )}
              </div>
              {syncLabel && (
                <span className="rounded-full bg-white/12 px-2.5 py-0.5 text-[10px] font-semibold text-white/80">
                  {syncLabel}
                </span>
              )}
            </div>

            {/* BitChord-Styled Synced Lyrics */}
            <div className="relative z-10 flex min-h-0 flex-1 flex-col pb-[max(0.75rem,var(--safe-bottom))]">
              <BitChordLyricsView
                lyrics={lyrics}
                loading={loading}
                positionMs={positionMs}
                isPlaying={isPlayingPreview}
                syncActive={isPreviewSynced}
                variant="sheet"
                onSeekToLine={isPreviewSynced ? handleSeekToLine : undefined}
                emptyTitle="No lyrics found for this song"
                emptySubtitle="You can still listen to the preview or add it to the queue."
              />
            </div>
          </motion.div>
        </motion.div>
      )}
    </AnimatePresence>
  );
}
