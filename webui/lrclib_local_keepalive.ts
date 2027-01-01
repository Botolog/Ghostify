// Background worker: periodically touches a random row on the external HDD so
// the disk stays spun up and local LRCLIB requests stay fast. Runs off the
// main HTTP event loop.
import { DatabaseSync } from "node:sqlite";

const DB_PATH = Deno.env.get("LRCLIB_DB_PATH") ??
  "/run/media/botolog/31ce6bfa-25bb-4b26-949f-44e0ee421d25/lrclib-db-dump-classic-20261212T131152Z.sqlite3";
const KEEPALIVE_MS = Number(Deno.env.get("LRCLIB_KEEPALIVE_MS") ?? "15000");
const db = new DatabaseSync(DB_PATH, { readOnly: true });
db.exec("PRAGMA query_only = ON;");
const stmt = db.prepare("SELECT name FROM tracks WHERE id = ? LIMIT 1");
let warmId = 987654;
function touch() {
  try {
    warmId = ((warmId * 48271 + 11) % 42000000) + 1;
    stmt.get(warmId);
  } catch {
    // ignore keepalive errors
  }
}
touch();
if (Number.isFinite(KEEPALIVE_MS) && KEEPALIVE_MS > 0) {
  setInterval(touch, KEEPALIVE_MS);
}
