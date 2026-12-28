interface CacheEntry<T> {
  value: T;
  expiresAt: number;
}

/** Simple bounded TTL LRU cache with in-flight request coalescing and stale-while-revalidate support. */
export class LruCache<T> {
  private readonly map = new Map<string, CacheEntry<T>>();
  private readonly pending = new Map<string, Promise<T>>();

  constructor(
    private readonly maxEntries: number,
    private readonly ttlMs: number,
  ) {}

  private touch(key: string, entry: CacheEntry<T>): void {
    this.map.delete(key);
    this.map.set(key, entry);
  }

  get(key: string): T | undefined {
    const entry = this.map.get(key);
    if (!entry) return undefined;
    if (Date.now() > entry.expiresAt) {
      this.map.delete(key);
      return undefined;
    }
    this.touch(key, entry);
    return entry.value;
  }

  /** Returns a fresh or recently-expired value without dropping it (for stale-while-revalidate). */
  peekStale(key: string, maxStaleMs: number): { value: T; stale: boolean } | undefined {
    const entry = this.map.get(key);
    if (!entry) return undefined;
    const now = Date.now();
    if (now > entry.expiresAt + maxStaleMs) {
      this.map.delete(key);
      return undefined;
    }
    this.touch(key, entry);
    return { value: entry.value, stale: now > entry.expiresAt };
  }

  set(key: string, value: T, ttlOverrideMs?: number): void {
    if (this.map.has(key)) this.map.delete(key);
    this.map.set(key, {
      value,
      expiresAt: Date.now() + (ttlOverrideMs ?? this.ttlMs),
    });
    while (this.map.size > this.maxEntries) {
      const oldest = this.map.keys().next().value;
      if (oldest === undefined) break;
      this.map.delete(oldest);
    }
  }

  /** Concurrent callers for the same key share one fetcher invocation. */
  async fetchThrough(
    key: string,
    fetcher: () => Promise<T | undefined>,
    ttlOverrideMs?: number,
  ): Promise<T> {
    const cached = this.get(key);
    if (cached !== undefined) return cached;
    const inFlight = this.pending.get(key);
    if (inFlight) return inFlight;
    const promise = (async (): Promise<T> => {
      try {
        const value = await fetcher();
        if (value !== undefined) this.set(key, value, ttlOverrideMs);
        return value as T;
      } finally {
        this.pending.delete(key);
      }
    })();
    this.pending.set(key, promise);
    return promise;
  }

  /**
   * Serves a recently-expired value immediately while refreshing it in the
   * background; falls back to a coalesced fetch when nothing usable is cached.
   */
  async fetchThroughSWR(
    key: string,
    fetcher: () => Promise<T | undefined>,
    maxStaleMs: number,
    ttlOverrideMs?: number,
  ): Promise<T> {
    const peeked = this.peekStale(key, maxStaleMs);
    if (!peeked) return this.fetchThrough(key, fetcher, ttlOverrideMs);
    if (!peeked.stale) return peeked.value;
    // Fire-and-forget refresh; errors are swallowed so a background failure
    // never surfaces as an unhandled rejection or a failed request.
    void this.fetchThrough(key, fetcher, ttlOverrideMs).catch(() => undefined);
    return peeked.value;
  }

  has(key: string): boolean {
    return this.get(key) !== undefined;
  }

  delete(key: string): void {
    this.map.delete(key);
  }
}
