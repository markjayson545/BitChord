import { useState } from 'react';
import { motion } from 'framer-motion';
import { ArrowRight, Mic2, Users } from 'lucide-react';
import type { TvStateSnapshot } from '../types';

interface GuestNameGateProps {
  tvState: TvStateSnapshot;
  onSubmit: (name: string) => void;
}

/**
 * Mandatory onboarding gate shown before a new guest enters the karaoke room.
 * No skip/close button — matches BitChord's pure OLED dark aesthetic and pill CTAs.
 */
export function GuestNameGate({ tvState, onSubmit }: GuestNameGateProps) {
  const [name, setName] = useState('');
  const trimmed = name.trim();
  const canContinue = trimmed.length >= 1;

  return (
    <motion.div
      key="guest-name-gate"
      initial={{ opacity: 0 }}
      animate={{ opacity: 1 }}
      exit={{ opacity: 0, scale: 0.96, filter: 'blur(8px)' }}
      transition={{ duration: 0.36, ease: [0.41, 0, 0.12, 0.99] }}
      className="fixed inset-0 z-[70] flex flex-col items-center justify-center overflow-hidden bg-black px-6"
    >
      {/* Subtle dynamic artwork atmosphere when TV is already playing */}
      {tvState.nowPlaying?.thumbnailUrl && (
        <div className="pointer-events-none absolute inset-0 overflow-hidden">
          <img
            src={tvState.nowPlaying.thumbnailUrl}
            alt=""
            className="animate-ambient-float h-full w-full object-cover opacity-28 blur-[90px] saturate-150"
          />
          <div className="absolute inset-0 bg-gradient-to-b from-black/55 via-black/75 to-black" />
        </div>
      )}

      <motion.form
        initial={{ opacity: 0, y: 22, scale: 0.96 }}
        animate={{ opacity: 1, y: 0, scale: 1 }}
        transition={{ type: 'spring', stiffness: 320, damping: 30, delay: 0.06 }}
        onSubmit={(e) => {
          e.preventDefault();
          if (!canContinue) return;
          onSubmit(trimmed.slice(0, 24));
        }}
        className="relative z-10 flex w-full max-w-sm flex-col items-center text-center"
      >
        {/* BitChord Mark */}
        <motion.div
          initial={{ scale: 0.82, opacity: 0 }}
          animate={{ scale: 1, opacity: 1 }}
          transition={{ type: 'spring', stiffness: 380, damping: 24, delay: 0.12 }}
          className="mb-6 flex h-16 w-16 items-center justify-center rounded-[20px] bg-[#1c1c1e] shadow-2xl ring-1 ring-white/14"
        >
          <Mic2 className="h-8 w-8 text-[#fa2d48]" />
        </motion.div>

        {/* Live Room Pill */}
        <div className="bc-glass-pill mb-5 inline-flex items-center gap-2 rounded-full px-3.5 py-1.5 text-[12px] font-medium text-white/85">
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
          <span>{tvState.connected ? tvState.deviceName : 'Connecting to TV…'}</span>
          {tvState.guestCount > 0 && (
            <span className="inline-flex items-center gap-1 text-white/50">
              · <Users className="h-3 w-3" /> {tvState.guestCount}
            </span>
          )}
        </div>

        <h1 className="text-[30px] leading-tight font-extrabold tracking-[-0.03em] text-white">
          What&apos;s your name?
        </h1>
        <p className="mt-2 max-w-[280px] text-[15px] leading-snug text-[#8e8e93]">
          Shown beside songs you add so everyone knows who&apos;s up next.
        </p>

        <div className="mt-7 w-full space-y-3">
          <input
            type="text"
            maxLength={24}
            autoFocus
            required
            autoComplete="given-name"
            enterKeyHint="go"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="Enter your name"
            className="w-full rounded-2xl bg-[#1c1c1e] px-4 py-3.5 text-center text-[17px] font-medium text-white placeholder:text-[#8e8e93]/70 ring-1 ring-white/12 transition focus:outline-none focus:ring-2 focus:ring-white/70"
          />

          <motion.button
            type="submit"
            disabled={!canContinue}
            whileTap={canContinue ? { scale: 0.97 } : undefined}
            className="flex w-full items-center justify-center gap-2 rounded-full bg-white py-3.5 text-[16px] font-semibold text-black shadow-lg transition disabled:opacity-30"
          >
            <span>Continue</span>
            <ArrowRight className="h-4.5 w-4.5" />
          </motion.button>
        </div>
      </motion.form>
    </motion.div>
  );
}
