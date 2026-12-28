import { LruCache } from './lru.js';
import type { TrackDto } from './types.js';

const BREAKER_OPEN_MS = 30_000;

export class KaraokeServerClient {
  private readonly readyCache = new LruCache<boolean>(500, 2 * 60_000);
  private readonly pending = new Map<string, Promise<boolean>>();
  private breakerUntil = 0;
  private readonly baseUrl: string;
  private readonly token: string;

  constructor(baseUrl: string = process.env.KARAOKE_SERVER_URL ?? '', token: string = process.env.KARAOKE_API_TOKEN ?? '') {
    this.baseUrl = baseUrl.trim().replace(/\/+$/, '');
    this.token = token.trim();
  }

  get enabled(): boolean {
    return this.baseUrl.length > 0;
  }

  async isReady(videoId: string): Promise<boolean> {
    if (!this.enabled || !/^[A-Za-z0-9_-]{11}$/.test(videoId)) return false;
    // Circuit breaker: when the karaoke server is unreachable (common when
    // KARAOKE_SERVER_URL is set but that server is not running) fail fast
    // instead of paying a HEAD timeout per track on every request.
    if (Date.now() < this.breakerUntil) return false;
    const cached = this.readyCache.get(videoId);
    if (cached !== undefined) return cached;
    const inFlight = this.pending.get(videoId);
    if (inFlight) return inFlight;
    const promise = (async (): Promise<boolean> => {
      try {
        const headers: Record<string, string> = {};
        if (this.token) headers.Authorization = `Bearer ${this.token}`;
        const res = await fetch(`${this.baseUrl}/v1/stream/${encodeURIComponent(videoId)}`, {
          method: 'HEAD',
          headers,
          signal: AbortSignal.timeout(800),
        });
        const ready = res.ok;
        this.readyCache.set(videoId, ready);
        return ready;
      } catch {
        this.readyCache.set(videoId, false, 15_000);
        this.breakerUntil = Date.now() + BREAKER_OPEN_MS;
        return false;
      } finally {
        this.pending.delete(videoId);
      }
    })();
    this.pending.set(videoId, promise);
    return promise;
  }

  async annotateTracks<T extends TrackDto>(tracks: T[]): Promise<T[]> {
    if (!this.enabled || tracks.length === 0) return tracks;
    const subset = tracks.slice(0, 20);
    const checks = await Promise.all(subset.map((t) => this.isReady(t.videoId)));
    return tracks.map((t, i) => (i < checks.length && checks[i] ? { ...t, karaokeReady: true } : t));
  }
}
