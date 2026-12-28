import path from 'node:path';
import { GuestDb } from './guestDb.js';
import { InnertubeClient } from './innertube.js';
import { buildServer } from './server.js';

const port = Number.parseInt(process.env.PORT ?? '8766', 10);
const host = process.env.HOST ?? '0.0.0.0';
const dbPath =
  process.env.GUEST_DB_PATH?.trim() ||
  path.resolve(process.env.DATA_DIR?.trim() || './data', 'guest-db.json');

const db = new GuestDb(dbPath);
const innertube = new InnertubeClient();
const { app, hub } = await buildServer({ port, db, innertube });

await app.listen({ port, host });
console.log(
  `[BitChord Karaoke Web] listening on http://${host}:${port} (LAN: ${hub.lanUrl}, DB: ${dbPath})`,
);

// Warm the shared, guest-agnostic caches in the background so the first
// guest after a (re)start does not pay the full cold upstream fan-out.
void innertube.popularCharts().catch(() => undefined);
void innertube.quickPicks(new Set()).catch(() => undefined);
void innertube.moodGenres().catch(() => undefined);
