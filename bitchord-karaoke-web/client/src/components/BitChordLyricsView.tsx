import { useEffect, useMemo, useRef, useState } from 'react';
import { AnimatePresence, motion } from 'framer-motion';
import { ArrowDown, Mic2 } from 'lucide-react';
import type { LyricLineDto, LyricsResultDto } from '../types';

/** BitChord's signature lyrics curve and falloff arrays (mirrors PlayerLyrics.kt). */
const LYRIC_EASING = 'cubic-bezier(0.41, 0, 0.12, 0.99)';
const LYRIC_SETTLE_MS = 400;
const LINE_FALLOFF_ALPHA = [1.0, 0.74, 0.6, 0.48, 0.4, 0.34];
const LINE_FALLOFF_BLUR = [0, 1, 1, 1.7, 2.4];
const BROWSING_ALPHA = 0.8;
const UNSUNG_ALPHA = 0.45;
const INACTIVE_SCALE = 0.98;
const BACKING_ALPHA = 0.72;

const GAP_INTRO_THRESHOLD_MS = 3500;
const GAP_MIN_DURATION_MS = 4500;
const GAP_DOTS = 3;
const GAP_DOT_REST = 0.25;

/** Ragged-bottom loading blocks matching PlayerLyrics.kt's SKELETON_BLOCKS. */
const SKELETON_BLOCKS: number[][] = [
  [0.97, 0.54],
  [0.92, 0.99, 0.41],
  [0.68],
  [0.95, 0.73],
  [0.89, 0.96, 0.37],
];

type DisplayItem =
  | { kind: 'line'; key: string; line: LyricLineDto; lineIndex: number }
  | { kind: 'gap'; key: string; startMs: number; endMs: number };

function isGeniusSectionHeader(text: string): boolean {
  const trimmed = text.trim();
  return /^\[[^[\]]{1,42}\]$/.test(trimmed);
}

function isRtlText(text: string): boolean {
  let rtl = 0;
  let ltr = 0;
  for (const ch of text) {
    const code = ch.charCodeAt(0);
    if (
      (code >= 0x0590 && code <= 0x08ff) ||
      (code >= 0xfb1d && code <= 0xfdff) ||
      (code >= 0xfe70 && code <= 0xfeff)
    ) {
      rtl++;
    } else if ((code >= 0x41 && code <= 0x5a) || (code >= 0x61 && code <= 0x7a)) {
      ltr++;
    }
  }
  return rtl > ltr;
}

function buildDisplayItems(lines: LyricLineDto[], isSynced: boolean): DisplayItem[] {
  const items: DisplayItem[] = [];
  if (!isSynced) {
    for (let i = 0; i < lines.length; i++) {
      items.push({ kind: 'line', key: `l-${i}-${lines[i].timeMs}`, line: lines[i], lineIndex: i });
    }
    return items;
  }

  if (lines.length > 0 && lines[0].timeMs >= GAP_INTRO_THRESHOLD_MS) {
    items.push({ kind: 'gap', key: `gap-intro-0`, startMs: 0, endMs: lines[0].timeMs });
  }

  for (let i = 0; i < lines.length; i++) {
    const cur = lines[i];
    items.push({ kind: 'line', key: `l-${i}-${cur.timeMs}`, line: cur, lineIndex: i });
    const next = lines[i + 1];
    if (next) {
      const curEnd =
        cur.endTimeMs ??
        (cur.words && cur.words.length > 0 ? cur.words[cur.words.length - 1].endMs : cur.timeMs);
      if (next.timeMs - curEnd >= GAP_MIN_DURATION_MS && cur.endTimeMs !== undefined) {
        items.push({ kind: 'gap', key: `gap-${i}-${curEnd}`, startMs: curEnd, endMs: next.timeMs });
      }
    }
  }
  return items;
}

/**
 * Mirrors BitChord's `activeLyricRows()` in LyricFocus.kt:
 * keeps any unfinished vocal with a known endTimeMs active alongside the latest line.
 */
function findActiveItemIndices(items: DisplayItem[], positionMs: number): number[] {
  const pos = positionMs + 80;
  let latest = -1;
  for (let i = 0; i < items.length; i++) {
    const item = items[i];
    const start = item.kind === 'line' ? item.line.timeMs : item.startMs;
    if (start <= pos) latest = i;
    else break;
  }
  if (latest < 0) return [];

  const active: number[] = [];
  for (let i = 0; i <= latest; i++) {
    const item = items[i];
    if (i === latest) {
      active.push(i);
    } else if (item.kind === 'line' && item.line.endTimeMs !== undefined) {
      if (item.line.timeMs <= pos && pos < item.line.endTimeMs) {
        active.push(i);
      }
    }
  }
  return active;
}

interface BitChordLyricsViewProps {
  lyrics: LyricsResultDto;
  loading: boolean;
  positionMs: number;
  isPlaying: boolean;
  /** When false, renders BitChord-styled static lyrics (used for offset 30s fallback snippets). */
  syncActive: boolean;
  variant: 'sheet' | 'stage';
  fontScale?: number;
  /** Only passed in Song Preview when syncedWithLyrics is true; omitted on read-only TV stage. */
  onSeekToLine?: (timeMs: number) => void;
  /** Optional caption shown above the lyrics block. */
  emptyTitle?: string;
  emptySubtitle?: string;
}

export function BitChordLyricsView({
  lyrics,
  loading,
  positionMs,
  isPlaying,
  syncActive,
  variant,
  fontScale = 1,
  onSeekToLine,
  emptyTitle = 'No lyrics available for this song',
  emptySubtitle = 'Enjoy the music or pick another track!',
}: BitChordLyricsViewProps) {
  const hasTimestamps = lyrics.syncType === 'syllable' || lyrics.syncType === 'line';
  const isSynced = syncActive && hasTimestamps;

  const items = useMemo(
    () => buildDisplayItems(lyrics.lines, isSynced),
    [lyrics.lines, isSynced],
  );

  const activeIndices = useMemo(
    () => (isSynced ? findActiveItemIndices(items, positionMs) : []),
    [isSynced, items, positionMs],
  );
  const primaryActive = activeIndices.length > 0 ? activeIndices[0] : -1;
  const activeSet = useMemo(() => new Set(activeIndices), [activeIndices]);

  const scrollRef = useRef<HTMLDivElement | null>(null);
  const rowRefs = useRef<Array<HTMLDivElement | null>>([]);
  const [browsing, setBrowsing] = useState(false);
  const browseTimerRef = useRef<number | null>(null);
  const lastScrolledIndexRef = useRef<number>(-1);

  // Reset scroll anchor when switching songs/lyrics.
  useEffect(() => {
    lastScrolledIndexRef.current = -1;
    setBrowsing(false);
    if (scrollRef.current) {
      scrollRef.current.scrollTop = 0;
    }
  }, [lyrics.lines]);

  // Smooth auto-scroll inside our own container (never drags the outer sheet).
  useEffect(() => {
    if (!isSynced || browsing || primaryActive < 0) return;
    if (primaryActive === lastScrolledIndexRef.current) return;
    const container = scrollRef.current;
    const el = rowRefs.current[primaryActive];
    if (!container || !el) return;

    lastScrolledIndexRef.current = primaryActive;
    const anchorRatio = variant === 'stage' ? 0.34 : 0.24;
    const targetTop = Math.max(
      0,
      el.offsetTop - container.clientHeight * anchorRatio + el.offsetHeight * 0.2,
    );
    container.scrollTo({ top: targetTop, behavior: 'smooth' });
  }, [primaryActive, isSynced, browsing, variant]);

  const beginBrowsing = () => {
    if (!isSynced) return;
    setBrowsing(true);
    if (browseTimerRef.current !== null) window.clearTimeout(browseTimerRef.current);
    if (isPlaying) {
      browseTimerRef.current = window.setTimeout(() => {
        setBrowsing(false);
      }, 3600);
    }
  };

  useEffect(() => {
    return () => {
      if (browseTimerRef.current !== null) window.clearTimeout(browseTimerRef.current);
    };
  }, []);

  const resumeFollow = () => {
    setBrowsing(false);
    if (browseTimerRef.current !== null) window.clearTimeout(browseTimerRef.current);
    const container = scrollRef.current;
    const el = rowRefs.current[primaryActive];
    if (container && el) {
      const anchorRatio = variant === 'stage' ? 0.34 : 0.24;
      const targetTop = Math.max(
        0,
        el.offsetTop - container.clientHeight * anchorRatio + el.offsetHeight * 0.2,
      );
      container.scrollTo({ top: targetTop, behavior: 'smooth' });
    }
  };

  const baseFontRem =
    variant === 'stage'
      ? isSynced
        ? 1.92
        : 1.65
      : isSynced
        ? 1.56
        : 1.38;

  const horizontalPad = variant === 'stage' ? 'px-6' : 'px-5';
  const topPad = variant === 'stage' ? 'pt-[14vh]' : 'pt-7';
  const bottomPad = variant === 'stage' ? 'pb-[42vh]' : 'pb-[36vh]';

  if (loading) {
    return (
      <div className={`flex-1 overflow-hidden ${horizontalPad} pt-8`}>
        <div className="mx-auto max-w-xl space-y-8">
          {SKELETON_BLOCKS.map((rows, bi) => (
            <div key={bi} className="space-y-3">
              {rows.map((frac, ri) => (
                <div
                  key={ri}
                  className="lyrics-skeleton-bar h-6 rounded-[4px]"
                  style={{ width: `${Math.round(frac * 100)}%` }}
                />
              ))}
            </div>
          ))}
        </div>
      </div>
    );
  }

  if (lyrics.lines.length === 0) {
    return (
      <div className="flex flex-1 flex-col items-center justify-center px-6 py-12 text-center text-white/55">
        <Mic2 className="mb-3 h-10 w-10 text-white/25" />
        <p className="text-base font-semibold text-white/75">{emptyTitle}</p>
        <p className="mt-1 text-sm text-white/45">{emptySubtitle}</p>
      </div>
    );
  }

  return (
    <div className="relative flex min-h-0 flex-1 flex-col overflow-hidden">
      <div
        ref={scrollRef}
        onWheel={beginBrowsing}
        onTouchMove={beginBrowsing}
        className={`lyrics-fading-edges relative flex-1 overflow-y-auto ${horizontalPad} ${topPad} ${bottomPad} no-scrollbar`}
      >
        <div className="mx-auto flex max-w-xl flex-col">
          {items.map((item, idx) => {
            if (item.kind === 'gap') {
              const active = activeSet.has(idx);
              const span = Math.max(1, item.endMs - item.startMs);
              const through = Math.max(0, Math.min(1, (positionMs - item.startMs) / span));
              const interactive = Boolean(onSeekToLine);
              return (
                <div
                  key={item.key}
                  ref={(el) => {
                    rowRefs.current[idx] = el;
                  }}
                  style={{
                    height: active ? 46 : 0,
                    opacity: active ? 1 : 0,
                    transition: `height ${active ? 400 : 350}ms ${LYRIC_EASING}, opacity ${active ? 400 : 350}ms ${LYRIC_EASING}`,
                  }}
                  className="flex items-center overflow-hidden"
                >
                  <button
                    type="button"
                    disabled={!interactive}
                    onClick={() => {
                      if (onSeekToLine) {
                        onSeekToLine(item.startMs);
                        setBrowsing(false);
                      }
                    }}
                    className={`flex items-center gap-[6px] py-2 ${interactive ? 'cursor-pointer' : 'cursor-default'}`}
                    style={{
                      transform: `scale(${active ? 1 : 0.76})`,
                      transformOrigin: 'left center',
                      transition: `transform 400ms ${LYRIC_EASING}`,
                    }}
                    aria-label="Instrumental break"
                  >
                    {Array.from({ length: GAP_DOTS }).map((_, dot) => {
                      const lit = Math.max(0, Math.min(1, through * GAP_DOTS - dot));
                      const alpha = GAP_DOT_REST + (1 - GAP_DOT_REST) * lit;
                      return (
                        <span
                          key={dot}
                          className="block h-[13px] w-[13px] rounded-full bg-white"
                          style={{
                            opacity: alpha,
                            boxShadow: lit > 0.4 ? `0 0 10px rgba(255,255,255,${lit * 0.45})` : 'none',
                          }}
                        />
                      );
                    })}
                  </button>
                </div>
              );
            }

            const { line } = item;
            if (!isSynced && isGeniusSectionHeader(line.text)) {
              const title = line.text.replace(/^\[/, '').replace(/\]$/, '').trim();
              return (
                <div
                  key={item.key}
                  className={`${idx === 0 ? 'pt-1' : 'pt-6'} pb-2`}
                >
                  <span className="inline-block rounded-md bg-white/14 px-2.5 py-1 text-[11px] font-bold uppercase tracking-[0.11em] text-white/90">
                    {title}
                  </span>
                </div>
              );
            }

            const isActive = isSynced && activeSet.has(idx);
            const distance = primaryActive >= 0 ? Math.abs(idx - primaryActive) : idx;
            const alphaStep = Math.min(distance, LINE_FALLOFF_ALPHA.length - 1);
            const blurStep = Math.min(distance, LINE_FALLOFF_BLUR.length - 1);

            const targetOpacity = !isSynced
              ? 0.95
              : isActive
                ? 1
                : browsing
                  ? BROWSING_ALPHA
                  : LINE_FALLOFF_ALPHA[alphaStep];

            const targetBlur =
              !isSynced || isActive || browsing ? 0 : LINE_FALLOFF_BLUR[blurStep];

            const targetScale = !isSynced || isActive ? 1 : INACTIVE_SCALE;
            const rtl = isRtlText(line.text);
            const isBacking = Boolean(line.isBackground);
            const sizeRem = (isBacking ? baseFontRem * 0.68 : baseFontRem) * fontScale;
            const clickable = Boolean(isSynced && onSeekToLine);

            return (
              <div
                key={item.key}
                ref={(el) => {
                  rowRefs.current[idx] = el;
                }}
                onClick={() => {
                  if (clickable && onSeekToLine) {
                    onSeekToLine(line.timeMs);
                    setBrowsing(false);
                  }
                }}
                role={clickable ? 'button' : undefined}
                tabIndex={clickable ? 0 : undefined}
                onKeyDown={
                  clickable && onSeekToLine
                    ? (e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          onSeekToLine(line.timeMs);
                          setBrowsing(false);
                        }
                      }
                    : undefined
                }
                dir={rtl ? 'rtl' : 'ltr'}
                style={{
                  fontSize: `${sizeRem}rem`,
                  opacity: isBacking ? targetOpacity * BACKING_ALPHA : targetOpacity,
                  filter: targetBlur > 0 ? `blur(${targetBlur}px)` : 'none',
                  transform: `scale(${targetScale})`,
                  transformOrigin: rtl ? 'right center' : 'left center',
                  transition: `opacity ${LYRIC_SETTLE_MS}ms ${LYRIC_EASING}, filter ${LYRIC_SETTLE_MS}ms ${LYRIC_EASING}, transform ${LYRIC_SETTLE_MS}ms ${LYRIC_EASING}`,
                }}
                className={`my-[0.34em] select-none rounded-xl px-1.5 py-1 font-extrabold leading-[1.2] tracking-[-0.025em] text-white break-words ${
                  isBacking ? 'italic text-right' : rtl ? 'text-right' : 'text-left'
                } ${clickable ? 'cursor-pointer active:scale-[0.96] active:bg-white/[0.06]' : ''}`}
              >
                {isActive && line.words && line.words.length > 0 ? (
                  <span className="inline-flex flex-wrap gap-x-[0.26em] gap-y-[0.04em]">
                    {line.words.map((w, wi) => {
                      const dur = Math.max(1, w.endMs - w.startMs);
                      const rawProgress = (positionMs - w.startMs) / dur;
                      const progress = Math.max(0, Math.min(1, rawProgress));
                      const activeWord = rawProgress > 0 && rawProgress < 1;
                      const doneWord = rawProgress >= 1;
                      const heldNote = dur >= 320;
                      const riseY = activeWord ? -2 : 0;

                      const sweepStyle = doneWord
                        ? { color: '#ffffff' }
                        : !activeWord
                          ? { color: `rgba(255,255,255,${UNSUNG_ALPHA})` }
                          : {
                              backgroundImage: `linear-gradient(90deg, #ffffff 0%, #ffffff ${Math.max(0, progress * 100 - 10)}%, rgba(255,255,255,${UNSUNG_ALPHA}) ${Math.min(100, progress * 100 + 14)}%, rgba(255,255,255,${UNSUNG_ALPHA}) 100%)`,
                              WebkitBackgroundClip: 'text',
                              backgroundClip: 'text',
                              color: 'transparent',
                            };

                      return (
                        <span
                          key={`${w.startMs}-${wi}`}
                          className="relative inline-block will-change-transform"
                          style={{
                            ...sweepStyle,
                            transform: `translateY(${riseY}px)`,
                            filter:
                              activeWord && heldNote
                                ? 'drop-shadow(0 0 8px rgba(255,255,255,0.48))'
                                : 'none',
                            transition: 'transform 160ms cubic-bezier(0.22, 1, 0.36, 1)',
                          }}
                        >
                          {w.text}
                        </span>
                      );
                    })}
                  </span>
                ) : (
                  <span>{line.text}</span>
                )}
              </div>
            );
          })}
        </div>
      </div>

      {/* Floating re-sync button when user scrolls manually */}
      <AnimatePresence>
        {isSynced && browsing && (
          <motion.button
            key="lyrics-back-to-live"
            type="button"
            initial={{ opacity: 0, y: 12, scale: 0.9 }}
            animate={{ opacity: 1, y: 0, scale: 1 }}
            exit={{ opacity: 0, y: 10, scale: 0.92 }}
            transition={{ type: 'spring', stiffness: 440, damping: 28 }}
            whileTap={{ scale: 0.94 }}
            onClick={resumeFollow}
            className="glass-pill absolute right-5 bottom-4 z-20 flex items-center gap-1.5 rounded-full px-3.5 py-2 text-xs font-semibold text-white shadow-xl"
          >
            <ArrowDown className="h-3.5 w-3.5 text-rose-400" />
            {onSeekToLine ? 'Back to Preview' : 'Back to Live'}
          </motion.button>
        )}
      </AnimatePresence>
    </div>
  );
}
