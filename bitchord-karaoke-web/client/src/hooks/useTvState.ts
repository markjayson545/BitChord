import { useEffect, useState } from 'react';
import { fetchGuestState } from '../api';
import type { TvStateSnapshot } from '../types';

const INITIAL_STATE: TvStateSnapshot = {
  connected: false,
  deviceName: 'BitChord TV',
  lanUrl: '',
  playing: false,
  buffering: false,
  active: false,
  positionMs: 0,
  durationMs: 0,
  rate: 1,
  updatedAtMs: Date.now(),
  receivedAtMono: performance.now(),
  karaokeAvailable: false,
  karaokeActive: false,
  vocalLevel: 0.2,
  allowPlayNext: true,
  preferMusicOnly: true,
  guestCount: 0,
  nowPlaying: null,
  queue: [],
  currentIndex: -1,
};

export function useTvState(): TvStateSnapshot {
  const [state, setState] = useState<TvStateSnapshot>(INITIAL_STATE);

  useEffect(() => {
    let active = true;
    let ws: WebSocket | null = null;
    let retryTimer: number | null = null;

    const applySnapshot = (next: TvStateSnapshot) => {
      if (!active) return;
      setState({
        ...next,
        receivedAtMono: performance.now(),
      });
    };

    fetchGuestState()
      .then(applySnapshot)
      .catch(() => {
        // WS will retry automatically.
      });

    const connect = () => {
      if (!active) return;
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      ws = new WebSocket(`${proto}//${window.location.host}/ws/guest`);
      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg?.type === 'guest_state' && msg.state) {
            applySnapshot(msg.state);
          }
        } catch {
          // ignore
        }
      };
      ws.onclose = () => {
        if (!active) return;
        retryTimer = window.setTimeout(connect, 2000);
      };
      ws.onerror = () => {
        try {
          ws?.close();
        } catch {
          // ignore
        }
      };
    };

    connect();
    return () => {
      active = false;
      if (retryTimer !== null) window.clearTimeout(retryTimer);
      try {
        ws?.close();
      } catch {
        // ignore
      }
    };
  }, []);

  return state;
}

/**
 * Clock-skew-free 60fps interpolated playhead matching BitChord Connect's monotonic clock.
 * Always measures elapsed time from `performance.now() - state.receivedAtMono` instead of
 * subtracting wall clocks across devices.
 */
export function useLivePosition(state: TvStateSnapshot, enabled = true): number {
  const [pos, setPos] = useState(state.positionMs);

  useEffect(() => {
    if (!enabled) return;
    const anchorMono = state.receivedAtMono ?? performance.now();
    let raf = 0;
    const tick = () => {
      const elapsed =
        state.playing && !state.buffering
          ? Math.max(0, (performance.now() - anchorMono) * state.rate)
          : 0;
      const next = Math.max(0, state.positionMs + elapsed);
      setPos(state.durationMs > 0 ? Math.min(next, state.durationMs) : next);
      if (state.playing && !state.buffering) {
        raf = requestAnimationFrame(tick);
      }
    };
    tick();
    return () => cancelAnimationFrame(raf);
  }, [
    state.positionMs,
    state.durationMs,
    state.playing,
    state.buffering,
    state.receivedAtMono,
    state.rate,
    enabled,
  ]);

  return pos;
}
