import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { describe, expect, it, vi, afterEach } from 'vitest';
import { WebSocket } from 'ws';
import { GuestDb } from '../guestDb.js';
import {
  artistFromSubtitle,
  mergeSuggestionStations,
  parseTwoRowItem,
  pickPlaylistSuggestions,
  suggestionNameKey,
} from '../innertube.js';
import {
  LyricsService,
  artistForLyricsSearch,
  forLyricsSearch,
  matchesBodyDuration,
  matchesLyricSpan,
  matchesTrackCandidate,
  parseLrcLyrics,
  parseLyricsPlusResponse,
  parseLyricsQuery,
  parseTtmlDocument,
  parseTtmlLyrics,
  pickBestLrcLibHit,
} from '../lyrics.js';
import { buildServer } from '../server.js';
import { cleanSearchTerm, isAllowedPreviewAudioUrl, isValidVideoId, trimToCompleteFmp4 } from '../preview.js';
import type { TrackDto } from '../types.js';
import { TvHub, resolveEffectiveLanUrl, sanitizeDeviceName } from '../tvHub.js';

const makeTrack = (videoId: string, title: string, artist: string, extra: Partial<TrackDto> = {}): TrackDto => ({
  videoId,
  title,
  artist,
  ...extra,
});

describe('BitChord PlaylistSuggestions port', () => {
  it('normalizes title|artist keys consistently', () => {
    expect(suggestionNameKey(makeTrack('12345678901', 'Beautiful (feat. Colby)', 'Akon, Kardinal'))).toBe(
      'beautiful|akon',
    );
    expect(suggestionNameKey(makeTrack('12345678902', 'Hello [Live]', 'Adele & Friends'))).toBe(
      'hello|adele',
    );
  });

  it('round-robin merges radio stations, skips videos/podcasts, and deduplicates by id and title|artist', () => {
    const queue = [makeTrack('aaaaaaaaaaa', 'Song A', 'Artist A')];
    const station1 = [
      makeTrack('aaaaaaaaaaa', 'Song A', 'Artist A'), // duplicate id
      makeTrack('bbbbbbbbbbb', 'Song B (Remaster)', 'Artist B'),
      makeTrack('ccccccccccc', 'Video Track', 'Artist V', { isVideo: true }),
      makeTrack('ddddddddddd', 'Song D', 'Artist D'),
    ];
    const station2 = [
      makeTrack('eeeeeeeeeee', 'Song B', 'Artist B, Someone'), // duplicate normalized name
      makeTrack('fffffffffff', 'Podcast Ep', 'Host', { isPodcast: true }),
      makeTrack('ggggggggggg', 'Song G', 'Artist G'),
    ];
    const merged = mergeSuggestionStations([station1, station2], queue, 10);
    // i=0: station1[0] skipped (dup id), station2[0] (eeeeeeeeeee) picked;
    // i=1: station1[1] skipped (dup title|artist), station2[1] skipped (podcast);
    // i=2: station1[2] skipped (video), station2[2] (ggggggggggg) picked;
    // i=3: station1[3] (ddddddddddd) picked.
    expect(merged.map((t) => t.videoId)).toEqual(['eeeeeeeeeee', 'ggggggggggg', 'ddddddddddd']);
  });

  it('seeds from newest playable track plus up to 2 earlier tracks', async () => {
    const queue = [
      makeTrack('11111111111', 'First', 'A'),
      makeTrack('22222222222', 'Second', 'B'),
      makeTrack('33333333333', 'Third', 'C'),
      makeTrack('44444444444', 'Newest', 'D'),
      makeTrack('local_file', 'Local', 'E'), // ignored (not 11 chars)
    ];
    const radioFn = vi.fn(async (vid: string) => [
      makeTrack(`rec${vid.slice(0, 8)}`, `Rec for ${vid}`, `Artist ${vid}`),
    ]);
    const out = await pickPlaylistSuggestions(queue, radioFn, () => 0.1, 10);
    expect(radioFn).toHaveBeenCalledTimes(3);
    expect(radioFn.mock.calls[0][0]).toBe('44444444444');
    expect(out).toHaveLength(3);
  });
});

describe('Lyrics parsers', () => {
  it('parses LyricsPlus syllable arrays into words', () => {
    const parsed = parseLyricsPlusResponse({
      lyrics: [
        {
          time: 1000,
          duration: 1500,
          syllabus: [
            { text: 'Hel', time: 1000, duration: 300 },
            { text: 'lo', time: 1300, duration: 200 },
            { text: ' world', time: 1600, duration: 500 },
          ],
        },
      ],
    });
    expect(parsed).toHaveLength(1);
    expect(parsed[0].text).toBe('Hello world');
    expect(parsed[0].words).toEqual([
      { startMs: 1000, endMs: 1500, text: 'Hello' },
      { startMs: 1600, endMs: 2100, text: 'world' },
    ]);

    const trailing = parseLyricsPlusResponse({
      lyrics: [
        {
          time: 1000,
          duration: 2000,
          syllabus: [
            { text: 'This ', time: 1000, duration: 250 },
            { text: 'hit, ', time: 1250, duration: 250 },
            { text: 'that ', time: 1500, duration: 250 },
            { text: 'ice ', time: 1750, duration: 250 },
            { text: 'cold', time: 2000, duration: 400 },
          ],
        },
      ],
    });
    expect(trailing[0].text).toBe('This hit, that ice cold');
    expect(trailing[0].words?.map((w) => w.text)).toEqual(['This', 'hit,', 'that', 'ice', 'cold']);
  });

  it('parses TTML syllable spans and background vocals', () => {
    const ttml = `<tt><body><div>
      <p begin="00:01.000" end="00:03.500"><span begin="00:01.000" end="00:01.500">Sing</span> <span begin="00:01.600" end="00:02.400">along</span></p>
      <p begin="00:04.000" end="00:05.000" ttm:role="x-bg">oh yeah</p>
    </div></body></tt>`;
    const parsed = parseTtmlLyrics(ttml);
    expect(parsed).toHaveLength(2);
    expect(parsed[0].text).toBe('Sing along');
    expect(parsed[0].words).toHaveLength(2);
    expect(parsed[1].isBackground).toBe(true);
    expect(parsed[1].timeMs).toBe(4000);
  });

  it('parses LRC timestamps sorted with endTimeMs', () => {
    const parsed = parseLrcLyrics('[00:12.50]First line\n[00:18.00]Second line\n[00:05.25]Intro');
    expect(parsed.map((l) => l.text)).toEqual(['Intro', 'First line', 'Second line']);
    expect(parsed[0].timeMs).toBe(5250);
    expect(parsed[0].endTimeMs).toBe(12500);
  });

  it('cleans featuring credits and upload tags while preserving edition qualifiers', () => {
    expect(forLyricsSearch('Beauty And A Beat (feat. Nicki Minaj)')).toBe('Beauty And A Beat');
    expect(forLyricsSearch('California Gurls [Official Video]')).toBe('California Gurls');
    expect(forLyricsSearch('Song Name feat. Guest Artist')).toBe('Song Name');
    expect(forLyricsSearch('Song Name (Acoustic)')).toBe('Song Name (Acoustic)');
    expect(forLyricsSearch('Song Name (Remix)')).toBe('Song Name (Remix)');
    expect(forLyricsSearch("Bad Blood feat. Kendrick Lamar (Taylor's Version)")).toBe("Bad Blood (Taylor's Version)");
    expect(artistForLyricsSearch('Justin Bieber - Topic')).toBe('Justin Bieber');
  });

  it('parses structured query variants without losing featured artists', () => {
    const q = parseLyricsQuery("Bad Blood (feat. Kendrick Lamar) (Taylor's Version) [Official Video]", 'Taylor Swift - Topic');
    expect(q.uploadCleanedTitle).toBe("Bad Blood (feat. Kendrick Lamar) (Taylor's Version)");
    expect(q.strippedTitle).toBe("Bad Blood (Taylor's Version)");
    expect(q.featuredArtists).toEqual(['Kendrick Lamar']);
    expect(q.fullArtist).toBe('Taylor Swift, Kendrick Lamar');
    expect(q.queryVariants).toEqual([
      { title: "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", artist: 'Taylor Swift' },
      { title: "Bad Blood (Taylor's Version)", artist: 'Taylor Swift, Kendrick Lamar' },
    ]);
  });

  it('extracts TTML body duration and rejects mismatched cuts and span overflows', () => {
    const doc = parseTtmlDocument(
      `<tt><body dur="3:31.000"><div><p begin="0:01.000" end="0:03.000">Line</p></div></body></tt>`,
    );
    expect(doc.bodyDurationMs).toBe(211_000);
    expect(matchesBodyDuration(doc.bodyDurationMs, 200_000)).toBe(false);
    expect(matchesBodyDuration(doc.bodyDurationMs, 211_000)).toBe(true);
    expect(matchesLyricSpan([{ timeMs: 210_000, text: 'Late' }], 200_000)).toBe(false);
    expect(matchesLyricSpan([{ timeMs: 190_000, text: 'Ok' }], 200_000)).toBe(true);
  });

  it('matches featured cuts, isolates editions, and validates LRCLIB candidates', () => {
    const badBlood = parseLyricsQuery("Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift');
    const solo = { trackName: "Bad Blood (Taylor's Version)", artistName: 'Taylor Swift', duration: 211, syncedLyrics: '[00:01.00]solo' };
    const feat = { trackName: "Bad Blood (Taylor's Version)", artistName: 'Taylor Swift, Kendrick Lamar', duration: 200, syncedLyrics: '[00:01.00]feat' };
    expect(matchesTrackCandidate({ title: solo.trackName, artist: solo.artistName, durationSec: solo.duration }, badBlood, 200_000)).toBe(false);
    expect(matchesTrackCandidate({ title: feat.trackName, artist: feat.artistName, durationSec: feat.duration }, badBlood, 200_000)).toBe(true);
    expect(pickBestLrcLibHit([solo], badBlood, 200_000)).toBeNull();
    expect(pickBestLrcLibHit([solo, feat], badBlood, 200_000)).toBe(feat);

    const soloQuery = parseLyricsQuery("Bad Blood (Taylor's Version)", 'Taylor Swift');
    expect(matchesTrackCandidate({ title: "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", artist: 'Taylor Swift', durationSec: 200 }, soloQuery, 211_000)).toBe(false);
    expect(matchesTrackCandidate({ title: 'Bad Blood (Radio Version)', artist: 'Taylor Swift', durationSec: 211 }, soloQuery, 211_000)).toBe(false);
    expect(matchesTrackCandidate({ title: 'Bad Blood (Japanese Ver.)', artist: 'Taylor Swift', durationSec: 211 }, soloQuery, 211_000)).toBe(false);
    expect(matchesTrackCandidate({ title: 'Bad Blood (Clean Version)', artist: 'Taylor Swift', durationSec: 211 }, soloQuery, 211_000)).toBe(false);
    expect(matchesTrackCandidate({ title: 'Bad Blood (10 Minute Version)', artist: 'Taylor Swift', durationSec: 211 }, soloQuery, 211_000)).toBe(false);
    expect(matchesTrackCandidate({ title: 'Bad Blood (Mixed)', artist: 'Taylor Swift', durationSec: 211 }, soloQuery, 211_000)).toBe(false);

    const levitating = parseLyricsQuery('Levitating (feat. DaBaby)', 'Dua Lipa');
    expect(matchesTrackCandidate({ title: 'Levitating', artist: 'Dua Lipa', durationSec: 203 }, levitating, 203_000)).toBe(false);

    const dracula = parseLyricsQuery('Dracula (feat. JENNIE)', 'Tame Impala');
    expect(matchesTrackCandidate({ title: 'Dracula', artist: 'Tame Impala, JENNIE', durationSec: 205 }, dracula, 205_000)).toBe(true);

    const tumHiHo = parseLyricsQuery('Tum Hi Ho', 'Mithoon, Arijit Singh');
    expect(matchesTrackCandidate({ title: 'Tum Hi Ho (From "Aashiqui 2")', artist: 'Arijit Singh', durationSec: 262 }, tumHiHo, 262_000)).toBe(true);
  });

  it('routes music videos strictly to video captions without calling studio providers', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('studio provider must not be called'));
    const captions = vi.fn().mockResolvedValue([{ timeMs: 1200, endTimeMs: 3200, text: 'Video caption line' }]);
    const lyricsTab = vi.fn().mockResolvedValue([{ timeMs: 500, text: 'Should not run' }]);
    const svc = new LyricsService({ captions, lyrics: lyricsTab } as any);
    try {
      const res = await svc.lookup({
        videoId: 'dQw4w9WgXcQ',
        title: "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)",
        artist: 'Taylor Swift',
        durationMs: 245_000,
        isVideo: true,
      });
      expect(res.source).toBe('YouTube captions');
      expect(res.syncType).toBe('line');
      expect(captions).toHaveBeenCalledWith('dQw4w9WgXcQ');
      expect(lyricsTab).not.toHaveBeenCalled();
      expect(fetchSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
    }
  });
});

describe('Strict karaoke-machine guest API & TV WebSocket hub', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.();
    }
  });

  it('allows only add/next, enforces allowPlayNext, rate-limits, and 404s admin/transport routes', async () => {
    const hub = new TvHub('http://127.0.0.1:0', 100);
    const { app } = await buildServer({ hub, port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    // Admin/transport endpoints must not exist.
    for (const forbidden of [
      '/api/guest/pause',
      '/api/guest/play',
      '/api/guest/skip',
      '/api/guest/next',
      '/api/guest/prev',
      '/api/guest/seek',
      '/api/guest/volume',
      '/api/guest/remove',
      '/api/guest/clear',
    ]) {
      const res = await fetch(`${address}${forbidden}`, { method: 'POST' });
      expect(res.status, `Expected ${forbidden} to return 404`).toBe(404);
    }

    // Without TV connected, queue endpoints return 503.
    const song = makeTrack('dQw4w9WgXcQ', 'Never Gonna Give You Up', 'Rick Astley');
    const offlineRes = await fetch(`${address}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song, guestName: 'Alice', guestId: 'g1' }),
    });
    expect(offlineRes.status).toBe(503);

    // Connect mock TV over WebSocket.
    const wsUrl = address.replace('http://', 'ws://') + '/ws/tv';
    const tvWs = new WebSocket(wsUrl);
    cleanups.push(() => new Promise<void>((r) => { tvWs.close(); r(); }));
    const received: any[] = [];
    await new Promise<void>((resolve) => {
      tvWs.on('open', () => {
        tvWs.send(JSON.stringify({ type: 'tv_hello', deviceName: 'Living Room TV', allowPlayNext: true }));
        resolve();
      });
      tvWs.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        received.push(msg);
        if (msg.type === 'queue_add' || msg.type === 'queue_next') {
          tvWs.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true, queueIndex: 1 }));
        }
      });
    });

    // Wait briefly for server to process tv_hello.
    await new Promise((r) => setTimeout(r, 40));

    const addRes = await fetch(`${address}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song, guestName: 'Alice', guestId: 'g1' }),
    });
    expect(addRes.status).toBe(200);
    expect(received.some((m) => m.type === 'queue_add' && m.guestName === 'Alice')).toBe(true);

    // Immediate second request from same guest is rate-limited (429).
    const spamRes = await fetch(`${address}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song, guestName: 'Alice', guestId: 'g1' }),
    });
    expect(spamRes.status).toBe(429);

    // After cooldown, Play Next succeeds.
    await new Promise((r) => setTimeout(r, 120));
    const nextRes = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song, guestName: 'Bob', guestId: 'g2' }),
    });
    expect(nextRes.status).toBe(200);
    expect(received.some((m) => m.type === 'queue_next' && m.guestName === 'Bob')).toBe(true);

    // When host disables allowPlayNext, /queue/next returns 403.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 200000,
        allowPlayNext: false,
        nowPlaying: song,
        queue: [],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const blockedRes = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song, guestName: 'Cara', guestId: 'g3' }),
    });
    expect(blockedRes.status).toBe(403);
  });

  it('validates preview audio proxy allowlist and enforces 400/403', async () => {
    expect(isAllowedPreviewAudioUrl('https://audio-ssl.itunes.apple.com/itunes-assets/test.m4a')).toBe(true);
    expect(isAllowedPreviewAudioUrl('https://is1-ssl.mzstatic.com/preview.m4a')).toBe(true);
    expect(isAllowedPreviewAudioUrl('https://cdns-preview-a.dzcdn.net/stream/c-123.mp3')).toBe(true);
    expect(isAllowedPreviewAudioUrl('https://e-cdns-preview-f.dzcdn.net/stream/c-456.mp3')).toBe(true);
    expect(isAllowedPreviewAudioUrl('https://cdnt-preview.dzcdn.net/api/1/1/a.mp3')).toBe(true);

    expect(isAllowedPreviewAudioUrl('http://audio-ssl.itunes.apple.com/test.m4a')).toBe(false);
    expect(isAllowedPreviewAudioUrl('https://user:pass@audio-ssl.itunes.apple.com/test.m4a')).toBe(false);
    expect(isAllowedPreviewAudioUrl('http://127.0.0.1:8765/secret')).toBe(false);
    expect(isAllowedPreviewAudioUrl('https://evil.example.com/a.mp3')).toBe(false);

    expect(cleanSearchTerm('Blinding Lights (Official Video) [4K]')).toBe('Blinding Lights');
    expect(cleanSearchTerm('The Weeknd - Topic')).toBe('The Weeknd');

    const { app } = await buildServer({ port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    const missing = await fetch(`${address}/api/guest/preview/audio`);
    expect(missing.status).toBe(400);

    const localBlocked = await fetch(
      `${address}/api/guest/preview/audio?url=${encodeURIComponent('http://127.0.0.1:8765/secret')}`,
    );
    expect(localBlocked.status).toBe(403);

    const evilBlocked = await fetch(
      `${address}/api/guest/preview/audio?url=${encodeURIComponent('https://evil.example.com/a.mp3')}`,
    );
    expect(evilBlocked.status).toBe(403);
  });

  it('sanitizes generic/emulator TV device names', () => {
    expect(sanitizeDeviceName('sdk_google_atv64_x86_64')).toBe('BitChord TV');
    expect(sanitizeDeviceName('emulator-5554')).toBe('BitChord TV');
    expect(sanitizeDeviceName('   ')).toBe('BitChord TV');
    expect(sanitizeDeviceName('Living Room TV')).toBe('Living Room TV');
  });

  it('prefers real LAN Host header over Docker/localhost default URL', () => {
    expect(resolveEffectiveLanUrl('http://172.17.0.2:8766', '192.168.1.50:8766')).toBe(
      'http://192.168.1.50:8766',
    );
    expect(resolveEffectiveLanUrl('http://localhost:8766', '192.168.1.50:8766', 'https')).toBe(
      'https://192.168.1.50:8766',
    );
    expect(resolveEffectiveLanUrl('http://192.168.1.50:8766', 'localhost:8766')).toBe(
      'http://192.168.1.50:8766',
    );
    expect(resolveEffectiveLanUrl('http://192.168.1.50:8766', '10.0.2.2:8766')).toBe(
      'http://192.168.1.50:8766',
    );
  });

  it('validates YouTube video IDs on preview stream endpoint', async () => {
    expect(isValidVideoId('xwPgWT-bgLE')).toBe(true);
    expect(isValidVideoId('dQw4w9WgXcQ')).toBe(true);
    expect(isValidVideoId('short')).toBe(false);
    expect(isValidVideoId('../etc/pass')).toBe(false);
    expect(isValidVideoId('http://evil')).toBe(false);

    const { app } = await buildServer({ port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    for (const bad of ['', 'short', '../etc/passwd', 'http://evil.com']) {
      const res = await fetch(
        `${address}/api/guest/preview/stream?videoId=${encodeURIComponent(bad)}`,
      );
      expect(res.status).toBe(400);
    }

    // Verify trimToCompleteFmp4 drops a trailing truncated mdat box cleanly.
    const box = (type: string, payloadLen: number) => {
      const b = Buffer.alloc(8 + payloadLen);
      b.writeUInt32BE(8 + payloadLen, 0);
      b.write(type, 4, 4, 'ascii');
      return b;
    };
    const truncated = Buffer.alloc(16);
    truncated.writeUInt32BE(200, 0);
    truncated.write('mdat', 4, 4, 'ascii');
    const complete = Buffer.concat([box('ftyp', 4), box('moov', 4), box('mdat', 8)]);
    const trimmed = trimToCompleteFmp4(Buffer.concat([complete, truncated]));
    expect(trimmed.length).toBe(complete.length);
  });

  it('ties guest names to device IDs and enforces owner-only controls (no previous)', async () => {
    const hub = new TvHub('http://127.0.0.1:0', 0);
    const { app } = await buildServer({ hub, port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    const profRes = await fetch(`${address}/api/guest/profile`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ guestId: 'device-alice', guestName: 'Alice' }),
    });
    expect(profRes.status).toBe(200);
    const getProf = await (await fetch(`${address}/api/guest/profile?guestId=device-alice`)).json();
    expect(getProf.guestName).toBe('Alice');

    const songNow = makeTrack('11111111111', 'Now Song', 'Artist A');
    const songNext = makeTrack('22222222222', 'Queued Song', 'Artist B');

    const wsUrl = address.replace('http://', 'ws://') + '/ws/tv';
    const tvWs = new WebSocket(wsUrl);
    cleanups.push(() => new Promise<void>((r) => { tvWs.close(); r(); }));
    const received: any[] = [];
    await new Promise<void>((resolve) => {
      tvWs.on('open', () => {
        tvWs.send(
          JSON.stringify({
            type: 'tv_hello',
            deviceName: 'Living Room TV',
            allowPlayNext: true,
            karaokeAvailable: true,
            karaokeActive: true,
            vocalLevel: 0.2,
          }),
        );
        resolve();
      });
      tvWs.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        received.push(msg);
        if (msg.requestId) {
          tvWs.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true }));
        }
      });
    });
    await new Promise((r) => setTimeout(r, 40));

    await fetch(`${address}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: songNow, guestName: 'Alice', guestId: 'device-alice' }),
    });
    await fetch(`${address}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: songNext, guestName: 'Alice', guestId: 'device-alice' }),
    });

    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 5000,
        durationMs: 180000,
        karaokeAvailable: true,
        karaokeActive: true,
        vocalLevel: 0.2,
        currentIndex: 0,
        nowPlaying: songNow,
        queue: [
          { ...songNow, index: 0, tier: 'USER_QUEUE', isCurrent: true },
          { ...songNext, index: 1, tier: 'USER_QUEUE', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));

    const bobSkip = await fetch(`${address}/api/guest/owner/control`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ guestId: 'device-bob', action: 'skip' }),
    });
    expect(bobSkip.status).toBe(403);

    const bobRemove = await fetch(`${address}/api/guest/owner/control`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        guestId: 'device-bob',
        action: 'remove_own',
        videoId: songNext.videoId,
        index: 1,
      }),
    });
    expect(bobRemove.status).toBe(403);

    const alicePrev = await fetch(`${address}/api/guest/owner/control`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ guestId: 'device-alice', action: 'previous' }),
    });
    expect(alicePrev.status).toBe(400);

    for (const body of [
      { guestId: 'device-alice', action: 'play_pause' },
      { guestId: 'device-alice', action: 'restart' },
      { guestId: 'device-alice', action: 'vocal_level', level: 0.6 },
      { guestId: 'device-alice', action: 'skip' },
      { guestId: 'device-alice', action: 'remove_own', videoId: songNext.videoId, index: 1 },
    ]) {
      const r = await fetch(`${address}/api/guest/owner/control`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      });
      expect(r.status, `Expected ${body.action} to return 200`).toBe(200);
    }

    expect(received.some((m) => m.type === 'owner_play_pause')).toBe(true);
    expect(received.some((m) => m.type === 'owner_restart')).toBe(true);
    expect(received.some((m) => m.type === 'owner_vocal_level' && m.level === 0.6)).toBe(true);
    expect(received.some((m) => m.type === 'owner_skip')).toBe(true);
    expect(received.some((m) => m.type === 'owner_remove_queue' && m.videoId === songNext.videoId)).toBe(true);

    // Verify karaokeStatus & karaokeProgress propagate and owner controls work when karaoke starts Off.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 12000,
        durationMs: 180000,
        karaokeAvailable: true,
        karaokeActive: false,
        karaokeStatus: 'preparing',
        karaokeProgress: 0.45,
        vocalLevel: 0,
        currentIndex: 0,
        nowPlaying: songNow,
        queue: [{ ...songNow, index: 0, tier: 'USER_QUEUE', isCurrent: true }],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));

    const stateRes = await (await fetch(`${address}/api/guest/state`)).json();
    expect(stateRes.karaokeStatus).toBe('preparing');
    expect(stateRes.karaokeProgress).toBe(0.45);
    expect(stateRes.karaokeActive).toBe(false);

    const toggleOn = await fetch(`${address}/api/guest/owner/control`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ guestId: 'device-alice', action: 'karaoke_toggle', enabled: true }),
    });
    expect(toggleOn.status).toBe(200);
    const setLevelFromOff = await fetch(`${address}/api/guest/owner/control`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ guestId: 'device-alice', action: 'vocal_level', level: 0.25 }),
    });
    expect(setLevelFromOff.status).toBe(200);
    expect(received.some((m) => m.type === 'owner_karaoke_toggle' && m.enabled === true)).toBe(true);
    expect(received.some((m) => m.type === 'owner_vocal_level' && m.level === 0.25)).toBe(true);
  });

  it('limits each guest to 1 active Play Next song at a time until played or removed', async () => {
    const hub = new TvHub('http://127.0.0.1:0', 0);
    const { app } = await buildServer({ hub, port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    const wsUrl = address.replace('http://', 'ws://') + '/ws/tv';
    const tvWs = new WebSocket(wsUrl);
    cleanups.push(() => new Promise<void>((r) => { tvWs.close(); r(); }));
    await new Promise<void>((resolve) => {
      tvWs.on('open', () => {
        tvWs.send(
          JSON.stringify({ type: 'tv_hello', deviceName: 'Living Room TV', allowPlayNext: true }),
        );
        resolve();
      });
      tvWs.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        if (msg.requestId) {
          tvWs.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true }));
        }
      });
    });
    await new Promise((r) => setTimeout(r, 40));

    const song0 = makeTrack('00000000000', 'Current Song', 'Artist 0');
    const song1 = makeTrack('11111111111', 'Alice Next 1', 'Artist 1');
    const song2 = makeTrack('22222222222', 'Alice Song 2', 'Artist 2');
    const song3 = makeTrack('33333333333', 'Bob Next 1', 'Artist 3');
    const song4 = makeTrack('44444444444', 'Alice Next 2', 'Artist 4');

    // 1. Guest A queues Song 1 as Play Next -> 200 and recorded in playNextOwners.
    const aNext1 = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song1, guestName: 'Alice', guestId: 'device-a' }),
    });
    expect(aNext1.status).toBe(200);
    const s1 = await (await fetch(`${address}/api/guest/state`)).json();
    expect(s1.playNextOwners?.['device-a']).toBe(song1.videoId);

    // 2. Guest A tries a second Play Next while Song 1 is still active -> 409.
    const aNextBlocked = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song2, guestName: 'Alice', guestId: 'device-a' }),
    });
    expect(aNextBlocked.status).toBe(409);

    // 3. Guest A can still use normal Add to Queue -> 200.
    const aAdd = await fetch(`${address}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song2, guestName: 'Alice', guestId: 'device-a' }),
    });
    expect(aAdd.status).toBe(200);

    // 4. Guest B independently gets their own 1 Play Next slot -> 200.
    const bNext = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song3, guestName: 'Bob', guestId: 'device-b' }),
    });
    expect(bNext.status).toBe(200);

    // Confirm both in upcoming queue via tv_state and verify isPlayNext flags.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 180000,
        allowPlayNext: true,
        currentIndex: 0,
        nowPlaying: song0,
        queue: [
          { ...song0, index: 0, tier: 'CONTEXT', isCurrent: true },
          { ...song1, index: 1, tier: 'USER_QUEUE', isCurrent: false },
          { ...song3, index: 2, tier: 'USER_QUEUE', isCurrent: false },
          { ...song2, index: 3, tier: 'USER_QUEUE', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const sConfirmed = await (await fetch(`${address}/api/guest/state`)).json();
    expect(sConfirmed.queue.find((q: any) => q.videoId === song1.videoId)?.isPlayNext).toBe(true);
    expect(sConfirmed.queue.find((q: any) => q.videoId === song2.videoId)?.isPlayNext).toBeUndefined();

    // 5. While Song 1 is currently playing (nowPlaying = song1), it is NOT yet consumed -> STILL 409!
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 500,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 1,
        currentIndex: 1,
        nowPlaying: song1,
        queue: [
          { ...song1, index: 1, tier: 'USER_QUEUE', isCurrent: true },
          { ...song3, index: 2, tier: 'USER_QUEUE', isCurrent: false },
          { ...song2, index: 3, tier: 'USER_QUEUE', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const aNextStillLocked = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song4, guestName: 'Alice', guestId: 'device-a' }),
    });
    expect(aNextStillLocked.status).toBe(409);

    // Once Song 1 finishes and Song 3 starts playing, Guest A's Play Next slot unlocks -> 200.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 500,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 1,
        currentIndex: 2,
        nowPlaying: song3,
        queue: [
          { ...song3, index: 2, tier: 'USER_QUEUE', isCurrent: true },
          { ...song2, index: 3, tier: 'USER_QUEUE', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const aNext2 = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song4, guestName: 'Alice', guestId: 'device-a' }),
    });
    expect(aNext2.status).toBe(200);

    // Confirm Song 4 is in upcoming queue, then remove it via remove_own -> unlocks immediately.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 1,
        currentIndex: 2,
        nowPlaying: song3,
        queue: [
          { ...song3, index: 2, tier: 'USER_QUEUE', isCurrent: true },
          { ...song4, index: 3, tier: 'USER_QUEUE', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const removeRes = await fetch(`${address}/api/guest/owner/control`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        guestId: 'device-a',
        action: 'remove_own',
        videoId: song4.videoId,
        index: 3,
      }),
    });
    expect(removeRes.status).toBe(200);

    const aNext3 = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song4, guestName: 'Alice', guestId: 'device-a' }),
    });
    expect(aNext3.status).toBe(200);
  });

  it('enforces consume-all-first batch Play Next limit (playNextLimit = 2)', async () => {
    const hub = new TvHub('http://127.0.0.1:0', 0);
    const { app } = await buildServer({ hub, port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    const wsUrl = address.replace('http://', 'ws://') + '/ws/tv';
    const tvWs = new WebSocket(wsUrl);
    cleanups.push(() => new Promise<void>((r) => { tvWs.close(); r(); }));
    await new Promise<void>((resolve) => {
      tvWs.on('open', () => {
        tvWs.send(
          JSON.stringify({
            type: 'tv_hello',
            deviceName: 'Living Room TV',
            allowPlayNext: true,
            playNextLimit: 2,
          }),
        );
        resolve();
      });
      tvWs.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        if (msg.requestId) {
          tvWs.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true }));
        }
      });
    });
    await new Promise((r) => setTimeout(r, 40));

    const s0 = makeTrack('00000000000', 'Host Song', 'Host');
    const s1 = makeTrack('11111111111', 'Alice 1', 'A');
    const s2 = makeTrack('22222222222', 'Alice 2', 'A');
    const s3 = makeTrack('33333333333', 'Alice 3', 'A');
    const s4 = makeTrack('44444444444', 'Other Song', 'B');

    // Queue 2/2 Play Next songs.
    expect(
      (
        await fetch(`${address}/api/guest/queue/next`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ track: s1, guestName: 'Alice', guestId: 'batch-alice' }),
        })
      ).status,
    ).toBe(200);
    expect(
      (
        await fetch(`${address}/api/guest/queue/next`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ track: s2, guestName: 'Alice', guestId: 'batch-alice' }),
        })
      ).status,
    ).toBe(200);
    // 3rd is blocked (2/2 used).
    expect(
      (
        await fetch(`${address}/api/guest/queue/next`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ track: s3, guestName: 'Alice', guestId: 'batch-alice' }),
        })
      ).status,
    ).toBe(409);

    // Confirm both in queue with s0 playing.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 2,
        currentIndex: 0,
        nowPlaying: s0,
        queue: [
          { ...s0, index: 0, tier: 'CONTEXT', isCurrent: true },
          { ...s1, index: 1, tier: 'USER_QUEUE', isCurrent: false },
          { ...s2, index: 2, tier: 'USER_QUEUE', isCurrent: false },
          { ...s4, index: 3, tier: 'CONTEXT', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));

    // Song 1 finishes and Song 2 starts playing -> 1 pending left -> STILL LOCKED (consume ALL first!).
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 500,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 2,
        currentIndex: 2,
        nowPlaying: s2,
        queue: [
          { ...s2, index: 2, tier: 'USER_QUEUE', isCurrent: true },
          { ...s4, index: 3, tier: 'CONTEXT', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const midState = await (await fetch(`${address}/api/guest/state`)).json();
    expect(midState.playNextStatus?.['batch-alice']?.locked).toBe(true);
    expect(midState.playNextStatus?.['batch-alice']?.used).toBe(2);
    expect(midState.playNextStatus?.['batch-alice']?.pending).toBe(1);
    expect(
      (
        await fetch(`${address}/api/guest/queue/next`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ track: s3, guestName: 'Alice', guestId: 'batch-alice' }),
        })
      ).status,
    ).toBe(409);

    // Song 2 finishes and s4 starts playing -> ALL consumed -> UNLOCKED (0/2)!
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 500,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 2,
        currentIndex: 3,
        nowPlaying: s4,
        queue: [{ ...s4, index: 3, tier: 'CONTEXT', isCurrent: true }],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    const unlockedState = await (await fetch(`${address}/api/guest/state`)).json();
    expect(unlockedState.playNextStatus?.['batch-alice']).toBeUndefined();
    expect(
      (
        await fetch(`${address}/api/guest/queue/next`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ track: s3, guestName: 'Alice', guestId: 'batch-alice' }),
        })
      ).status,
    ).toBe(200);
  });

  it('persists guest session tokens, queue ownership, and Play Next state across restarts', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'bitchord-guestdb-'));
    const dbPath = path.join(tmpDir, 'guest-db.json');
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

    // ---- Instance 1 ----
    const db1 = new GuestDb(dbPath);
    const { app: app1 } = await buildServer({ db: db1, port: 0 });
    const addr1 = await app1.listen({ port: 0, host: '127.0.0.1' });

    const sessRes = await fetch(`${addr1}/api/guest/session`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ guestName: 'Alice' }),
    });
    expect(sessRes.status).toBe(200);
    expect(sessRes.headers.get('set-cookie')).toContain('bc_guest_token=');
    const { guestId: aliceId, token: aliceToken } = (await sessRes.json()) as {
      guestId: string;
      token: string;
    };

    const ws1 = new WebSocket(addr1.replace('http://', 'ws://') + '/ws/tv');
    await new Promise<void>((resolve) => {
      ws1.on('open', () => {
        ws1.send(
          JSON.stringify({
            type: 'tv_hello',
            deviceName: 'Living Room TV',
            allowPlayNext: true,
            playNextLimit: 1,
          }),
        );
        resolve();
      });
      ws1.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        if (msg.requestId) {
          ws1.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true }));
        }
      });
    });
    await new Promise((r) => setTimeout(r, 40));

    const song0 = makeTrack('aaaaaaaaaaa', 'Current Track', 'Host');
    const song1 = makeTrack('bbbbbbbbbbb', 'Alice Persisted Song', 'Singer');

    // Spoofing Alice's guestId WITHOUT her token must fail with 401!
    const spoofRes = await fetch(`${addr1}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: song1, guestName: 'Evil', guestId: aliceId }),
    });
    expect(spoofRes.status).toBe(401);

    // Queuing WITH Alice's Bearer token succeeds and stores ownership in DB.
    const enqueueRes = await fetch(`${addr1}/api/guest/queue/next`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${aliceToken}`,
      },
      body: JSON.stringify({ track: song1 }),
    });
    expect(enqueueRes.status).toBe(200);

    ws1.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 1,
        currentIndex: 0,
        nowPlaying: song0,
        queue: [
          { ...song0, index: 0, tier: 'CONTEXT', isCurrent: true },
          { ...song1, index: 1, tier: 'USER_QUEUE', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    ws1.close();
    await app1.close();

    // ---- Instance 2 (simulating server restart using same DB file) ----
    const db2 = new GuestDb(dbPath);
    const { app: app2 } = await buildServer({ db: db2, port: 0 });
    const addr2 = await app2.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app2.close());

    // Alice's token resumes the exact same guestId & name.
    const resumed = await (
      await fetch(`${addr2}/api/guest/session`, {
        headers: { Authorization: `Bearer ${aliceToken}` },
      })
    ).json();
    expect(resumed.authenticated).toBe(true);
    expect(resumed.guestId).toBe(aliceId);
    expect(resumed.guestName).toBe('Alice');

    // Before TV even reconnects, persisted queue & ownership are remembered!
    const hydratedState = await (await fetch(`${addr2}/api/guest/state`)).json();
    const persistedItem = hydratedState.queue.find((q: any) => q.videoId === song1.videoId);
    expect(persistedItem?.ownerId).toBe(aliceId);
    expect(persistedItem?.addedBy).toBe('Alice');
    expect(hydratedState.playNextStatus?.[aliceId]?.locked).toBe(true);
  });

  it('rejects duplicate nowPlaying or upcoming USER_QUEUE tracks while allowing CONTEXT tracks', async () => {
    const hub = new TvHub('http://127.0.0.1:0', 0);
    const { app } = await buildServer({ hub, port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    const wsUrl = address.replace('http://', 'ws://') + '/ws/tv';
    const tvWs = new WebSocket(wsUrl);
    cleanups.push(() => new Promise<void>((r) => { tvWs.close(); r(); }));
    await new Promise<void>((resolve) => {
      tvWs.on('open', () => {
        tvWs.send(
          JSON.stringify({
            type: 'tv_hello',
            deviceName: 'Living Room TV',
            allowPlayNext: true,
            playNextLimit: 2,
          }),
        );
        resolve();
      });
      tvWs.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        if (msg.requestId) {
          tvWs.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true }));
        }
      });
    });
    await new Promise((r) => setTimeout(r, 40));

    const playing = makeTrack('ppppppppppp', 'Playing Song', 'Artist P');
    const requested = makeTrack('rrrrrrrrrrr', 'Requested Song', 'Artist R');
    const autoplay = makeTrack('ttttttttttt', 'Autoplay Song', 'Artist T');

    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 180000,
        allowPlayNext: true,
        playNextLimit: 2,
        currentIndex: 0,
        nowPlaying: playing,
        queue: [
          { ...playing, index: 0, tier: 'CONTEXT', isCurrent: true },
          { ...requested, index: 1, tier: 'USER_QUEUE', isCurrent: false },
          { ...autoplay, index: 2, tier: 'AUTOPLAY', isCurrent: false },
        ],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));

    // Already playing -> 409 for both add & next.
    for (const ep of ['/api/guest/queue/add', '/api/guest/queue/next']) {
      const res = await fetch(`${address}${ep}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ track: playing, guestName: 'Guest', guestId: 'dup-check' }),
      });
      expect(res.status, `${ep} should block nowPlaying`).toBe(409);
    }

    // Already in upcoming USER_QUEUE -> 409 for both add & next.
    for (const ep of ['/api/guest/queue/add', '/api/guest/queue/next']) {
      const res = await fetch(`${address}${ep}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ track: requested, guestName: 'Guest', guestId: 'dup-check' }),
      });
      expect(res.status, `${ep} should block USER_QUEUE dup`).toBe(409);
    }

    // Only in AUTOPLAY/CONTEXT -> allowed to request (200).
    const autoRes = await fetch(`${address}/api/guest/queue/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track: autoplay, guestName: 'Guest', guestId: 'dup-check' }),
    });
    expect(autoRes.status).toBe(200);
  });

  it('supports filter=all search sections and browse shelves', async () => {
    const mockInnertube = {
      search: vi.fn(async (q: string, filter: string) => ({
        items: [
          { kind: 'artist', id: 'UC123', browseId: 'UC123', title: q, subtitle: 'Artist' },
          { kind: 'song', id: '11111111111', videoId: '11111111111', title: 'Hit Song', subtitle: q },
        ],
        sections:
          filter === 'all'
            ? [
                {
                  title: 'Top result',
                  kind: 'top',
                  items: [{ kind: 'artist', id: 'UC123', browseId: 'UC123', title: q, subtitle: 'Artist' }],
                },
                {
                  title: 'Songs',
                  kind: 'songs',
                  items: [{ kind: 'song', id: '11111111111', videoId: '11111111111', title: 'Hit Song', subtitle: q }],
                },
              ]
            : undefined,
        continuation: null,
      })),
      browse: vi.fn(async (id: string) => ({
        browseId: id,
        kind: 'artist' as const,
        title: 'Test Artist',
        subtitle: '1M monthly listeners',
        tracks: [{ videoId: '11111111111', title: 'Hit Song', artist: 'Test Artist' }],
        shelves: [
          {
            title: 'Albums',
            layout: 'squares' as const,
            items: [{ kind: 'album' as const, id: 'MPRE1', browseId: 'MPRE1', title: 'Album 1', subtitle: '2025' }],
          },
        ],
      })),
    } as any;

    const { app } = await buildServer({ innertube: mockInnertube, port: 0 });
    const address = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    const searchRes = await (await fetch(`${address}/api/guest/search?q=TestArtist`)).json();
    expect(mockInnertube.search).toHaveBeenCalledWith('TestArtist', 'all', undefined);
    expect(searchRes.sections).toHaveLength(2);
    expect(searchRes.sections[0].kind).toBe('top');

    const browseRes = await (await fetch(`${address}/api/guest/browse?id=UC123`)).json();
    expect(browseRes.kind).toBe('artist');
    expect(browseRes.shelves?.[0]?.layout).toBe('squares');
    expect(browseRes.shelves?.[0]?.items?.[0]?.title).toBe('Album 1');
  });

  it('extracts upgraded thumbnails from musicTwoRowItemRenderer and avoids bogus artist labels', () => {
    const parsed = parseTwoRowItem({
      title: { runs: [{ text: 'Midnight Playlist' }] },
      subtitle: { runs: [{ text: 'Playlist • YouTube Music' }] },
      thumbnailRenderer: {
        musicThumbnailRenderer: {
          thumbnail: {
            thumbnails: [
              {
                url: 'https://lh3.googleusercontent.com/abc=w120-h120-l90-rj',
                width: 120,
                height: 120,
              },
            ],
          },
        },
      },
      navigationEndpoint: {
        browseEndpoint: {
          browseId: 'VLRDCLAK5uy_test',
          browseEndpointContextSupportedConfigs: {
            browseEndpointContextMusicConfig: { pageType: 'MUSIC_PAGE_TYPE_PLAYLIST' },
          },
        },
      },
    });
    expect(parsed?.thumbnailUrl).toBe('https://lh3.googleusercontent.com/abc=w544-h544-l90-rj');
    expect(artistFromSubtitle('Song • 3:35')).toBe('');
    expect(artistFromSubtitle('Song • The Weeknd • 3:35')).toBe('The Weeknd');
    expect(artistFromSubtitle('Album • 2022')).toBe('');
  });

  it('persists guest history and room popularity across restarts and personalizes suggestions per guest', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'bitchord-recs-'));
    const dbPath = path.join(tmpDir, 'guest-db.json');
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

    const aliceTrack = makeTrack('alice000001', 'Blank Space', 'Taylor Swift', {
      thumbnailUrl: 'https://i.ytimg.com/vi/alice000001/hqdefault.jpg',
    });
    const bobTrack = makeTrack('bob00000001', 'Starboy', 'The Weeknd', {
      thumbnailUrl: 'https://i.ytimg.com/vi/bob00000001/hqdefault.jpg',
    });
    const hitTrack = makeTrack('hit00000001', 'Mr. Brightside', 'The Killers', {
      thumbnailUrl: 'https://i.ytimg.com/vi/hit00000001/hqdefault.jpg',
    });
    const chartTrack1 = makeTrack('chart000001', 'Apt.', 'ROSE', {
      thumbnailUrl: 'https://i.ytimg.com/vi/chart000001/hqdefault.jpg',
    });
    const chartTrack2 = makeTrack('chart000002', 'Die With A Smile', 'Lady Gaga', {
      thumbnailUrl: 'https://i.ytimg.com/vi/chart000002/hqdefault.jpg',
    });
    const swiftRec = makeTrack('rec0swift01', 'Cruel Summer', 'Taylor Swift', {
      thumbnailUrl: 'https://i.ytimg.com/vi/rec0swift01/hqdefault.jpg',
    });
    const weekndRec = makeTrack('rec0weekn01', 'Blinding Lights', 'The Weeknd', {
      thumbnailUrl: 'https://i.ytimg.com/vi/rec0weekn01/hqdefault.jpg',
    });

    const mockInnertube = {
      radio: vi.fn(async (vid: string) => {
        if (vid === aliceTrack.videoId) return [swiftRec, aliceTrack];
        if (vid === bobTrack.videoId) return [weekndRec, bobTrack];
        return [chartTrack2];
      }),
      popularCharts: vi.fn(async () => ({
        trendingTracks: [chartTrack1, hitTrack, chartTrack2],
        topArtists: [],
        chartPlaylists: [],
        newAlbums: [],
      })),
      quickPicks: vi.fn(async () => []),
      discoverShelves: vi.fn(async (_np: any, favArtists: string[] = []) =>
        favArtists.length > 0
          ? [
              {
                title: `Albums by ${favArtists[0]}`,
                layout: 'squares' as const,
                items: [],
              },
            ]
          : [],
      ),
      moodGenres: vi.fn(async () => []),
    } as any;

    const db1 = new GuestDb(dbPath);
    const hub1 = new TvHub('http://127.0.0.1:0', 0, db1);
    const { app: app1 } = await buildServer({ db: db1, hub: hub1, innertube: mockInnertube, port: 0 });
    const addr1 = await app1.listen({ port: 0, host: '127.0.0.1' });

    const aliceSess = (await (
      await fetch(`${addr1}/api/guest/session`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ guestName: 'Alice' }),
      })
    ).json()) as { guestId: string; token: string };

    const bobSess = (await (
      await fetch(`${addr1}/api/guest/session`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ guestName: 'Bob' }),
      })
    ).json()) as { guestId: string; token: string };

    const ws1 = new WebSocket(addr1.replace('http://', 'ws://') + '/ws/tv');
    await new Promise<void>((resolve) => {
      ws1.on('open', () => {
        ws1.send(JSON.stringify({ type: 'tv_hello', deviceName: 'Living Room TV', allowPlayNext: true }));
        resolve();
      });
      ws1.on('message', (raw) => {
        const msg = JSON.parse(raw.toString());
        if (msg.requestId) {
          ws1.send(JSON.stringify({ type: 'tv_queue_ack', requestId: msg.requestId, ok: true }));
        }
      });
    });
    await new Promise((r) => setTimeout(r, 40));

    // Alice queues Blank Space, Bob queues Starboy, both queue/sing Mr. Brightside so it tops room popular.
    await fetch(`${addr1}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${aliceSess.token}` },
      body: JSON.stringify({ track: aliceTrack }),
    });
    await fetch(`${addr1}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${bobSess.token}` },
      body: JSON.stringify({ track: bobTrack }),
    });
    await fetch(`${addr1}/api/guest/queue/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${aliceSess.token}` },
      body: JSON.stringify({ track: hitTrack }),
    });

    // TV starts playing Mr. Brightside -> recorded as 'sung' once for Alice.
    ws1.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 220000,
        currentIndex: 0,
        nowPlaying: hitTrack,
        queue: [{ ...hitTrack, index: 0, tier: 'USER_QUEUE', isCurrent: true }],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    // Sending duplicate tv_state for same currentIndex:videoId must not double-count.
    ws1.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 5000,
        durationMs: 220000,
        currentIndex: 0,
        nowPlaying: hitTrack,
        queue: [{ ...hitTrack, index: 0, tier: 'USER_QUEUE', isCurrent: true }],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));

    // Advance TV to an unrelated song so Alice/Bob's earlier songs are eligible for Sing Again & Popular.
    const otherTrack = makeTrack('other000001', 'Current Room Song', 'Host Artist');
    ws1.send(
      JSON.stringify({
        type: 'tv_state',
        playing: true,
        positionMs: 1000,
        durationMs: 180000,
        currentIndex: 1,
        nowPlaying: otherTrack,
        queue: [{ ...otherTrack, index: 1, tier: 'CONTEXT', isCurrent: true }],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    ws1.close();
    await app1.close();

    // ---- Restart with same GuestDb file ----
    const db2 = new GuestDb(dbPath);
    // Alice's favorite artist should prioritize The Killers (sung*3 + queued*2 = 5) over Taylor Swift (queued*2 = 2).
    expect(db2.getTopArtistsForGuest(aliceSess.guestId)).toEqual(['The Killers', 'Taylor Swift']);
    expect(db2.getTopArtistsForGuest(bobSess.guestId)).toEqual(['The Weeknd']);
    expect(db2.getRoomPopular(5).map((t) => t.videoId)[0]).toBe(hitTrack.videoId);

    const hub2 = new TvHub('http://127.0.0.1:0', 0, db2);
    const { app: app2 } = await buildServer({ db: db2, hub: hub2, innertube: mockInnertube, port: 0 });
    const addr2 = await app2.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app2.close());

    // Fetch suggestions for Alice and Bob separately.
    const aliceSugg = await (
      await fetch(`${addr2}/api/guest/suggestions`, {
        headers: { Authorization: `Bearer ${aliceSess.token}` },
      })
    ).json();
    const bobSugg = await (
      await fetch(`${addr2}/api/guest/suggestions`, {
        headers: { Authorization: `Bearer ${bobSess.token}` },
      })
    ).json();

    expect(aliceSugg.personalizedFor).toBe('Alice');
    expect(aliceSugg.seedArtist).toBe('The Killers');
    expect(aliceSugg.singAgain.map((t: TrackDto) => t.videoId)).toContain(aliceTrack.videoId);
    expect(aliceSugg.singAgain.map((t: TrackDto) => t.videoId)).not.toContain(bobTrack.videoId);
    expect(aliceSugg.forYou.map((t: TrackDto) => t.videoId)).toContain(swiftRec.videoId);
    expect(aliceSugg.forYou.map((t: TrackDto) => t.videoId)).not.toContain(aliceTrack.videoId);

    expect(bobSugg.personalizedFor).toBe('Bob');
    expect(bobSugg.seedArtist).toBe('The Weeknd');
    expect(bobSugg.singAgain.map((t: TrackDto) => t.videoId)).toEqual([bobTrack.videoId]);
    expect(bobSugg.forYou.map((t: TrackDto) => t.videoId)).toEqual([weekndRec.videoId]);

    // Room popular hit ranks #1 before chart backfill, and hitTrack is NOT duplicated.
    const popIds = aliceSugg.popular.map((t: TrackDto) => t.videoId);
    expect(popIds[0]).toBe(hitTrack.videoId);
    expect(popIds).toContain(chartTrack1.videoId);
    expect(popIds).toContain(chartTrack2.videoId);
    expect(popIds.filter((id: string) => id === hitTrack.videoId)).toHaveLength(1);
  });

  it('defaults preferMusicOnly to true when TV is disconnected, syncs with TV, and filters videos', async () => {
    const omv = parseTwoRowItem({
      title: { runs: [{ text: 'Song (Official Video)' }] },
      subtitle: { runs: [{ text: 'Artist • 12M views' }] },
      navigationEndpoint: {
        watchEndpoint: {
          videoId: 'omv00000001',
          watchEndpointMusicSupportedConfigs: {
            watchEndpointMusicConfig: { musicVideoType: 'MUSIC_VIDEO_TYPE_OMV' },
          },
        },
      },
    });
    const ugc = parseTwoRowItem({
      title: { runs: [{ text: 'Live Cover' }] },
      subtitle: { runs: [{ text: 'Singer' }] },
      navigationEndpoint: {
        watchEndpoint: {
          videoId: 'ugc00000001',
          watchEndpointMusicSupportedConfigs: {
            watchEndpointMusicConfig: { musicVideoType: 'MUSIC_VIDEO_TYPE_UGC' },
          },
        },
      },
    });
    const songRow = parseTwoRowItem({
      title: { runs: [{ text: 'Studio Track' }] },
      subtitle: { runs: [{ text: 'Artist' }] },
      navigationEndpoint: {
        watchEndpoint: {
          videoId: 'atv00000001',
          watchEndpointMusicSupportedConfigs: {
            watchEndpointMusicConfig: { musicVideoType: 'MUSIC_VIDEO_TYPE_ATV' },
          },
        },
      },
    });
    expect(omv?.kind).toBe('video');
    expect(ugc?.kind).toBe('video');
    expect(songRow?.kind).toBe('song');

    const audioTrack = makeTrack('aud00000001', 'Clean Song', 'Artist');
    const videoTrack = makeTrack('vid00000001', 'Music Video', 'Artist', { isVideo: true });
    const mockInnertube = {
      searchSuggestions: vi.fn(async () => ({
        queries: ['test'],
        items: [
          { kind: 'song' as const, id: 'aud00000001', videoId: 'aud00000001', title: 'Clean Song', subtitle: 'Artist' },
          { kind: 'video' as const, id: 'vid00000001', videoId: 'vid00000001', title: 'Music Video', subtitle: 'Artist' },
        ],
      })),
      search: vi.fn(async (_q: string, filter: string) => ({
        items: [
          { kind: 'song' as const, id: 'aud00000001', videoId: 'aud00000001', title: 'Clean Song', subtitle: 'Artist' },
          { kind: 'video' as const, id: 'vid00000001', videoId: 'vid00000001', title: 'Music Video', subtitle: 'Artist' },
        ],
        sections:
          filter === 'all'
            ? [
                {
                  title: 'Top result',
                  kind: 'top' as const,
                  items: [
                    { kind: 'video' as const, id: 'vid00000001', videoId: 'vid00000001', title: 'Music Video', subtitle: 'Artist' },
                  ],
                },
                {
                  title: 'Videos',
                  kind: 'videos' as const,
                  items: [
                    { kind: 'video' as const, id: 'vid00000001', videoId: 'vid00000001', title: 'Music Video', subtitle: 'Artist' },
                  ],
                },
                {
                  title: 'Songs',
                  kind: 'songs' as const,
                  items: [
                    { kind: 'song' as const, id: 'aud00000001', videoId: 'aud00000001', title: 'Clean Song', subtitle: 'Artist' },
                  ],
                },
              ]
            : undefined,
        continuation: null,
      })),
      browse: vi.fn(async (id: string) => ({
        browseId: id,
        kind: 'artist' as const,
        title: 'Artist',
        subtitle: '',
        tracks: [audioTrack, videoTrack],
        shelves: [
          {
            title: 'Videos',
            layout: 'songs' as const,
            items: [
              { kind: 'video' as const, id: 'vid00000001', videoId: 'vid00000001', title: 'Music Video', subtitle: 'Artist' },
            ],
          },
          {
            title: 'Albums',
            layout: 'squares' as const,
            items: [{ kind: 'album' as const, id: 'MPRE1', browseId: 'MPRE1', title: 'Album', subtitle: '2025' }],
          },
        ],
      })),
      popularCharts: vi.fn(async () => ({
        trendingTracks: [audioTrack, videoTrack],
        topArtists: [],
        chartPlaylists: [],
        newAlbums: [],
      })),
      quickPicks: vi.fn(async () => [audioTrack, videoTrack]),
      discoverShelves: vi.fn(async () => [
        {
          title: 'Videos',
          layout: 'songs' as const,
          items: [
            { kind: 'video' as const, id: 'vid00000001', videoId: 'vid00000001', title: 'Music Video', subtitle: 'Artist' },
          ],
        },
      ]),
      moodGenres: vi.fn(async () => []),
      radio: vi.fn(async () => [audioTrack, videoTrack]),
    } as any;

    const hub = new TvHub('http://127.0.0.1:0', 0);
    expect(hub.getState().preferMusicOnly).toBe(true);

    const { app } = await buildServer({ hub, innertube: mockInnertube, port: 0 });
    const addr = await app.listen({ port: 0, host: '127.0.0.1' });
    cleanups.push(() => app.close());

    // Disconnected -> music-only ON by default.
    const suggestOn = await (await fetch(`${addr}/api/guest/search/suggest?q=test`)).json();
    expect(suggestOn.items.map((i: any) => i.id)).toEqual(['aud00000001']);

    const searchOn = await (await fetch(`${addr}/api/guest/search?q=test&filter=all`)).json();
    expect(searchOn.items.map((i: any) => i.id)).toEqual(['aud00000001']);
    expect(searchOn.sections.map((s: any) => s.kind)).toEqual(['songs']);

    const videoSearchRemapped = await (await fetch(`${addr}/api/guest/search?q=test&filter=videos`)).json();
    expect(mockInnertube.search).toHaveBeenLastCalledWith('test', 'songs', undefined);
    expect(videoSearchRemapped.items.map((i: any) => i.id)).toEqual(['aud00000001']);

    const browseOn = await (await fetch(`${addr}/api/guest/browse?id=UC123`)).json();
    expect(browseOn.tracks.map((t: TrackDto) => t.videoId)).toEqual(['aud00000001']);
    expect(browseOn.shelves.map((s: any) => s.title)).toEqual(['Albums']);

    const suggOn = await (await fetch(`${addr}/api/guest/suggestions`)).json();
    expect(suggOn.popular.map((t: TrackDto) => t.videoId)).toEqual(['aud00000001']);
    expect(suggOn.quickPicks.map((t: TrackDto) => t.videoId)).toEqual(['aud00000001']);
    expect(suggOn.shelves).toEqual([]);

    // Connect TV with preferMusicOnly = false.
    const tvWs = new WebSocket(addr.replace('http://', 'ws://') + '/ws/tv');
    await new Promise<void>((resolve) => {
      tvWs.on('open', () => {
        tvWs.send(
          JSON.stringify({
            type: 'tv_hello',
            deviceName: 'Living Room TV',
            preferMusicOnly: false,
          }),
        );
        resolve();
      });
    });
    await new Promise((r) => setTimeout(r, 40));
    expect(hub.getState().preferMusicOnly).toBe(false);

    const searchOff = await (await fetch(`${addr}/api/guest/search?q=test&filter=all`)).json();
    expect(searchOff.items.map((i: any) => i.id)).toEqual(['aud00000001', 'vid00000001']);
    expect(searchOff.sections.some((s: any) => s.kind === 'videos')).toBe(true);

    const suggOff = await (await fetch(`${addr}/api/guest/suggestions`)).json();
    expect(suggOff.popular.map((t: TrackDto) => t.videoId)).toEqual(['aud00000001', 'vid00000001']);
    expect(suggOff.quickPicks.map((t: TrackDto) => t.videoId)).toEqual(['aud00000001', 'vid00000001']);
    expect(suggOff.shelves).toHaveLength(1);

    // TV flips preferMusicOnly back to true via tv_state.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: false,
        positionMs: 0,
        durationMs: 0,
        preferMusicOnly: true,
        nowPlaying: null,
        queue: [],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    expect(hub.getState().preferMusicOnly).toBe(true);

    // Disconnect TV while last value was false -> still reverts to true.
    tvWs.send(
      JSON.stringify({
        type: 'tv_state',
        playing: false,
        positionMs: 0,
        durationMs: 0,
        preferMusicOnly: false,
        nowPlaying: null,
        queue: [],
      }),
    );
    await new Promise((r) => setTimeout(r, 40));
    expect(hub.getState().preferMusicOnly).toBe(false);
    tvWs.close();
    await new Promise((r) => setTimeout(r, 40));
    expect(hub.getState().preferMusicOnly).toBe(true);
  });
});
