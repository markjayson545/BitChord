import os from 'node:os';
import crypto from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { GuestDb, type GuestSessionRecord, type TrackOwnershipRecord } from './guestDb.js';
import {
  TvIncomingMessageSchema,
  type GuestOwnerControlRequest,
  type GuestPlayNextStatus,
  type TrackDto,
  type TvStateSnapshot,
} from './types.js';

interface WsLike {
  readonly readyState: number;
  send(data: string): void;
  close(code?: number, reason?: string): void;
  on(event: 'message', listener: (raw: Buffer | ArrayBuffer | Buffer[]) => void): unknown;
  on(event: 'close', listener: () => void): unknown;
}

const GENERIC_DEVICE_NAME_RE = /(sdk_|emulator|generic|x86|arm64|aosp|gphone|atv64|localhost)/i;
const OWNERSHIP_PRUNE_GRACE_MS = 60_000;
const PLAY_NEXT_CONFIRM_GRACE_MS = 5_000;

export function sanitizeDeviceName(raw?: string): string {
  const trimmed = (raw ?? '').trim();
  if (!trimmed || GENERIC_DEVICE_NAME_RE.test(trimmed)) {
    return 'BitChord TV';
  }
  return trimmed;
}

function extractHostname(hostHeader: string): string {
  const trimmed = hostHeader.trim().toLowerCase();
  if (trimmed.startsWith('[')) {
    const end = trimmed.indexOf(']');
    return end >= 0 ? trimmed.slice(1, end) : trimmed;
  }
  return trimmed.split(':')[0] ?? '';
}

function isLoopbackOrEmulatorHost(hostname: string): boolean {
  return (
    hostname === 'localhost' ||
    hostname === '0.0.0.0' ||
    hostname === '::1' ||
    hostname === '10.0.2.2' ||
    hostname.startsWith('127.')
  );
}

function scoreLanAddress(ip: string): number {
  if (ip.startsWith('192.168.56.')) return 3; // VirtualBox host-only
  if (ip.startsWith('192.168.')) return 10;
  if (ip.startsWith('10.0.2.')) return 1; // Android emulator NAT
  if (ip.startsWith('10.')) return 9;
  const parts = ip.split('.');
  const second = Number.parseInt(parts[1] ?? '', 10);
  if (ip.startsWith('172.') && second >= 16 && second <= 31) return 2; // Docker/WSL/Hyper-V bridge
  return 5;
}

export function resolveEffectiveLanUrl(
  defaultLanUrl: string,
  requestHost?: string,
  forwardedProto?: string,
): string {
  const override = process.env.PUBLIC_URL?.trim();
  if (override) return override.replace(/\/+$/, '');
  const host = (requestHost ?? '').trim();
  if (host) {
    const hostname = extractHostname(host);
    if (hostname && !isLoopbackOrEmulatorHost(hostname)) {
      const proto = (forwardedProto ?? '').split(',')[0]?.trim().toLowerCase() === 'https'
        ? 'https'
        : 'http';
      return `${proto}://${host}`;
    }
  }
  return defaultLanUrl;
}

export function detectLanUrl(port: number): string {
  const override = process.env.PUBLIC_URL?.trim();
  if (override) return override.replace(/\/+$/, '');
  const ifaces = os.networkInterfaces();
  let bestIp: string | null = null;
  let bestScore = -1;
  for (const entries of Object.values(ifaces)) {
    if (!entries) continue;
    for (const addr of entries) {
      if (addr.internal || addr.family !== 'IPv4') continue;
      const score = scoreLanAddress(addr.address);
      if (score > bestScore) {
        bestScore = score;
        bestIp = addr.address;
      }
    }
  }
  return bestIp ? `http://${bestIp}:${port}` : `http://localhost:${port}`;
}

interface PendingAck {
  resolve: (value: { ok: boolean; error?: string; queueIndex?: number }) => void;
  timer: NodeJS.Timeout;
}

export class EnqueueError extends Error {
  constructor(
    public readonly statusCode: number,
    message: string,
  ) {
    super(message);
  }
}

export class TvHub {
  private tvSocket: WsLike | null = null;
  private readonly guestSockets = new Set<WsLike>();
  private readonly pendingAcks = new Map<string, PendingAck>();
  private readonly rateLimits = new Map<string, number>();
  private readonly db: GuestDb;

  private state: TvStateSnapshot;
  private effectiveLanUrl: string;
  private stateReceivedAtMono = performance.now();
  private lastRecordedNowPlayingKey = '';
  private readonly rateLimitMs: number;

  constructor(
    public readonly lanUrl: string,
    rateLimitMs = 1500,
    db?: GuestDb,
  ) {
    this.rateLimitMs = rateLimitMs;
    this.effectiveLanUrl = lanUrl;
    this.db = db ?? new GuestDb(null);

    const lastQueue = this.db.getLastQueue();
    this.state = {
      connected: false,
      deviceName: lastQueue?.deviceName ? sanitizeDeviceName(lastQueue.deviceName) : 'BitChord TV',
      lanUrl,
      playing: false,
      buffering: false,
      active: Boolean(lastQueue?.nowPlaying),
      positionMs: 0,
      durationMs: lastQueue?.nowPlaying?.durationMs ?? 0,
      rate: 1,
      updatedAtMs: Date.now(),
      karaokeAvailable: false,
      karaokeActive: false,
      karaokeStatus: 'off',
      karaokeProgress: null,
      vocalLevel: 0.2,
      allowPlayNext: true,
      playNextLimit: 1,
      preferMusicOnly: true,
      guestCount: 0,
      nowPlaying: lastQueue?.nowPlaying ?? null,
      queue: lastQueue?.queue ?? [],
      currentIndex: lastQueue?.currentIndex ?? -1,
    };
  }

  createOrResumeSession(
    rawToken?: string | null,
    guestName?: string,
  ): { guestId: string; guestName: string; token: string; isNew: boolean } {
    const res = this.db.createOrResumeSession(rawToken, guestName);
    if (!res.isNew && guestName?.trim()) {
      this.broadcastState();
    }
    return {
      guestId: res.session.guestId,
      guestName: res.session.guestName,
      token: res.token,
      isNew: res.isNew,
    };
  }

  verifySessionToken(rawToken?: string | null): GuestSessionRecord | null {
    return this.db.verifyToken(rawToken);
  }

  isTokenProtectedGuest(guestId: string): boolean {
    return this.db.hasRegisteredSession(guestId);
  }

  registerGuest(guestId: string, guestName: string): { guestId: string; guestName: string } {
    const cleanId = guestId.trim().slice(0, 64);
    const cleanName = guestName.trim().slice(0, 24) || 'Guest';
    this.db.setGuestName(cleanId, cleanName);
    this.broadcastState();
    return { guestId: cleanId, guestName: cleanName };
  }

  getGuestProfile(guestId: string): { guestId: string; guestName: string | null } {
    const cleanId = guestId.trim().slice(0, 64);
    return { guestId: cleanId, guestName: this.db.getGuestName(cleanId) };
  }

  getGuestName(guestId: string): string | null {
    return this.db.getGuestName(guestId);
  }

  getGuestHistory(guestId: string, limit = 20): TrackDto[] {
    return this.db.getGuestHistory(guestId, limit);
  }

  getTopArtistsForGuest(guestId: string, limit = 4): string[] {
    return this.db.getTopArtistsForGuest(guestId, limit);
  }

  getRoomPopular(limit = 16): TrackDto[] {
    return this.db.getRoomPopular(limit);
  }

  private resolveOwner(videoId: string | undefined): TrackOwnershipRecord | undefined {
    if (!videoId) return undefined;
    const info = this.db.getOwnership(videoId);
    if (!info) return undefined;
    const currentName = this.db.getGuestName(info.ownerId);
    return currentName && currentName !== info.guestName
      ? { ...info, guestName: currentName }
      : info;
  }

  /**
   * Consume-all-first Play Next pruning:
   * - A Play Next song remains in `pending` while it is upcoming OR currently playing.
   * - It is only consumed once it leaves the live window (another song has started)
   *   or is explicitly removed via `remove_own`.
   * - `usedInCycle` resets to 0 ONLY when ALL pending Play Next songs for that guest
   *   have been consumed (pending.length === 0).
   */
  private prunePlayNext(
    queue = this.state.queue,
    currentIndex = this.state.currentIndex,
    nowPlayingId = this.state.nowPlaying?.videoId,
  ): void {
    const liveIds = new Set(
      queue.filter((q) => q.index >= currentIndex).map((q) => q.videoId),
    );
    if (nowPlayingId) liveIds.add(nowPlayingId);
    const now = Date.now();

    for (const [ownerId, tracker] of this.db.getAllPlayNextTrackers()) {
      let changed = false;
      const kept = tracker.pending.filter((entry) => {
        if (liveIds.has(entry.videoId)) {
          if (!entry.confirmedInLive) {
            entry.confirmedInLive = true;
            changed = true;
          }
          return true;
        }
        if (!entry.confirmedInLive && now - entry.createdAtMs <= PLAY_NEXT_CONFIRM_GRACE_MS) {
          return true;
        }
        changed = true;
        return false;
      });

      if (kept.length === 0) {
        this.db.deletePlayNextTracker(ownerId);
      } else if (changed) {
        this.db.setPlayNextTracker(ownerId, {
          usedInCycle: tracker.usedInCycle,
          pending: kept,
        });
      }
    }
  }

  /** Cheap accessor for hot request paths that only need the music-only flag. */
  getPreferMusicOnly(): boolean {
    return this.state.connected ? this.state.preferMusicOnly : true;
  }

  getState(): TvStateSnapshot {
    this.prunePlayNext();
    const elapsed =
      this.state.playing && !this.state.buffering
        ? Math.max(0, Math.round((performance.now() - this.stateReceivedAtMono) * this.state.rate))
        : 0;
    const extrapolatedPos =
      this.state.durationMs > 0
        ? Math.min(this.state.positionMs + elapsed, this.state.durationMs)
        : this.state.positionMs + elapsed;
    const nowOwner = this.resolveOwner(this.state.nowPlaying?.videoId);

    const limit = Math.max(1, Math.min(5, this.state.playNextLimit || 1));
    const playNextOwners: Record<string, string> = {};
    const playNextStatus: Record<string, GuestPlayNextStatus> = {};
    const pendingVideoByOwner = new Map<string, Set<string>>();

    for (const [ownerId, tracker] of this.db.getAllPlayNextTrackers()) {
      const videoIds = tracker.pending.map((p) => p.videoId);
      const locked = tracker.usedInCycle >= limit;
      playNextStatus[ownerId] = {
        used: tracker.usedInCycle,
        limit,
        pending: tracker.pending.length,
        locked,
        videoIds,
      };
      if (locked && videoIds.length > 0) {
        playNextOwners[ownerId] = videoIds[0];
      }
      pendingVideoByOwner.set(ownerId, new Set(videoIds));
    }

    return {
      ...this.state,
      playNextLimit: limit,
      preferMusicOnly: this.state.connected ? this.state.preferMusicOnly : true,
      lanUrl: this.effectiveLanUrl,
      positionMs: extrapolatedPos,
      updatedAtMs: Date.now(),
      guestCount: this.guestSockets.size,
      nowPlayingOwnerId: nowOwner?.ownerId,
      nowPlayingAddedBy: nowOwner?.guestName,
      playNextOwners,
      playNextStatus,
      queue: this.state.queue.map((item) => {
        const owner = this.resolveOwner(item.videoId);
        if (!owner) return item;
        const isPlayNext =
          item.index > this.state.currentIndex &&
          Boolean(pendingVideoByOwner.get(owner.ownerId)?.has(item.videoId));
        return {
          ...item,
          addedBy: item.addedBy ?? owner.guestName,
          ownerId: item.ownerId ?? owner.ownerId,
          ...(isPlayNext ? { isPlayNext: true } : {}),
        };
      }),
    };
  }

  attachTv(ws: WsLike, requestHost?: string, forwardedProto?: string): void {
    if (this.tvSocket && this.tvSocket !== ws) {
      try {
        this.tvSocket.close(1000, 'replaced');
      } catch {
        // ignore
      }
    }
    this.effectiveLanUrl = resolveEffectiveLanUrl(this.lanUrl, requestHost, forwardedProto);
    this.tvSocket = ws;
    this.state.connected = true;
    this.state.updatedAtMs = Date.now();
    this.sendJson(ws, {
      type: 'server_hello',
      lanUrl: this.effectiveLanUrl,
      guestCount: this.guestSockets.size,
    });
    this.broadcastState();

    ws.on('message', (raw) => {
      try {
        const parsedJson = JSON.parse(raw.toString());
        const msg = TvIncomingMessageSchema.safeParse(parsedJson);
        if (!msg.success) return;
        const data = msg.data;
        if (data.type === 'tv_hello') {
          this.state.deviceName = sanitizeDeviceName(data.deviceName);
          this.state.allowPlayNext = data.allowPlayNext;
          this.state.playNextLimit = data.playNextLimit;
          this.state.preferMusicOnly = data.preferMusicOnly;
          this.state.karaokeAvailable = data.karaokeAvailable;
          this.state.karaokeActive = data.karaokeActive;
          this.state.karaokeStatus = data.karaokeStatus;
          this.state.karaokeProgress = data.karaokeProgress ?? null;
          this.state.vocalLevel = data.vocalLevel;
          this.state.updatedAtMs = Date.now();
          this.stateReceivedAtMono = performance.now();
          this.broadcastState();
        } else if (data.type === 'tv_state') {
          this.state.deviceName = data.deviceName ? sanitizeDeviceName(data.deviceName) : this.state.deviceName;
          this.state.playing = data.playing;
          this.state.buffering = data.buffering;
          this.state.active = data.active;
          this.state.positionMs = data.positionMs;
          this.state.durationMs = data.durationMs;
          this.state.rate = data.rate;
          this.state.karaokeAvailable = data.karaokeAvailable;
          this.state.karaokeActive = data.karaokeActive;
          this.state.karaokeStatus = data.karaokeStatus;
          this.state.karaokeProgress = data.karaokeProgress ?? null;
          this.state.vocalLevel = data.vocalLevel;
          this.state.allowPlayNext = data.allowPlayNext;
          this.state.playNextLimit = data.playNextLimit;
          this.state.preferMusicOnly = data.preferMusicOnly;
          this.state.nowPlaying = data.nowPlaying;
          this.state.currentIndex = data.currentIndex;
          this.state.queue = data.queue;
          this.state.updatedAtMs = Date.now();
          this.stateReceivedAtMono = performance.now();

          if (data.queue.length > 0 || data.nowPlaying != null) {
            // Persist latest queue snapshot and prune only stale finished ownership.
            const liveIds = new Set(data.queue.map((q) => q.videoId));
            if (data.nowPlaying) liveIds.add(data.nowPlaying.videoId);
            const now = Date.now();
            let prunedAny = false;
            for (const [vid, info] of this.db.getAllOwnership()) {
              if (!liveIds.has(vid) && now - info.queuedAtMs > OWNERSHIP_PRUNE_GRACE_MS) {
                this.db.deleteOwnership(vid);
                prunedAny = true;
              }
            }
            if (prunedAny) this.db.flush();
            this.db.saveLastQueue({
              deviceName: this.state.deviceName,
              currentIndex: data.currentIndex,
              nowPlaying: data.nowPlaying,
              queue: data.queue,
              savedAtMs: now,
            });
            this.prunePlayNext(data.queue, data.currentIndex, data.nowPlaying?.videoId);

            if (data.nowPlaying?.videoId) {
              const npKey = `${data.currentIndex}:${data.nowPlaying.videoId}`;
              if (npKey !== this.lastRecordedNowPlayingKey) {
                this.lastRecordedNowPlayingKey = npKey;
                const owner = this.resolveOwner(data.nowPlaying.videoId);
                if (owner) {
                  this.db.recordGuestTrack(owner.ownerId, data.nowPlaying, 'sung');
                }
              }
            }
          }

          this.broadcastState();
        } else if (data.type === 'tv_queue_ack') {
          const pending = this.pendingAcks.get(data.requestId);
          if (pending) {
            clearTimeout(pending.timer);
            this.pendingAcks.delete(data.requestId);
            pending.resolve({ ok: data.ok, error: data.error, queueIndex: data.queueIndex });
          }
        }
      } catch {
        // Ignore malformed TV frames.
      }
    });

    ws.on('close', () => {
      if (this.tvSocket === ws) {
        this.tvSocket = null;
        this.state.connected = false;
        this.state.playing = false;
        this.state.preferMusicOnly = true;
        this.state.updatedAtMs = Date.now();
        // Keep DB ownership and Play Next trackers intact across TV reconnects!
        for (const [id, pending] of this.pendingAcks) {
          clearTimeout(pending.timer);
          pending.resolve({ ok: false, error: 'TV disconnected' });
          this.pendingAcks.delete(id);
        }
        this.broadcastState();
      }
    });
  }

  attachGuest(ws: WsLike): void {
    this.guestSockets.add(ws);
    this.sendJson(ws, { type: 'guest_state', state: this.getState() });
    this.notifyTvGuestCount();
    this.broadcastState();

    ws.on('close', () => {
      this.guestSockets.delete(ws);
      this.notifyTvGuestCount();
      this.broadcastState();
    });
  }

  /**
   * Strict karaoke-machine guest mutation: ONLY 'add' (Add to Queue) and 'next' (Play Next).
   * Play Next enforces the TV's `playNextLimit` (1–5) with strict consume-all-first reset.
   */
  async enqueue(
    action: 'add' | 'next',
    track: TrackDto,
    guestName: string,
    clientKey: string,
  ): Promise<{ ok: boolean; queueIndex?: number }> {
    if (!this.tvSocket || !this.state.connected) {
      throw new EnqueueError(503, 'BitChord TV is not connected right now.');
    }
    if (action === 'next' && !this.state.allowPlayNext) {
      throw new EnqueueError(403, 'Play Next is turned off by the host.');
    }

    if (this.state.nowPlaying?.videoId === track.videoId) {
      throw new EnqueueError(409, 'This song is already playing on TV.');
    }
    const alreadyInUserQueue = this.state.queue.some(
      (q) =>
        q.index > this.state.currentIndex &&
        q.tier === 'USER_QUEUE' &&
        q.videoId === track.videoId,
    );
    if (alreadyInUserQueue) {
      throw new EnqueueError(409, 'This song is already in the queue.');
    }

    const now = Date.now();
    const limit = Math.max(1, Math.min(5, this.state.playNextLimit || 1));

    if (action === 'next') {
      this.prunePlayNext();
      const tracker = this.db.getPlayNextTracker(clientKey) ?? { usedInCycle: 0, pending: [] };
      if (tracker.pending.some((p) => p.videoId === track.videoId)) {
        throw new EnqueueError(409, 'This song is already in your Play Next queue.');
      }
      if (tracker.usedInCycle >= limit) {
        throw new EnqueueError(
          409,
          limit === 1
            ? 'You can only have 1 Play Next song at a time. Wait until it finishes playing or remove it.'
            : `You have used all ${limit} Play Next songs. Wait until all of them finish playing before adding more.`,
        );
      }
    }

    const last = this.rateLimits.get(clientKey) ?? 0;
    if (this.rateLimitMs > 0 && now - last < this.rateLimitMs) {
      throw new EnqueueError(429, 'Easy! Wait a moment before adding another song.');
    }
    this.rateLimits.set(clientKey, now);
    if (this.rateLimits.size > 500) {
      const cutoff = now - Math.max(this.rateLimitMs * 10, 60_000);
      for (const [k, ts] of this.rateLimits) {
        if (ts < cutoff) this.rateLimits.delete(k);
      }
    }

    const requestId = crypto.randomUUID();
    const safeGuest =
      this.db.getGuestName(clientKey) ?? (guestName.trim().slice(0, 24) || 'Guest');
    this.db.setGuestName(clientKey, safeGuest);
    const prevOwnership = this.db.getOwnership(track.videoId);
    this.db.setOwnership(track.videoId, {
      ownerId: clientKey,
      guestName: safeGuest,
      isPlayNext: action === 'next',
      queuedAtMs: now,
    });

    const prevTracker =
      action === 'next' ? this.db.getPlayNextTracker(clientKey) : undefined;
    if (action === 'next') {
      const base = prevTracker
        ? { usedInCycle: prevTracker.usedInCycle, pending: [...prevTracker.pending] }
        : { usedInCycle: 0, pending: [] };
      this.db.setPlayNextTracker(clientKey, {
        usedInCycle: base.usedInCycle + 1,
        pending: [...base.pending, { videoId: track.videoId, confirmedInLive: false, createdAtMs: now }],
      });
    }

    const rollback = () => {
      if (prevOwnership) this.db.setOwnership(track.videoId, prevOwnership);
      else {
        this.db.deleteOwnership(track.videoId);
        this.db.flush();
      }
      if (action === 'next') {
        if (prevTracker) this.db.setPlayNextTracker(clientKey, prevTracker);
        else this.db.deletePlayNextTracker(clientKey);
      }
    };

    let ack: { ok: boolean; error?: string; queueIndex?: number };
    try {
      ack = await this.sendAndAwaitAck(requestId, {
        type: action === 'next' ? 'queue_next' : 'queue_add',
        requestId,
        guestName: safeGuest,
        track,
      });
    } catch (err) {
      rollback();
      throw err;
    }

    if (!ack.ok) {
      rollback();
      throw new EnqueueError(502, ack.error || 'Could not queue song on TV.');
    }
    this.db.recordGuestTrack(clientKey, track, 'queued');
    this.broadcastState();
    return { ok: true, queueIndex: ack.queueIndex };
  }

  /**
   * Owner-only song controls: ONLY the device (`guestId`) that queued a song may
   * play/pause, restart, skip (NO previous), adjust vocals, or remove its own upcoming request.
   */
  async ownerControl(req: GuestOwnerControlRequest & { guestId: string }): Promise<{ ok: boolean }> {
    if (!this.tvSocket || !this.state.connected) {
      throw new EnqueueError(503, 'BitChord TV is not connected right now.');
    }

    const liveState = this.getState();
    const requestId = crypto.randomUUID();

    if (req.action === 'remove_own') {
      if (!req.videoId) {
        throw new EnqueueError(400, 'Missing song identifier.');
      }
      const target = liveState.queue.find(
        (item) =>
          item.index > liveState.currentIndex &&
          item.videoId === req.videoId &&
          item.ownerId === req.guestId &&
          (req.index === undefined || item.index === req.index),
      );
      if (!target) {
        throw new EnqueueError(403, 'You can only remove songs that you queued.');
      }
      const ack = await this.sendAndAwaitAck(requestId, {
        type: 'owner_remove_queue',
        requestId,
        videoId: target.videoId,
        index: target.index,
      });
      if (!ack.ok) {
        throw new EnqueueError(502, ack.error || 'Could not remove song from queue.');
      }

      const tracker = this.db.getPlayNextTracker(req.guestId);
      if (tracker) {
        const nextPending = tracker.pending.filter((p) => p.videoId !== target.videoId);
        if (nextPending.length === 0) {
          this.db.deletePlayNextTracker(req.guestId);
        } else if (nextPending.length !== tracker.pending.length) {
          const limit = Math.max(1, Math.min(5, this.state.playNextLimit || 1));
          const nextUsed =
            tracker.usedInCycle < limit
              ? Math.max(nextPending.length, tracker.usedInCycle - 1)
              : tracker.usedInCycle;
          this.db.setPlayNextTracker(req.guestId, {
            usedInCycle: nextUsed,
            pending: nextPending,
          });
        }
      }
      this.state.queue = this.state.queue.filter(
        (item) => !(item.index === target.index && item.videoId === target.videoId),
      );
      this.db.deleteOwnership(target.videoId);
      this.db.flush();
      this.broadcastState();
      return { ok: true };
    }

    // All remaining controls apply strictly to the currently playing song owned by this device.
    if (!liveState.nowPlaying || liveState.nowPlayingOwnerId !== req.guestId) {
      throw new EnqueueError(403, 'Only the singer who queued this song can control it.');
    }

    let payload: Record<string, unknown>;
    switch (req.action) {
      case 'play_pause':
        payload = { type: 'owner_play_pause', requestId };
        break;
      case 'restart':
        payload = { type: 'owner_restart', requestId };
        break;
      case 'skip':
        payload = { type: 'owner_skip', requestId };
        break;
      case 'karaoke_toggle':
        if (!liveState.karaokeAvailable && !liveState.karaokeActive) {
          throw new EnqueueError(400, 'Karaoke is not available on this TV.');
        }
        payload = { type: 'owner_karaoke_toggle', requestId, enabled: Boolean(req.enabled) };
        break;
      case 'vocal_level': {
        if (!liveState.karaokeAvailable && !liveState.karaokeActive) {
          throw new EnqueueError(400, 'Karaoke is not available on this TV.');
        }
        const level = typeof req.level === 'number' ? Math.max(0, Math.min(1, req.level)) : 0.2;
        payload = { type: 'owner_vocal_level', requestId, level };
        break;
      }
    }

    const ack = await this.sendAndAwaitAck(requestId, payload);
    if (!ack.ok) {
      throw new EnqueueError(502, ack.error || 'TV could not complete that action.');
    }
    return { ok: true };
  }

  private async sendAndAwaitAck(
    requestId: string,
    payload: Record<string, unknown>,
  ): Promise<{ ok: boolean; error?: string; queueIndex?: number }> {
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        this.pendingAcks.delete(requestId);
        resolve({ ok: false, error: 'TV did not respond in time.' });
      }, 5000);
      this.pendingAcks.set(requestId, { resolve, timer });
      this.sendJson(this.tvSocket!, payload);
    });
  }

  private notifyTvGuestCount(): void {
    if (this.tvSocket && this.tvSocket.readyState === 1) {
      this.sendJson(this.tvSocket, {
        type: 'guest_count',
        guestCount: this.guestSockets.size,
      });
    }
  }

  private broadcastTimer: NodeJS.Timeout | null = null;

  private broadcastState(): void {
    // Coalesce bursts (TV player events + drift ticks) into one trailing
    // broadcast instead of serializing and fanning out on every message.
    if (this.broadcastTimer) return;
    this.broadcastTimer = setTimeout(() => {
      this.broadcastTimer = null;
      this.flushBroadcastState();
    }, 150);
    this.broadcastTimer.unref?.();
  }

  private flushBroadcastState(): void {
    const payload = JSON.stringify({ type: 'guest_state', state: this.getState() });
    for (const ws of this.guestSockets) {
      if (ws.readyState === 1) {
        try {
          ws.send(payload);
        } catch {
          // ignore
        }
      }
    }
  }

  private sendJson(ws: WsLike, data: unknown): void {
    if (ws.readyState !== 1) return;
    try {
      ws.send(JSON.stringify(data));
    } catch {
      // ignore
    }
  }
}
