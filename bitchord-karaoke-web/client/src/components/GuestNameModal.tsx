import { useEffect, useState } from 'react';
import { AnimatePresence, motion } from 'framer-motion';
import { User, X } from 'lucide-react';

interface GuestNameModalProps {
  open: boolean;
  currentName: string;
  onSave: (name: string) => void;
  onClose: () => void;
}

export function GuestNameModal({ open, currentName, onSave, onClose }: GuestNameModalProps) {
  const [name, setName] = useState(currentName);

  useEffect(() => {
    if (open) setName(currentName);
  }, [open, currentName]);

  const trimmed = name.trim();
  const canSave = trimmed.length >= 1;

  return (
    <AnimatePresence>
      {open && (
        <motion.div
          key="guest-name-backdrop"
          initial={{ opacity: 0 }}
          animate={{ opacity: 1 }}
          exit={{ opacity: 0 }}
          transition={{ duration: 0.2 }}
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-5 backdrop-blur-md"
          onClick={onClose}
        >
          <motion.form
            key="guest-name-card"
            initial={{ opacity: 0, scale: 0.92, y: 12 }}
            animate={{ opacity: 1, scale: 1, y: 0 }}
            exit={{ opacity: 0, scale: 0.94, y: 8 }}
            transition={{ type: 'spring', stiffness: 420, damping: 32 }}
            onSubmit={(e) => {
              e.preventDefault();
              if (!canSave) return;
              onSave(trimmed.slice(0, 24));
              onClose();
            }}
            onClick={(e) => e.stopPropagation()}
            className="w-full max-w-sm rounded-[26px] border border-white/12 bg-[#0d0d0f] p-5 shadow-2xl"
          >
            <div className="mb-3 flex items-center justify-between">
              <div className="flex items-center gap-2 text-white">
                <User className="h-4.5 w-4.5 text-[#fa2d48]" />
                <h2 className="text-[17px] font-bold tracking-[-0.02em]">Your Name</h2>
              </div>
              <motion.button
                type="button"
                whileTap={{ scale: 0.9 }}
                onClick={onClose}
                className="flex h-8 w-8 items-center justify-center rounded-full bg-[#1c1c1e] text-white/75"
                aria-label="Close"
              >
                <X className="h-4 w-4" />
              </motion.button>
            </div>
            <p className="mb-4 text-[13px] text-[#8e8e93]">
              Shown beside songs you add so everyone knows who&apos;s singing next.
            </p>
            <input
              type="text"
              maxLength={24}
              autoFocus
              required
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="Enter your name"
              className="w-full rounded-2xl bg-[#1c1c1e] px-4 py-3 text-[15px] text-white ring-1 ring-white/12 focus:outline-none focus:ring-2 focus:ring-white/60"
            />
            <motion.button
              type="submit"
              disabled={!canSave}
              whileTap={canSave ? { scale: 0.97 } : undefined}
              className="mt-4 w-full rounded-full bg-white py-3 text-[15px] font-semibold text-black transition disabled:opacity-30"
            >
              Save
            </motion.button>
          </motion.form>
        </motion.div>
      )}
    </AnimatePresence>
  );
}
