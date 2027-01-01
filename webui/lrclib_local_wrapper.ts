/**
 * Local lrclib.net-compatible wrapper backed by the full LRCLIB SQLite dump.
 *
 * Run:
 *   deno run --allow-read --allow-net=127.0.0.1:8766 \
 *     webui/lrclib_local_wrapper.ts
 *
 * Env:
 *   LRCLIB_DB_PATH         path to SQLite dump
 *   LRCLIB_LOCAL_HOST      default 127.0.0.1
 *   LRCLIB_LOCAL_PORT      default 8766
 *   LRCLIB_KEEPALIVE_MS    default 0 (disabled; not needed on SSD)
 *
 * Endpoints:
 *   GET /api/search?track_name=&artist_name=&album_name=&duration=&q=
 *   GET /api/get?track_name=&artist_name=&album_name=&duration=
 *   GET /api/get/<lyrics_id>
 *   GET /health
 *
 * Only tracks whose last lyrics entry has synced (timed) lyrics are returned.
 * Queries deliberately avoid FTS and avoid reading lyrics text for broad
 * candidate sets: they fetch lightweight track metadata first, rank in JS,
 * then load synced lyrics only for the top few candidates.
 */

import { DatabaseSync, type StatementSync } from "node:sqlite";

const DB_PATH = Deno.env.get("LRCLIB_DB_PATH") ??
  "/run/media/botolog/31ce6bfa-25bb-4b26-949f-44e0ee421d25/lrclib-db-dump-classic-20261212T131152Z.sqlite3";
const HOST = Deno.env.get("LRCLIB_LOCAL_HOST") ?? "127.0.0.1";
const PORT = Number(Deno.env.get("LRCLIB_LOCAL_PORT") ?? "8766");
const startedAt = Date.now();

const db = new DatabaseSync(DB_PATH, { readOnly: true });
db.exec("PRAGMA query_only = ON;");
db.exec("PRAGMA cache_size = -131072;");
db.exec("PRAGMA temp_store = MEMORY;");

const stmtCache = new Map<string, StatementSync>();
function stmt(sql: string): StatementSync {
  let s = stmtCache.get(sql);
  if (!s) {
    s = db.prepare(sql);
    stmtCache.set(sql, s);
  }
  return s;
}

const NOISE_TOKENS = new Set([
  "official", "video", "music", "audio", "lyric", "lyrics", "lyricvideo",
  "hd", "hq", "4k", "visualizer", "visualiser", "vevo", "remastered",
  "remaster", "mv", "officiel",
]);

function stripBrackets(text: string): string {
  let out = String(text || "");
  let prev = "";
  while (out !== prev) {
    prev = out;
    out = out.replace(/\([^()]*\)|\[[^\[\]]*\]|\{[^{}]*\}/g, " ");
  }
  return out;
}

// Mirrors the dump's name_lower/artist_name_lower normalization.
function normalize(text: unknown): string {
  return String(text ?? "")
    .normalize("NFKD")
    .replace(/\p{M}+/gu, "")
    .toLowerCase()
    .replace(/['’`]/g, "")
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .trim()
    .replace(/\s+/g, " ");
}

function trackCandidates(rawTitle: string, artistRaw: string): string[] {
  const raw = String(rawTitle || "").trim();
  const artistNorm = normalize(artistRaw);
  const variants: string[] = [];
  const add = (v: string) => {
    const n = normalize(v);
    if (n && !variants.includes(n)) variants.push(n);
  };
  if (!raw) return variants;

  add(raw);
  add(stripBrackets(raw));

  const parts = raw.split(/\s+[-–—]\s+/);
  if (parts.length > 1) {
    const leftNorm = normalize(parts[0]);
    if (artistNorm && (leftNorm === artistNorm || artistNorm.includes(leftNorm) || leftNorm.includes(artistNorm))) {
      add(parts.slice(1).join(" "));
      add(stripBrackets(parts.slice(1).join(" ")));
    }
  }
  if (artistNorm) {
    for (const v of [...variants]) {
      if (v.startsWith(artistNorm + " ")) {
        add(v.slice(artistNorm.length + 1));
      }
      if (v.startsWith(artistNorm) && v.length > artistNorm.length + 1) {
        add(v.slice(artistNorm.length));
      }
    }
  }
  for (const v of [...variants]) {
    const toks = v.split(" ").filter((t) => t && !NOISE_TOKENS.has(t));
    if (toks.length) add(toks.join(" "));
  }
  return variants;
}

type MetaRow = {
  track_id: number;
  name: string;
  artist_name: string | null;
  album_name: string | null;
  duration: number | null;
  last_lyrics_id: number;
};

type LyricRow = {
  id: number;
  instrumental: number | null;
  plain_lyrics: string | null;
  synced_lyrics: string | null;
};

function toResult(m: MetaRow, l: LyricRow) {
  return {
    id: Number(l.id),
    trackName: String(m.name || ""),
    artistName: String(m.artist_name || ""),
    albumName: String(m.album_name || ""),
    duration: Number(m.duration || 0),
    instrumental: !!l.instrumental,
    plainLyrics: l.plain_lyrics ?? null,
    syncedLyrics: l.synced_lyrics,
  };
}

function tokenSet(text: string): Set<string> {
  return new Set(text.split(" ").filter((t) => t.length > 0));
}

function candidateScore(
  m: MetaRow,
  artistNorm: string,
  albumNorm: string,
  durationSec: number,
): number {
  let score = 0;
  const candArtist = normalize(m.artist_name);
  if (artistNorm) {
    if (candArtist === artistNorm) score += 100;
    else if (candArtist.startsWith(artistNorm) || artistNorm.startsWith(candArtist)) score += 85;
    else if (candArtist.includes(artistNorm) || artistNorm.includes(candArtist)) score += 70;
    else {
      const a = tokenSet(artistNorm);
      const b = tokenSet(candArtist);
      let overlap = 0;
      for (const tok of a) if (b.has(tok)) overlap++;
      score += overlap ? 40 + overlap * 5 : 0;
    }
  }
  if (albumNorm) {
    const candAlbum = normalize(m.album_name);
    if (candAlbum === albumNorm) score += 30;
    else if (candAlbum && (candAlbum.includes(albumNorm) || albumNorm.includes(candAlbum))) score += 18;
  }
  if (durationSec > 0) {
    const diff = Math.abs(Number(m.duration || 0) - durationSec);
    if (diff <= 2) score += 25;
    else if (diff <= 5) score += 15;
    else if (diff <= 15) score += 5;
    // Mild penalty for wildly different durations, but don't eliminate covers.
    score -= Math.min(diff * 0.2, 20);
  }
  return score;
}

function metaSelectByTitle() {
  return `
    SELECT t.id AS track_id, t.name AS name, t.artist_name AS artist_name,
           t.album_name AS album_name, t.duration AS duration,
           t.last_lyrics_id AS last_lyrics_id
    FROM tracks t
    JOIN lyrics l ON l.id = t.last_lyrics_id
    WHERE t.name_lower = ?
      AND l.has_synced_lyrics = 1
  `;
}

function fetchLyrics(lyricsId: number): LyricRow | null {
  const row = stmt(`
    SELECT id, instrumental, plain_lyrics, synced_lyrics
    FROM lyrics
    WHERE id = ? AND has_synced_lyrics = 1
      AND synced_lyrics IS NOT NULL
    LIMIT 1
  `).get(lyricsId) as LyricRow | undefined;
  if (!row) return null;
  const synced = row.synced_lyrics;
  if (!synced || !String(synced).trim()) return null;
  return row;
}

function metaLookup(
  variants: string[],
  artistNorm: string,
): MetaRow[] {
  if (!variants.length) return [];
  const base = metaSelectByTitle();
  const collected = new Map<number, MetaRow>();
  const add = (rows: MetaRow[]) => {
    for (const r of rows) {
      const id = Number(r.track_id);
      if (!collected.has(id)) collected.set(id, r);
      if (collected.size >= 120) break;
    }
  };

  // Query one exact title at a time. Using `name_lower IN (...)` makes the
  // planner scan the entire has_synced_lyrics index (25M+ rows) instead of
  // using idx_tracks_name_lower.
  if (artistNorm) {
    const exact = stmt(`${base} AND t.artist_name_lower = ? LIMIT 80`);
    const prefix = stmt(`${base} AND t.artist_name_lower LIKE ? LIMIT 80`);
    const contains = stmt(`${base} AND t.artist_name_lower LIKE ? LIMIT 80`);
    for (const titleNorm of variants) {
      add(exact.all(titleNorm, artistNorm) as MetaRow[]);
      if (collected.size >= 30) return [...collected.values()];
    }
    for (const titleNorm of variants) {
      add(prefix.all(titleNorm, `${artistNorm}%`) as MetaRow[]);
      if (collected.size >= 60) return [...collected.values()];
    }
    for (const titleNorm of variants) {
      add(contains.all(titleNorm, `%${artistNorm}%`) as MetaRow[]);
      if (collected.size >= 120) break;
    }
    return [...collected.values()];
  }

  const exact = stmt(`${base} LIMIT 120`);
  for (const titleNorm of variants) {
    add(exact.all(titleNorm) as MetaRow[]);
    if (collected.size >= 120) break;
  }
  return [...collected.values()];
}

const searchCache = new Map<string, Array<ReturnType<typeof toResult>>>();
const SEARCH_CACHE_MAX = 4000;

function cacheGet(key: string) {
  const hit = searchCache.get(key);
  if (hit !== undefined) {
    // refresh LRU order
    searchCache.delete(key);
    searchCache.set(key, hit);
  }
  return hit;
}
function cacheSet(key: string, value: Array<ReturnType<typeof toResult>>) {
  searchCache.set(key, value);
  if (searchCache.size > SEARCH_CACHE_MAX) {
    const first = searchCache.keys().next().value;
    if (first !== undefined) searchCache.delete(first);
  }
}

function search(params: URLSearchParams) {
  const trackRaw = String(params.get("track_name") || "").trim();
  const artistRaw = String(params.get("artist_name") || "").trim();
  const albumRaw = String(params.get("album_name") || "").trim();
  const qRaw = String(params.get("q") || "").trim();
  const durationSec = Number(params.get("duration") || 0) || 0;
  const cacheKey = `${trackRaw}\u0000${artistRaw}\u0000${albumRaw}\u0000${durationSec}\u0000${qRaw}`;
  const cached = cacheGet(cacheKey);
  if (cached !== undefined) return cached;

  const artistNorm = normalize(artistRaw);
  const albumNorm = normalize(albumRaw);
  const titleSource = trackRaw || qRaw;
  const variants = trackCandidates(titleSource, artistRaw);

  let metas = metaLookup(variants, artistNorm);
  if (!metas.length && trackRaw && artistNorm) {
    // Try raw title normalized (already included) and maybe stripped feat tail.
    const strippedFeat = trackRaw.replace(/\s+(?:feat\.?|ft\.?|featuring)\s+.*$/i, " ");
    for (const v of trackCandidates(strippedFeat, artistRaw)) {
      if (!variants.includes(v)) variants.push(v);
    }
    metas = metaLookup(variants, artistNorm);
  }
  if (!metas.length) {
    cacheSet(cacheKey, []);
    return [];
  }

  // Rank metadata in memory; fetch lyrics text only for the best few.
  metas.sort((a, b) =>
    candidateScore(b, artistNorm, albumNorm, durationSec) -
    candidateScore(a, artistNorm, albumNorm, durationSec)
  );
  const top = metas.slice(0, 8);
  const results: Array<ReturnType<typeof toResult>> = [];
  for (const m of top) {
    const l = fetchLyrics(Number(m.last_lyrics_id));
    if (l) results.push(toResult(m, l));
  }
  cacheSet(cacheKey, results);
  return results;
}

function getById(id: number) {
  const row = stmt(`
    SELECT l.id AS lyrics_id, l.instrumental, l.plain_lyrics, l.synced_lyrics,
           t.id AS track_id, t.name, t.artist_name, t.album_name, t.duration
    FROM lyrics l JOIN tracks t ON t.id = l.track_id
    WHERE l.id = ? AND l.has_synced_lyrics = 1
      AND l.synced_lyrics IS NOT NULL
    LIMIT 1
  `).get(id) as (LyricRow & {
    lyrics_id: number; name: string; artist_name: string | null;
    album_name: string | null; duration: number | null;
  }) | undefined;
  if (!row || !row.synced_lyrics || !String(row.synced_lyrics).trim()) return null;
  return {
    id: Number(row.lyrics_id),
    trackName: String(row.name || ""),
    artistName: String(row.artist_name || ""),
    albumName: String(row.album_name || ""),
    duration: Number(row.duration || 0),
    instrumental: !!row.instrumental,
    plainLyrics: row.plain_lyrics ?? null,
    syncedLyrics: row.synced_lyrics,
  };
}

function getOne(params: URLSearchParams) {
  const rows = search(params);
  if (!rows.length) return null;
  const albumNorm = normalize(params.get("album_name") || "");
  const duration = Number(params.get("duration") || 0) || 0;
  if (!albumNorm && !duration) return rows[0];
  return [...rows].sort((a, b) => {
    let sa = 0, sb = 0;
    if (albumNorm) {
      const aa = normalize(a.albumName), ab = normalize(b.albumName);
      if (aa === albumNorm) sa += 100; else if (aa.includes(albumNorm) || albumNorm.includes(aa)) sa += 40;
      if (ab === albumNorm) sb += 100; else if (ab.includes(albumNorm) || albumNorm.includes(ab)) sb += 40;
    }
    if (duration) {
      sa -= Math.min(Math.abs(a.duration - duration), 60);
      sb -= Math.min(Math.abs(b.duration - duration), 60);
    }
    return sb - sa;
  })[0];
}

function jsonResponse(data: unknown, status = 200, extraHeaders: Record<string, string> = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", ...extraHeaders },
  });
}

const KEEPALIVE_MS = Number(Deno.env.get("LRCLIB_KEEPALIVE_MS") ?? "0");
if (Number.isFinite(KEEPALIVE_MS) && KEEPALIVE_MS > 0) {
  try {
    new Worker(new URL("./lrclib_local_keepalive.ts", import.meta.url), {
      type: "module",
    });
  } catch (err) {
    console.error("keepalive worker failed to start", err);
  }
}

Deno.serve({ hostname: HOST, port: PORT, onListen: () => {
  console.log(`LRCLIB local wrapper: http://${HOST}:${PORT}  db=${DB_PATH}`);
} }, (req) => {
  const t0 = performance.now();
  try {
    const url = new URL(req.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";
    if (req.method !== "GET" && req.method !== "HEAD") {
      return jsonResponse({ statusCode: 405, message: "Method Not Allowed" }, 405);
    }
    if (path === "/health" || path === "/") {
      return jsonResponse({ ok: true, mode: "local", db_path: DB_PATH, uptime_s: Math.round((Date.now() - startedAt) / 1000) });
    }
    if (path === "/api/search") {
      const rows = search(url.searchParams);
      return jsonResponse(rows, 200, { "x-lrclib-local-ms": (performance.now() - t0).toFixed(1) });
    }
    if (path === "/api/get") {
      const row = getOne(url.searchParams);
      if (!row) return jsonResponse({ statusCode: 404, name: "NotFound", message: "Track not found" }, 404);
      return jsonResponse(row, 200, { "x-lrclib-local-ms": (performance.now() - t0).toFixed(1) });
    }
    const getMatch = path.match(/^\/api\/get\/(\d+)$/);
    if (getMatch) {
      const row = getById(Number(getMatch[1]));
      if (!row) return jsonResponse({ statusCode: 404, name: "NotFound", message: "Track not found" }, 404);
      return jsonResponse(row, 200, { "x-lrclib-local-ms": (performance.now() - t0).toFixed(1) });
    }
    return jsonResponse({ statusCode: 404, name: "NotFound", message: "Not found" }, 404);
  } catch (err) {
    console.error("wrapper error", err);
    return jsonResponse({ statusCode: 500, message: String(err) }, 500);
  }
});
