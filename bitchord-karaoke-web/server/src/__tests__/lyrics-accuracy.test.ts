import { describe, expect, it, vi } from 'vitest';
import {
  LyricsService,
  matchesBodyDuration,
  matchesLyricSpan,
  matchesTrackCandidate,
  parseLyricsQuery,
  parseTtmlDocument,
  pickBestLrcLibHit,
} from '../lyrics.js';

interface BenchmarkCase {
  category: string;
  isVideo: boolean;
  isNegative: boolean;
  name: string;
  passed: boolean;
  detail?: string;
}

function checkMatch(
  category: string,
  name: string,
  wantedTitle: string,
  wantedArtist: string,
  durationMs: number,
  candTitle: string,
  candArtist: string,
  candDurationSec: number | undefined,
  expectMatch: boolean,
  toleranceSec = 3,
): BenchmarkCase {
  const query = parseLyricsQuery(wantedTitle, wantedArtist);
  const actual = matchesTrackCandidate(
    { title: candTitle, artist: candArtist, durationSec: candDurationSec },
    query,
    durationMs,
    toleranceSec,
  );
  return {
    category,
    isVideo: false,
    isNegative: !expectMatch,
    name,
    passed: actual === expectMatch,
    detail: `expected=${expectMatch} actual=${actual}`,
  };
}

describe('Karaoke Web Lyrics Accuracy Benchmark', () => {
  it('achieves 100% accuracy and 0% wrong-lyrics false positives across music & videos', async () => {
    const results: BenchmarkCase[] = [];

    // 1. Featured vs Solo (different & same duration)
    results.push(
      checkMatch('1. Featured vs Solo', 'Bad Blood feat Kendrick rejects solo', "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift', 200_000, "Bad Blood (Taylor's Version)", 'Taylor Swift', 211, false),
      checkMatch('1. Featured vs Solo', 'Bad Blood feat Kendrick accepts Apple style', "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift', 200_000, "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift', 200, true),
      checkMatch('1. Featured vs Solo', 'Bad Blood feat Kendrick accepts Spotify style', "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift', 200_000, "Bad Blood (Taylor's Version)", 'Taylor Swift, Kendrick Lamar', 200, true),
      checkMatch('1. Featured vs Solo', 'Solo Bad Blood rejects feat Kendrick', "Bad Blood (Taylor's Version)", 'Taylor Swift', 211_000, "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift', 200, false),
      checkMatch('1. Featured vs Solo', 'Levitating feat DaBaby rejects solo (same 203s)', 'Levitating (feat. DaBaby)', 'Dua Lipa', 203_000, 'Levitating', 'Dua Lipa', 203, false),
      checkMatch('1. Featured vs Solo', 'Dracula feat JENNIE matches artist credit', 'Dracula (feat. JENNIE)', 'Tame Impala', 205_000, 'Dracula', 'Tame Impala, JENNIE', 205, true),
      checkMatch('1. Featured vs Solo', 'Karma feat Ice Spice rejects solo', 'Karma (feat. Ice Spice)', 'Taylor Swift', 201_000, 'Karma', 'Taylor Swift', 204, false),
      checkMatch('1. Featured vs Solo', 'Unbracketed feat preserves Taylor Version', "Bad Blood feat. Kendrick Lamar (Taylor's Version)", 'Taylor Swift', 200_000, "Bad Blood (Taylor's Version)", 'Taylor Swift, Kendrick Lamar', 200, true),
      checkMatch('1. Featured vs Solo', 'Snow On The Beach More Lana rejects regular', 'Snow On The Beach (feat. More Lana Del Rey)', 'Taylor Swift', 256_000, 'Snow On The Beach (feat. Lana Del Rey)', 'Taylor Swift', 256, false),
    );

    // 2. Edition isolation
    results.push(
      checkMatch('2. Edition Isolation', 'TV != Radio Version', "Bad Blood (Taylor's Version)", 'Taylor Swift', 211_000, 'Bad Blood (Radio Version)', 'Taylor Swift', 211, false),
      checkMatch('2. Edition Isolation', 'TV != Japanese Ver.', "Bad Blood (Taylor's Version)", 'Taylor Swift', 211_000, 'Bad Blood (Japanese Ver.)', 'Taylor Swift', 211, false),
      checkMatch('2. Edition Isolation', 'TV != Clean Version', "Bad Blood (Taylor's Version)", 'Taylor Swift', 211_000, 'Bad Blood (Clean Version)', 'Taylor Swift', 211, false),
      checkMatch('2. Edition Isolation', '10 Min != TV', 'All Too Well (10 Minute Version)', 'Taylor Swift', 613_000, "All Too Well (Taylor's Version)", 'Taylor Swift', 613, false),
      checkMatch('2. Edition Isolation', 'Acoustic != Studio', 'Everlong (Acoustic)', 'Foo Fighters', 250_000, 'Everlong', 'Foo Fighters', 250, false),
      checkMatch('2. Edition Isolation', 'Mixed != Studio', 'Mockingbird (Mixed)', 'Eminem', 251_000, 'Mockingbird', 'Eminem', 251, false),
      checkMatch('2. Edition Isolation', 'Live != Studio', 'Bohemian Rhapsody (Live)', 'Queen', 352_000, 'Bohemian Rhapsody', 'Queen', 352, false),
    );

    // 3. International & multi-composer
    results.push(
      checkMatch('3. International & Credit', 'Tum Hi Ho multi-composer matches singer', 'Tum Hi Ho', 'Mithoon, Arijit Singh', 262_000, 'Tum Hi Ho (From "Aashiqui 2")', 'Arijit Singh', 262, true),
      checkMatch('3. International & Credit', 'Japanese != Korean Ver.', 'Ditto (Japanese Ver.)', 'NewJeans', 185_000, 'Ditto (Korean Ver.)', 'NewJeans', 185, false),
      checkMatch('3. International & Credit', 'CJK exact match', 'アイドル', 'YOASOBI', 213_000, 'アイドル', 'YOASOBI', 213, true),
      checkMatch('3. International & Credit', 'CJK band with "WITH" in name', 'コイコガレ', 'milet, MAN WITH A MISSION', 214_000, 'コイコガレ', 'milet', 214, true),
      checkMatch('3. International & Credit', 'Accented ROSÉ == ROSE', 'APT.', 'ROSÉ, Bruno Mars', 170_000, 'APT.', 'ROSE & Bruno Mars', 170, true),
      checkMatch('3. International & Credit', 'Queen != Queensrÿche', 'Bohemian Rhapsody', 'Queen', 355_000, 'Bohemian Rhapsody', 'Queensrÿche', 355, false),
      checkMatch('3. International & Credit', 'Imazee != Imazee Fan', 'Tum Hi Ho', 'Imazee Fan', 163_000, 'Tum Hi Ho', 'Imazee', 163, false),
      checkMatch('3. International & Credit', 'Cover band sharing only guest is rejected', "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift', 200_000, "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Cover Band', 200, false),
    );

    // 4. Duration, TTML body dur, LRCLIB search picker
    const badBloodDoc = parseTtmlDocument(
      `<tt><body dur="3:31.000"><div><p begin="0:01.000" end="0:03.000">Solo</p></div></body></tt>`,
    );
    results.push({
      category: '4. Duration & LRCLIB',
      isVideo: false,
      isNegative: true,
      name: 'Rejects 211s TTML body dur for 200s feat',
      passed: !matchesBodyDuration(badBloodDoc.bodyDurationMs, 200_000),
    });
    results.push({
      category: '4. Duration & LRCLIB',
      isVideo: false,
      isNegative: true,
      name: 'Rejects lyric span overflow past duration',
      passed: !matchesLyricSpan([{ timeMs: 210_000, text: 'Late' }], 200_000),
    });
    const badBloodQ = parseLyricsQuery("Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", 'Taylor Swift');
    const lrcPicked = pickBestLrcLibHit(
      [
        { trackName: "Bad Blood (Taylor's Version)", artistName: 'Taylor Swift', duration: 211, syncedLyrics: '[00:01.00]solo' },
        { trackName: "Bad Blood (Taylor's Version)", artistName: 'Taylor Swift, Kendrick Lamar', duration: 200, syncedLyrics: '[00:01.00]feat' },
      ],
      badBloodQ,
      200_000,
    );
    results.push({
      category: '4. Duration & LRCLIB',
      isVideo: false,
      isNegative: false,
      name: 'LRCLIB picker selects Kendrick cut over solo',
      passed: lrcPicked?.artistName === 'Taylor Swift, Kendrick Lamar',
    });

    // 5. Music Videos (captions ONLY)
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('studio provider must not be called'));
    try {
      const videos = [
        { videoId: 'vidBadBld01', title: "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", artist: 'Taylor Swift' },
        { videoId: 'vidThrllr02', title: 'Thriller (Official Video)', artist: 'Michael Jackson' },
        { videoId: 'vidNovRan03', title: 'November Rain (Official Music Video)', artist: "Guns N' Roses" },
      ];
      for (const v of videos) {
        const captions = vi.fn().mockResolvedValue([{ timeMs: 1000, endTimeMs: 3000, text: `Caption for ${v.title}` }]);
        const lyricsTab = vi.fn().mockResolvedValue([{ timeMs: 500, text: 'Studio lyrics' }]);
        const svc = new LyricsService({ captions, lyrics: lyricsTab } as any);
        const res = await svc.lookup({ ...v, durationMs: 260_000, isVideo: true });
        results.push({
          category: '5. Music Videos',
          isVideo: true,
          isNegative: false,
          name: `Video '${v.title}' uses captions only`,
          passed: res.source === 'YouTube captions' && captions.mock.calls.length === 1 && lyricsTab.mock.calls.length === 0,
        });
      }
      results.push({
        category: '5. Music Videos',
        isVideo: true,
        isNegative: true,
        name: 'Zero studio provider HTTP calls for music videos',
        passed: fetchSpy.mock.calls.length === 0,
      });
    } finally {
      fetchSpy.mockRestore();
    }

    const audio = results.filter((r) => !r.isVideo);
    const video = results.filter((r) => r.isVideo);
    const negatives = results.filter((r) => r.isNegative);
    const falsePositives = negatives.filter((r) => !r.passed).length;
    const totalPassed = results.filter((r) => r.passed).length;

    const lines = ['\n=== Karaoke Web Lyrics Accuracy Benchmark (TypeScript) ==='];
    const byCat = new Map<string, BenchmarkCase[]>();
    for (const r of results) {
      byCat.set(r.category, [...(byCat.get(r.category) ?? []), r]);
    }
    for (const [cat, list] of [...byCat.entries()].sort()) {
      const ok = list.filter((r) => r.passed).length;
      lines.push(`  ${cat.padEnd(28)} ${ok}/${list.length} (${((ok * 100) / list.length).toFixed(1)}%)`);
      for (const f of list.filter((r) => !r.passed)) {
        lines.push(`    FAIL: ${f.name} [${f.detail ?? ''}]`);
      }
    }
    lines.push('----------------------------------------------------------');
    lines.push(`  Music (Audio) accuracy: ${audio.filter((r) => r.passed).length}/${audio.length} (${((audio.filter((r) => r.passed).length * 100) / audio.length).toFixed(1)}%)`);
    lines.push(`  Music Video accuracy:   ${video.filter((r) => r.passed).length}/${video.length} (${((video.filter((r) => r.passed).length * 100) / video.length).toFixed(1)}%)`);
    lines.push(`  Overall accuracy:       ${totalPassed}/${results.length} (${((totalPassed * 100) / results.length).toFixed(1)}%)`);
    lines.push(`  Wrong-lyrics FP rate:   ${falsePositives}/${negatives.length} (${((falsePositives * 100) / negatives.length).toFixed(1)}%)`);
    lines.push('==========================================================');
    console.log(lines.join('\n'));

    expect(falsePositives).toBe(0);
    expect(totalPassed).toBe(results.length);
  });
});
