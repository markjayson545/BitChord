import { motion } from 'framer-motion';
import { ChevronRight, Mic2, Tv } from 'lucide-react';
import { getPlayNextSummary } from '../playLimits';
import { sizedThumb } from '../thumb';
import type { QueueItemDto, TrackDto, TvStateSnapshot } from '../types';
import { TrackRow } from './TrackRow';

interface QueueTabProps {
  state: TvStateSnapshot;
  myGuestId: string;
  onPreview: (track: TrackDto) => void;
  onRemoveOwn: (item: QueueItemDto) => void;
  onOpenNowPlaying: () => void;
}

/** Strictly read-only queue view styled in BitChord's dark palette (owners can remove their own upcoming songs). */
export function QueueTab({ state, myGuestId, onPreview, onRemoveOwn, onOpenNowPlaying }: QueueTabProps) {
  const upcoming: QueueItemDto[] = state.queue.filter(
    (item) => !item.isCurrent && item.index > state.currentIndex,
  );
  const userQueue = upcoming.filter((item) => item.tier === 'USER_QUEUE');
  const continuePlaying = upcoming.filter((item) => item.tier !== 'USER_QUEUE');
  const playNextSummary = getPlayNextSummary(state, myGuestId);

  return (
    <div className="space-y-6 pb-8">
      {/* Now Playing Card -> opens full-screen BitChord NowPlayingModal */}
      <motion.section
        initial={{ opacity: 0, y: 12 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.28, ease: [0.41, 0, 0.12, 0.99] }}
        className="px-2"
      >
        <div className="mb-2.5 flex items-center justify-between">
          <h2 className="text-[22px] font-bold tracking-[-0.025em] text-white">Now Playing</h2>
          <span className="inline-flex items-center gap-1.5 rounded-full bg-[#1c1c1e] px-2.5 py-1 text-[11px] font-medium text-white/75 ring-1 ring-white/10">
            <Tv className="h-3 w-3 text-[#fa2d48]" />
            {state.connected ? state.deviceName : 'Not Connected'}
          </span>
        </div>
        {state.nowPlaying ? (
          <motion.button
            type="button"
            whileTap={{ scale: 0.985 }}
            onClick={onOpenNowPlaying}
            className="flex w-full items-center gap-3.5 rounded-[22px] bg-[#1c1c1e]/85 p-3 text-left ring-1 ring-white/10 backdrop-blur-md transition hover:bg-[#1c1c1e]"
          >
            {state.nowPlaying.thumbnailUrl ? (
              <img
                src={sizedThumb(state.nowPlaying.thumbnailUrl, 128)}
                alt=""
                referrerPolicy="no-referrer"
                className="h-16 w-16 shrink-0 rounded-[12px] object-cover shadow-lg ring-1 ring-white/14"
                decoding="async"
              />
            ) : (
              <div className="flex h-16 w-16 shrink-0 items-center justify-center rounded-[12px] bg-white/10">
                <Mic2 className="h-6 w-6 text-white/40" />
              </div>
            )}
            <div className="min-w-0 flex-1">
              <div className="truncate text-[16px] font-bold tracking-[-0.015em] text-white">
                {state.nowPlaying.title}
              </div>
              <div className="truncate text-[14px] text-[#8e8e93]">
                {state.nowPlaying.artist}
              </div>
              <div className="mt-1.5 flex items-center gap-2 text-[11px] font-semibold text-white/80">
                <span>Open Player &amp; Lyrics</span>
                {state.karaokeActive && (
                  <span className="rounded-full bg-emerald-500/20 px-2 py-0.5 text-[10px] text-emerald-300">
                    Karaoke
                  </span>
                )}
              </div>
            </div>
            <ChevronRight className="h-4.5 w-4.5 shrink-0 text-white/35" />
          </motion.button>
        ) : (
          <div className="rounded-[22px] bg-[#1c1c1e]/60 px-4 py-6 text-center text-sm text-[#8e8e93] ring-1 ring-white/8">
            {state.connected
              ? 'Nothing playing yet. Add a song from Discover or Search!'
              : 'Connect your TV to start queuing songs.'}
          </div>
        )}
      </motion.section>

      {/* Play Next Quota Status Banner */}
      {playNextSummary.allowPlayNext && (playNextSummary.used > 0 || playNextSummary.limit > 1) && (
        <div className="px-2">
          <div
            className={`flex items-center justify-between gap-2 rounded-2xl px-3.5 py-2.5 text-xs ring-1 ${
              playNextSummary.locked
                ? 'bg-[#fa2d48]/14 text-[#ff9aa8] ring-[#fa2d48]/30'
                : 'bg-[#1c1c1e]/80 text-white/75 ring-white/10'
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

      {/* Up Next (User Requests) */}
      {userQueue.length > 0 && (
        <motion.section
          initial={{ opacity: 0, y: 12 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.3, delay: 0.06, ease: [0.41, 0, 0.12, 0.99] }}
          className="space-y-1.5"
        >
          <div className="px-2">
            <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">Up Next</h3>
            <p className="text-[12px] text-[#8e8e93]">
              Tap any song to preview before your turn
            </p>
          </div>
          {userQueue.map((item) => {
            const isMine = Boolean(item.ownerId && item.ownerId === myGuestId);
            return (
              <TrackRow
                key={`u-${item.index}-${item.videoId}`}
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
                onPreview={onPreview}
                onAdd={() => {}}
                onPlayNext={() => {}}
                onRemove={isMine ? () => onRemoveOwn(item) : undefined}
              />
            );
          })}
        </motion.section>
      )}

      {/* Playing Next */}
      <motion.section
        initial={{ opacity: 0, y: 12 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.3, delay: 0.12, ease: [0.41, 0, 0.12, 0.99] }}
        className="space-y-1.5"
      >
        <div className="px-2">
          <h3 className="text-[18px] font-bold tracking-[-0.02em] text-white">Playing Next</h3>
          <p className="text-[12px] text-[#8e8e93]">
            {upcoming.length === 0 ? 'Queue is empty — pick the next song!' : 'Plays automatically after requests'}
          </p>
        </div>
        {continuePlaying.map((item) => (
          <TrackRow
            key={`c-${item.index}-${item.videoId}`}
            track={item}
            allowPlayNext={false}
            readOnly
            onPreview={onPreview}
            onAdd={() => {}}
            onPlayNext={() => {}}
          />
        ))}
      </motion.section>
    </div>
  );
}
