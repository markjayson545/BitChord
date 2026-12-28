import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import type { QueueItemDto, TrackDto } from './types.js';

export interface GuestSessionRecord {
  guestId: string;
  tokenHash: string;
  guestName: string;
  createdAtMs: number;
  lastSeenAtMs: number;
}

export interface TrackOwnershipRecord {
  ownerId: string;
  guestName: string;
  isPlayNext: boolean;
  queuedAtMs: number;
}

export interface PendingPlayNextEntry {
  videoId: string;
  confirmedInLive: boolean;
  createdAtMs: number;
}

export interface GuestPlayNextTracker {
  usedInCycle: number;
  pending: PendingPlayNextEntry[];
}

export interface PersistedQueueSnapshot {
  deviceName?: string;
  currentIndex: number;
  nowPlaying: TrackDto | null;
  queue: QueueItemDto[];
  savedAtMs: number;
}

export interface GuestHistoryEntry {
  track: TrackDto;
  queuedCount: number;
  sungCount: number;
  lastPlayedAtMs: number;
}

export interface PopularTrackEntry {
  track: TrackDto;
  requestCount: number;
  sungCount: number;
  guestIds: string[];
  lastPlayedAtMs: number;
}

interface GuestDbData {
  version: 1;
  sessions: Record<string, GuestSessionRecord>;
  guestNames: Record<string, string>;
  ownership: Record<string, TrackOwnershipRecord>;
  playNextTrackers: Record<string, GuestPlayNextTracker>;
  lastQueue: PersistedQueueSnapshot | null;
  guestHistory: Record<string, GuestHistoryEntry[]>;
  popularTracks: Record<string, PopularTrackEntry>;
}

const MAX_HISTORY_PER_GUEST = 30;
const POPULAR_PRUNE_TRIGGER = 120;
const POPULAR_KEEP_COUNT = 100;

const GENERIC_ARTIST_LABELS = new Set([
  'song',
  'video',
  'album',
  'single',
  'ep',
  'playlist',
  'artist',
  'podcast',
  'unknown',
  'unknown artist',
]);

function mergeTrackMetadata(existing: TrackDto | undefined, incoming: TrackDto): TrackDto {
  if (!existing) return { ...incoming };
  return {
    ...existing,
    ...incoming,
    title: incoming.title || existing.title,
    artist:
      incoming.artist && !GENERIC_ARTIST_LABELS.has(incoming.artist.trim().toLowerCase())
        ? incoming.artist
        : existing.artist,
    album: incoming.album || existing.album,
    thumbnailUrl: incoming.thumbnailUrl || existing.thumbnailUrl,
    durationMs:
      incoming.durationMs && incoming.durationMs > 0 ? incoming.durationMs : existing.durationMs,
    durationText: incoming.durationText || existing.durationText,
  };
}

function popularScore(entry: PopularTrackEntry): number {
  return entry.sungCount * 3 + entry.requestCount * 2 + entry.guestIds.length * 2;
}

function emptyDb(): GuestDbData {
  return {
    version: 1,
    sessions: {},
    guestNames: {},
    ownership: {},
    playNextTrackers: {},
    lastQueue: null,
    guestHistory: {},
    popularTracks: {},
  };
}

export function hashGuestToken(token: string): string {
  return crypto.createHash('sha256').update(token).digest('hex');
}

/**
 * Lightweight, crash-safe local JSON database (zero native deps).
 * Persists guest session tokens (hashed), display names, queue ownership,
 * consume-all-first Play Next trackers, and the last known queue snapshot.
 * Pass `dbPath = null` for ephemeral in-memory mode (used by unit tests).
 */
export class GuestDb {
  private data: GuestDbData;
  private readonly tokenIndex = new Map<string, string>(); // tokenHash -> guestId
  private lastQueueSignature = '';

  constructor(private readonly dbPath: string | null = null) {
    this.data = this.loadFromDisk();
    this.rebuildTokenIndex();
    if (this.data.lastQueue) this.lastQueueSignature = GuestDb.queueSignature(this.data.lastQueue);
  }

  private static queueSignature(snapshot: PersistedQueueSnapshot): string {
    return JSON.stringify([
      snapshot.deviceName ?? '',
      snapshot.currentIndex,
      snapshot.nowPlaying?.videoId ?? '',
      snapshot.nowPlaying?.title ?? '',
      snapshot.queue.map((q) => [q.videoId, q.index, q.tier]),
    ]);
  }

  private loadFromDisk(): GuestDbData {
    if (!this.dbPath) return emptyDb();
    try {
      if (!fs.existsSync(this.dbPath)) return emptyDb();
      const raw = fs.readFileSync(this.dbPath, 'utf8');
      const parsed = JSON.parse(raw) as Partial<GuestDbData>;
      return {
        version: 1,
        sessions: parsed.sessions && typeof parsed.sessions === 'object' ? parsed.sessions : {},
        guestNames: parsed.guestNames && typeof parsed.guestNames === 'object' ? parsed.guestNames : {},
        ownership: parsed.ownership && typeof parsed.ownership === 'object' ? parsed.ownership : {},
        playNextTrackers:
          parsed.playNextTrackers && typeof parsed.playNextTrackers === 'object'
            ? parsed.playNextTrackers
            : {},
        lastQueue: parsed.lastQueue ?? null,
        guestHistory:
          parsed.guestHistory && typeof parsed.guestHistory === 'object' ? parsed.guestHistory : {},
        popularTracks:
          parsed.popularTracks && typeof parsed.popularTracks === 'object'
            ? parsed.popularTracks
            : {},
      };
    } catch {
      return emptyDb();
    }
  }

  private rebuildTokenIndex(): void {
    this.tokenIndex.clear();
    for (const [guestId, session] of Object.entries(this.data.sessions)) {
      if (session.tokenHash) {
        this.tokenIndex.set(session.tokenHash, guestId);
      }
    }
  }

  flush(): void {
    if (!this.dbPath) return;
    try {
      const dir = path.dirname(this.dbPath);
      fs.mkdirSync(dir, { recursive: true });
      const tmp = `${this.dbPath}.${process.pid}.${Date.now()}.tmp`;
      const serialized = JSON.stringify(this.data);
      fs.writeFileSync(tmp, serialized, 'utf8');
      try {
        fs.renameSync(tmp, this.dbPath);
      } catch {
        // Fallback overwrite on Windows if target is transiently held open.
        fs.writeFileSync(this.dbPath, serialized, 'utf8');
        try {
          fs.unlinkSync(tmp);
        } catch {
          // ignore
        }
      }
    } catch {
      // Never crash the server on a transient disk write failure.
    }
  }

  createOrResumeSession(
    rawToken?: string | null,
    guestName?: string,
  ): { session: GuestSessionRecord; token: string; isNew: boolean } {
    const cleanToken = (rawToken ?? '').trim();
    const cleanName = (guestName ?? '').trim().slice(0, 24);
    const now = Date.now();

    if (cleanToken.length >= 16) {
      const existing = this.verifyToken(cleanToken);
      if (existing) {
        existing.lastSeenAtMs = now;
        const nameChanged = Boolean(cleanName) && cleanName !== existing.guestName;
        if (nameChanged) {
          existing.guestName = cleanName;
          this.data.guestNames[existing.guestId] = cleanName;
          this.updateOwnerName(existing.guestId, cleanName, false);
          // Only persist when the name actually changed; a plain session
          // resume (every page load) otherwise rewrites the whole DB file.
          this.flush();
        }
        return { session: { ...existing }, token: cleanToken, isNew: false };
      }
    }

    const guestId = crypto.randomUUID();
    const token = crypto.randomBytes(24).toString('hex');
    const tokenHash = hashGuestToken(token);
    const session: GuestSessionRecord = {
      guestId,
      tokenHash,
      guestName: cleanName,
      createdAtMs: now,
      lastSeenAtMs: now,
    };
    this.data.sessions[guestId] = session;
    this.tokenIndex.set(tokenHash, guestId);
    if (cleanName) {
      this.data.guestNames[guestId] = cleanName;
    }
    this.flush();
    return { session: { ...session }, token, isNew: true };
  }

  verifyToken(rawToken?: string | null): GuestSessionRecord | null {
    const cleanToken = (rawToken ?? '').trim();
    if (!cleanToken) return null;
    const tokenHash = hashGuestToken(cleanToken);
    const guestId = this.tokenIndex.get(tokenHash);
    if (!guestId) return null;
    const session = this.data.sessions[guestId];
    if (!session) return null;
    const a = Buffer.from(session.tokenHash, 'hex');
    const b = Buffer.from(tokenHash, 'hex');
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) return null;
    return session;
  }

  hasRegisteredSession(guestId: string): boolean {
    return Object.prototype.hasOwnProperty.call(this.data.sessions, guestId);
  }

  getGuestName(guestId: string): string | null {
    return this.data.sessions[guestId]?.guestName || this.data.guestNames[guestId] || null;
  }

  setGuestName(guestId: string, guestName: string): void {
    const cleanName = guestName.trim().slice(0, 24);
    if (!cleanName) return;
    const nameChanged = this.data.guestNames[guestId] !== cleanName;
    this.data.guestNames[guestId] = cleanName;
    const session = this.data.sessions[guestId];
    if (session) {
      session.guestName = cleanName;
      session.lastSeenAtMs = Date.now();
    }
    const ownersChanged = this.updateOwnerName(guestId, cleanName, false);
    if (nameChanged || ownersChanged) this.flush();
  }

  getOwnership(videoId: string): TrackOwnershipRecord | undefined {
    return this.data.ownership[videoId];
  }

  setOwnership(videoId: string, record: TrackOwnershipRecord): void {
    this.data.ownership[videoId] = record;
    this.flush();
  }

  deleteOwnership(videoId: string): void {
    if (Object.prototype.hasOwnProperty.call(this.data.ownership, videoId)) {
      delete this.data.ownership[videoId];
    }
  }

  getAllOwnership(): Array<[string, TrackOwnershipRecord]> {
    return Object.entries(this.data.ownership);
  }

  updateOwnerName(ownerId: string, guestName: string, persist = true): boolean {
    let changed = false;
    for (const info of Object.values(this.data.ownership)) {
      if (info.ownerId === ownerId && info.guestName !== guestName) {
        info.guestName = guestName;
        changed = true;
      }
    }
    if (changed && persist) this.flush();
    return changed;
  }

  getPlayNextTracker(ownerId: string): GuestPlayNextTracker | undefined {
    return this.data.playNextTrackers[ownerId];
  }

  setPlayNextTracker(ownerId: string, tracker: GuestPlayNextTracker): void {
    this.data.playNextTrackers[ownerId] = tracker;
    this.flush();
  }

  deletePlayNextTracker(ownerId: string): void {
    if (Object.prototype.hasOwnProperty.call(this.data.playNextTrackers, ownerId)) {
      delete this.data.playNextTrackers[ownerId];
      this.flush();
    }
  }

  getAllPlayNextTrackers(): Array<[string, GuestPlayNextTracker]> {
    return Object.entries(this.data.playNextTrackers);
  }

  clearPlayNextTrackers(): void {
    if (Object.keys(this.data.playNextTrackers).length === 0) return;
    this.data.playNextTrackers = {};
    this.flush();
  }

  getLastQueue(): PersistedQueueSnapshot | null {
    return this.data.lastQueue;
  }

  saveLastQueue(snapshot: PersistedQueueSnapshot): void {
    const signature = GuestDb.queueSignature(snapshot);
    // TV state ticks arrive continuously; skip the synchronous whole-file
    // rewrite when the queue snapshot is unchanged.
    if (signature === this.lastQueueSignature && this.data.lastQueue) return;
    this.lastQueueSignature = signature;
    this.data.lastQueue = snapshot;
    this.flush();
  }

  recordGuestTrack(guestId: string, track: TrackDto, kind: 'queued' | 'sung'): void {
    const cleanId = guestId.trim();
    if (!cleanId || !track?.videoId) return;
    const now = Date.now();

    // Update per-guest history.
    const existingList = this.data.guestHistory[cleanId] ?? [];
    const idx = existingList.findIndex((entry) => entry.track.videoId === track.videoId);
    if (idx >= 0) {
      const current = existingList[idx];
      existingList[idx] = {
        track: mergeTrackMetadata(current.track, track),
        queuedCount: current.queuedCount + (kind === 'queued' ? 1 : 0),
        sungCount: current.sungCount + (kind === 'sung' ? 1 : 0),
        lastPlayedAtMs: now,
      };
    } else {
      existingList.push({
        track: mergeTrackMetadata(undefined, track),
        queuedCount: kind === 'queued' ? 1 : 0,
        sungCount: kind === 'sung' ? 1 : 0,
        lastPlayedAtMs: now,
      });
    }
    existingList.sort((a, b) => b.lastPlayedAtMs - a.lastPlayedAtMs);
    this.data.guestHistory[cleanId] = existingList.slice(0, MAX_HISTORY_PER_GUEST);

    // Update room-wide popular tracks.
    const existingPop = this.data.popularTracks[track.videoId];
    if (existingPop) {
      const guestSet = new Set(existingPop.guestIds);
      guestSet.add(cleanId);
      this.data.popularTracks[track.videoId] = {
        track: mergeTrackMetadata(existingPop.track, track),
        requestCount: existingPop.requestCount + (kind === 'queued' ? 1 : 0),
        sungCount: existingPop.sungCount + (kind === 'sung' ? 1 : 0),
        guestIds: Array.from(guestSet),
        lastPlayedAtMs: now,
      };
    } else {
      this.data.popularTracks[track.videoId] = {
        track: mergeTrackMetadata(undefined, track),
        requestCount: kind === 'queued' ? 1 : 0,
        sungCount: kind === 'sung' ? 1 : 0,
        guestIds: [cleanId],
        lastPlayedAtMs: now,
      };
    }

    const popEntries = Object.entries(this.data.popularTracks);
    if (popEntries.length > POPULAR_PRUNE_TRIGGER) {
      popEntries.sort(
        (a, b) => popularScore(b[1]) - popularScore(a[1]) || b[1].lastPlayedAtMs - a[1].lastPlayedAtMs,
      );
      this.data.popularTracks = Object.fromEntries(popEntries.slice(0, POPULAR_KEEP_COUNT));
    }

    this.flush();
  }

  getGuestHistory(guestId: string, limit = 20): TrackDto[] {
    const cleanId = guestId.trim();
    if (!cleanId) return [];
    const list = this.data.guestHistory[cleanId] ?? [];
    return list
      .slice()
      .sort((a, b) => b.lastPlayedAtMs - a.lastPlayedAtMs)
      .slice(0, limit)
      .map((entry) => ({ ...entry.track }));
  }

  getTopArtistsForGuest(guestId: string, limit = 4): string[] {
    const cleanId = guestId.trim();
    if (!cleanId) return [];
    const list = this.data.guestHistory[cleanId] ?? [];
    const scores = new Map<string, { label: string; score: number; lastMs: number }>();

    for (const entry of list) {
      const rawArtist = entry.track.artist?.trim() ?? '';
      if (!rawArtist) continue;
      const primary = rawArtist.split(/,| & | x | feat| ft\./i)[0]?.trim() ?? '';
      const key = primary.toLowerCase();
      if (!primary || GENERIC_ARTIST_LABELS.has(key)) continue;
      const weight = entry.sungCount * 3 + entry.queuedCount * 2;
      const prev = scores.get(key);
      if (prev) {
        prev.score += weight;
        if (entry.lastPlayedAtMs > prev.lastMs) {
          prev.lastMs = entry.lastPlayedAtMs;
          prev.label = primary;
        }
      } else {
        scores.set(key, { label: primary, score: weight, lastMs: entry.lastPlayedAtMs });
      }
    }

    return Array.from(scores.values())
      .sort((a, b) => b.score - a.score || b.lastMs - a.lastMs)
      .slice(0, limit)
      .map((v) => v.label);
  }

  getRoomPopular(limit = 16): TrackDto[] {
    return Object.values(this.data.popularTracks)
      .sort((a, b) => popularScore(b) - popularScore(a) || b.lastPlayedAtMs - a.lastPlayedAtMs)
      .slice(0, limit)
      .map((entry) => ({ ...entry.track }));
  }
}
