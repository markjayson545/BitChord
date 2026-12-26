import { useEffect, useRef, useState } from 'react';
import { motion } from 'framer-motion';
import { Mic, MicOff, X } from 'lucide-react';

interface GuestVocalControlProps {
  karaokeActive: boolean;
  karaokeStatus?: 'off' | 'preparing' | 'singing' | 'failed';
  karaokeProgress?: number | null;
  vocalLevel: number;
  compact?: boolean;
  onClose?: () => void;
  onToggleKaraoke: (enabled: boolean) => void;
  onChangeVocalLevel: (level: number) => void;
}

const PRESETS: Array<{ label: string; level: number }> = [
  { label: 'Mute', level: 0 },
  { label: 'Guide', level: 0.2 },
  { label: 'Half', level: 0.5 },
  { label: 'Full', level: 1 },
];

/**
 * BitChord dark-glass Vocal Control card (matches TV's TvVocalSideSlider).
 * Shown ONLY when it is the guest's turn and karaoke is available/active on TV.
 */
export function GuestVocalControl({
  karaokeActive,
  karaokeStatus = 'off',
  karaokeProgress = null,
  vocalLevel,
  compact = false,
  onClose,
  onToggleKaraoke,
  onChangeVocalLevel,
}: GuestVocalControlProps) {
  const [localActive, setLocalActive] = useState(karaokeActive);
  const [localLevel, setLocalLevel] = useState(vocalLevel);
  const isDraggingRef = useRef(false);
  const holdUntilRef = useRef(0);
  const debounceRef = useRef<number | null>(null);

  useEffect(() => {
    if (isDraggingRef.current || Date.now() < holdUntilRef.current) return;
    setLocalActive(karaokeActive);
  }, [karaokeActive]);

  useEffect(() => {
    if (isDraggingRef.current || Date.now() < holdUntilRef.current) return;
    setLocalLevel(vocalLevel);
  }, [vocalLevel]);

  useEffect(() => {
    return () => {
      if (debounceRef.current !== null) window.clearTimeout(debounceRef.current);
    };
  }, []);

  const holdOptimistic = () => {
    holdUntilRef.current = Date.now() + 900;
  };

  const handleToggle = () => {
    const next = !localActive;
    holdOptimistic();
    setLocalActive(next);
    onToggleKaraoke(next);
  };

  const handleSliderInput = (raw: number, immediate = false) => {
    const clamped = Math.max(0, Math.min(1, Number(raw.toFixed(2))));
    holdOptimistic();
    setLocalActive(true);
    setLocalLevel(clamped);
    if (debounceRef.current !== null) {
      window.clearTimeout(debounceRef.current);
      debounceRef.current = null;
    }
    if (immediate) {
      onChangeVocalLevel(clamped);
    } else {
      debounceRef.current = window.setTimeout(() => {
        onChangeVocalLevel(clamped);
        debounceRef.current = null;
      }, 90);
    }
  };

  const displayLevel = localActive ? localLevel : 1;
  const pct = Math.round(displayLevel * 100);

  let statusText = 'Original Audio';
  let statusTone = 'text-white/55';
  if (karaokeStatus === 'preparing') {
    statusText =
      karaokeProgress != null && Number.isFinite(karaokeProgress)
        ? `Separating vocals… ${Math.round(Math.max(0, Math.min(1, karaokeProgress)) * 100)}%`
        : 'Preparing vocals…';
    statusTone = 'text-[#fa2d48]';
  } else if (karaokeStatus === 'failed') {
    statusText = 'Karaoke unavailable for this track';
    statusTone = 'text-amber-300';
  } else if (!localActive) {
    statusText = 'Off · Original Audio';
    statusTone = 'text-white/55';
  } else if (localLevel <= 0.01) {
    statusText = 'Instrumental (0%)';
    statusTone = 'text-emerald-300';
  } else {
    statusText = `${Math.round(localLevel * 100)}% Vocals`;
    statusTone = 'text-white/85';
  }

  const showMutedIcon = localActive && localLevel <= 0.01;

  return (
    <div
      className={`rounded-[20px] bg-[#141418]/92 ring-1 ring-white/14 shadow-[0_20px_50px_rgba(0,0,0,0.65)] backdrop-blur-2xl ${
        compact ? 'px-3.5 py-2.5' : 'px-4 py-3.5'
      }`}
    >
      {/* Header Row: Mic Status + Karaoke On/Off Toggle + Optional Close */}
      <div className="flex items-center justify-between gap-3">
        <div className="flex min-w-0 items-center gap-2.5">
          <div
            className={`flex h-8 w-8 shrink-0 items-center justify-center rounded-full transition ${
              localActive
                ? showMutedIcon
                  ? 'bg-[#fa2d48]/22 text-[#fa2d48]'
                  : 'bg-white/16 text-white'
                : 'bg-white/10 text-white/60'
            }`}
          >
            {showMutedIcon ? <MicOff className="h-4 w-4" /> : <Mic className="h-4 w-4" />}
          </div>
          <div className="min-w-0">
            <div className="flex items-center gap-1.5">
              <span className="text-[13px] font-bold tracking-[-0.01em] text-white">
                Vocals
              </span>
              {karaokeStatus === 'preparing' && (
                <span className="inline-block h-1.5 w-1.5 animate-pulse rounded-full bg-[#fa2d48]" />
              )}
            </div>
            <p className={`truncate text-[11px] font-medium ${statusTone}`}>{statusText}</p>
          </div>
        </div>

        <div className="flex shrink-0 items-center gap-2">
          <button
            type="button"
            role="switch"
            aria-checked={localActive}
            onClick={handleToggle}
            className={`relative inline-flex h-7 items-center gap-1.5 rounded-full px-2.5 text-[11px] font-bold transition active:scale-95 ${
              localActive
                ? 'bg-[#fa2d48] text-white shadow-[0_0_16px_rgba(250,45,72,0.4)]'
                : 'bg-white/12 text-white/75 hover:bg-white/18'
            }`}
          >
            <span>{localActive ? 'Karaoke On' : 'Karaoke Off'}</span>
          </button>
          {onClose && (
            <button
              type="button"
              onClick={onClose}
              className="flex h-7 w-7 items-center justify-center rounded-full bg-white/10 text-white/75 transition hover:bg-white/18 active:scale-90"
              aria-label="Close vocal controls"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
        </div>
      </div>

      {/* Smooth Dark-Glass Vocal Slider */}
      <div className={`flex items-center gap-3 ${compact ? 'mt-2.5' : 'mt-3.5'}`}>
        <span className="w-7 text-[10px] font-semibold tabular-nums text-white/45">0%</span>
        <div className={`relative flex flex-1 items-center ${compact ? 'h-6' : 'h-7'}`}>
          <div className="h-[6px] w-full overflow-hidden rounded-full bg-white/16">
            <div
              className={`h-full rounded-full transition-[width] duration-75 ${
                localActive ? 'bg-white' : 'bg-white/45'
              }`}
              style={{ width: `${pct}%` }}
            />
          </div>
          <div
            className={`pointer-events-none absolute h-4.5 w-4.5 -translate-x-1/2 rounded-full bg-white shadow-[0_2px_10px_rgba(0,0,0,0.6)] ring-2 transition-[left,transform] duration-75 ${
              localActive ? 'ring-white/40' : 'ring-white/20 opacity-80'
            }`}
            style={{ left: `${pct}%` }}
          />
          <input
            type="range"
            min={0}
            max={100}
            step={5}
            value={pct}
            onPointerDown={() => {
              isDraggingRef.current = true;
            }}
            onPointerUp={(e) => {
              isDraggingRef.current = false;
              handleSliderInput(Number(e.currentTarget.value) / 100, true);
            }}
            onPointerCancel={() => {
              isDraggingRef.current = false;
            }}
            onChange={(e) => handleSliderInput(Number(e.target.value) / 100, false)}
            aria-label="Vocal volume level"
            className="absolute inset-0 h-full w-full cursor-pointer opacity-0"
          />
        </div>
        <span className="w-8 text-right text-[11px] font-bold tabular-nums text-white/85">
          {pct}%
        </span>
      </div>

      {/* Quick Presets */}
      <div className={`grid grid-cols-4 gap-1.5 ${compact ? 'mt-2' : 'mt-2.5'}`}>
        {PRESETS.map((preset) => {
          const selected = localActive && Math.abs(localLevel - preset.level) < 0.03;
          return (
            <motion.button
              key={preset.label}
              type="button"
              whileTap={{ scale: 0.94 }}
              onClick={() => handleSliderInput(preset.level, true)}
              className={`rounded-full text-[11px] font-semibold transition ${
                compact ? 'py-1' : 'py-1.5'
              } ${
                selected
                  ? 'bg-[#fa2d48]/24 text-white ring-1 ring-[#fa2d48]/60'
                  : 'bg-white/[0.08] text-white/70 hover:bg-white/[0.14] hover:text-white'
              }`}
            >
              {preset.label}
            </motion.button>
          );
        })}
      </div>
    </div>
  );
}
