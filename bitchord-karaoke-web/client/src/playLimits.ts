import type { TrackDto, TvStateSnapshot } from './types';

export interface PlayNextSummary {
  allowPlayNext: boolean;
  limit: number;
  used: number;
  pending: number;
  remaining: number;
  locked: boolean;
  videoIds: Set<string>;
}

export interface TrackLimitState {
  connected: boolean;
  allowPlayNext: boolean;
  playNextLimit: number;
  playNextUsed: number;
  playNextPending: number;
  playNextLocked: boolean;
  isNowPlaying: boolean;
  inUserQueue: boolean;
  inMyPlayNext: boolean;
  canAdd: boolean;
  addBlockedReason: string | null;
  canPlayNext: boolean;
  playNextBlockedReason: string | null;
}

export function getPlayNextSummary(
  state: TvStateSnapshot,
  myGuestId: string,
): PlayNextSummary {
  const mine = state.playNextStatus?.[myGuestId];
  const limit = Math.max(1, Math.min(5, mine?.limit ?? state.playNextLimit ?? 1));
  const used = mine?.used ?? 0;
  const pending = mine?.pending ?? 0;
  const locked = mine ? mine.locked : Boolean(state.playNextOwners?.[myGuestId]);
  const videoIds = new Set<string>(mine?.videoIds ?? []);
  if (videoIds.size === 0 && state.playNextOwners?.[myGuestId]) {
    videoIds.add(state.playNextOwners[myGuestId]);
  }
  return {
    allowPlayNext: state.allowPlayNext,
    limit,
    used,
    pending,
    remaining: locked ? 0 : Math.max(0, limit - used),
    locked,
    videoIds,
  };
}

export function evaluateTrackLimits(
  track: TrackDto | null,
  state: TvStateSnapshot,
  myGuestId: string,
): TrackLimitState {
  const summary = getPlayNextSummary(state, myGuestId);
  const videoId = track?.videoId ?? '';

  const isNowPlaying = Boolean(videoId && state.nowPlaying?.videoId === videoId);
  const inUserQueue = Boolean(
    videoId &&
      state.queue.some(
        (q) =>
          q.index > state.currentIndex &&
          q.tier === 'USER_QUEUE' &&
          q.videoId === videoId,
      ),
  );
  const inMyPlayNext = Boolean(videoId && summary.videoIds.has(videoId));

  let addBlockedReason: string | null = null;
  if (!state.connected) {
    addBlockedReason = 'BitChord TV is not connected right now.';
  } else if (isNowPlaying) {
    addBlockedReason = 'This song is already playing on TV.';
  } else if (inUserQueue) {
    addBlockedReason = 'This song is already in the queue.';
  }

  let playNextBlockedReason: string | null = addBlockedReason;
  if (!playNextBlockedReason) {
    if (!summary.allowPlayNext) {
      playNextBlockedReason = 'Play Next is turned off by the host.';
    } else if (inMyPlayNext) {
      playNextBlockedReason = 'This song is already in your Play Next queue.';
    } else if (summary.locked) {
      playNextBlockedReason =
        summary.limit <= 1
          ? 'You already have 1 Play Next song queued — wait until it finishes playing or remove it.'
          : `All ${summary.limit} Play Next slots used — wait until all finish playing before adding more.`;
    }
  }

  return {
    connected: state.connected,
    allowPlayNext: summary.allowPlayNext,
    playNextLimit: summary.limit,
    playNextUsed: summary.used,
    playNextPending: summary.pending,
    playNextLocked: summary.locked,
    isNowPlaying,
    inUserQueue,
    inMyPlayNext,
    canAdd: addBlockedReason === null,
    addBlockedReason,
    canPlayNext: playNextBlockedReason === null,
    playNextBlockedReason,
  };
}
