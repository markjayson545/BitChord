import path from 'node:path';
import { GuestDb } from './guestDb.js';
import { buildServer } from './server.js';

const port = Number.parseInt(process.env.PORT ?? '8766', 10);
const host = process.env.HOST ?? '0.0.0.0';
const dbPath =
  process.env.GUEST_DB_PATH?.trim() ||
  path.resolve(process.env.DATA_DIR?.trim() || './data', 'guest-db.json');

const db = new GuestDb(dbPath);
const { app, hub } = await buildServer({ port, db });

await app.listen({ port, host });
console.log(
  `[BitChord Karaoke Web] listening on http://${host}:${port} (LAN: ${hub.lanUrl}, DB: ${dbPath})`,
);
