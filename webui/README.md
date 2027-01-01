# Ghostify Web UI

A local browser interface for the existing Ghostify Python backend. It does **not**
reimplement the Android app's download / metadata / lyrics logic: `webui/backend.py`
loads `app/app/src/main/python/ghostify_dl.py` (and the vendored packages in
`app/app/python-*`) directly, then adds a small SQLite library + download queue +
HTTP layer on top.

## Features

- Save public **Spotify** or **YouTube** playlists by pasting a URL (preview first, then save)
- **Download playlists** or single tracks with live progress, concurrency control,
  pause/resume, and queued-cancel
- **Re-sync** playlists against their origin using the same diff rules as Android
  (new tracks added, removed tracks deleted from disk, downloaded tracks untouched)
- **Lyrics**: LRCLIB (lrclib.net) is the only lyrics provider; synced LRC is
  preferred with LRCLIB plain-text fallback. Legacy provider paths (NetEase,
  syncedlyrics, Genius, Musixmatch, AZLyrics) are removed, including download-time
  lyric fetching. **Every** lrclib.net request (all endpoints, search and any
  future LRCLIB call) goes through one process-wide queued limiter in
  `webui/lrclib_client.py`: requests wait in a queue and are hard-capped at
  **40 requests per rolling 60 seconds total**. Cached lyrics consume no slots.
- **Sync lyrics**: live LRC highlighting while playing, click a line to seek,
  per-track sync offset, an LRC editor with line timestamps / "Now" stamping /
  shift-all, and one-click sync buttons in the main player:
  - **⚡ Rigid Sync** runs the rigid aligner's current best ONNX model
    (`export/vocal_encoder_int8.onnx`, auto-reloaded when re-exported) over the
    full song and saves the globally shifted LRC with `lyrics_source="rigid-align"`
    and offset 0.
  - **⚡ Non-rigid Sync** runs the non-rigid ONNX ensemble
    (`export/nonrigid_encoder_fp32.onnx` + `nonrigid_refiner_ensemble_fp32.onnx` +
    `nonrigid_meta.json`), combining the two best checkpoints
    `checkpoints/nonrigid_best/best_model.pt` and
    `checkpoints/nonrigid_best_b/best_model.pt` with dual-anchor (`p0`/rough)
    confidence selection and Viterbi per-line decoding, then saves the per-line
    corrected LRC with `lyrics_source="nonrigid-align"` and offset 0.
- Browser audio player with seek, volume, shuffle, repeat (off/all/one), queue,
  sleep timer, and Media Session metadata. When an AI timing result exists for the track,
  the regular player's lyrics pane shows **both models** (Cohere 2.0 nano vs Cohere 2.0)
  side by side with their timing/slowdown, plus Lyrics / Nano / 2.0 / Both view switches,
  synchronized per-column highlighting, estimated-line markers and click-to-seek.
- Edit track metadata, rename/sort/reorder/delete tracks and playlists
- Local library search
- **Align Dataset** tab: random unapproved song with timed lyrics (auto-fetched if missing),
  playback starting at the first lyric line, fast keyboard offset shifting, first-lines
  loop, approve/reject with reasons (persisted in browser localStorage), progress stats,
  batch missing-lyrics fetch, rigid ONNX alignment, and approved JSONL dataset export
- **Auto alignment dataset generation**: batch-run Cohere 2.0 full on downloaded songs
  and align each song's original internet lyrics to the generated word timings in one of
  two selectable modes:
  - **Rigid (global Δt)**: one offset for every line; auto-approve high-confidence matches
    by saving the original timed lyrics shifted by Δt (never the generated text) + audio
    path.
  - **Non-rigid (per-line timings)**: each original lyric line gets its own start time
    from its first Cohere 2.0 word; missing or low-confidence lines are estimated from
    the nearest reliable lines before/after, repeated lines map to their own ordered
    occurrence, and approval overwrites the lyric timings with the original text +
    calculated per-line timestamps (no global Δt). Plain internet lyrics are accepted in
    this mode because all timings are computed.
  
  Low-confidence matches stay in a review queue with full line/word/timing diagnostics.
  Live dashboard shows current song/stage/progress plus approved and rejected lists; manual
  approval (custom Δt for rigid, calculated timings for non-rigid), reject/re-run,
  pause/resume, clear pending and approved-JSONL export are available.
  - **✨ Fetch lyrics for all lyricless songs**: background collector with live
    progress/pause/resume/stop that tries LRCLIB for every song in the library
    without lyrics, storing found lyrics and using the shared 40 requests/minute
    LRCLIB queue.
  - **🗑 Full reset dataset**: stops the current pipeline/GPU worker and deletes
    all auto-align tasks/results, ASR tasks/results/temp stems, and resets song
    lyrics saved by auto-align so the dataset can be rebuilt from scratch.
- **AI lyric timing** (GPU): separate vocals once with htdemucs (`audio-separator`),
  transcribe the same vocals with **both** Cohere `cohere-transcribe-2.0-nano` and
  `cohere-transcribe-2.0` (word timestamps), then align each model's words to the online
  reference's exact line breaks/text (or split ASR lines when no reference matches) and
  emit line-start-only LRC. Results are shown **side by side** with per-model timing and
  the measured slowdown of 2.0 vs 2.0 nano; each model has its own raw LRC, ASR words,
  copy and save-to-song action. Only the requested Cohere model is loaded per task
  (auto-align uses full 2.0 only) with explicit single-GPU placement so accelerate
  never offloads parameters to CPU/disk; long audio is aligned per chunk to keep
  timestamps exact. Queue one song or **all downloaded songs**,
  pause/resume/clear pending, and inspect every generated line, word timestamp, matched
  reference line, estimated line, raw LRC and audio seek point before saving to the song.
- Settings: bitrate, concurrency, storage directory, auto-download, auto-fetch lyrics,
  loop playlists, hide failed tracks, extra `yt-dlp` args
- Diagnostics panel showing the Python libraries loaded from the app backend

## Setup

System requirements:

- Python 3.10+ (tested on Python 3.14)
- `ffmpeg` on `PATH` (with `libmp3lame`)
- **Deno** or **Node.js >= 22** on `PATH` for current YouTube downloads
  (yt-dlp 2026 needs a JS runtime for YouTube challenges)

```bash
# From the repository root
./webui/run.sh
```

`run.sh` creates `webui/.venv`, installs `webui/requirements.txt`, and starts the
server on <http://127.0.0.1:8765>.

Manual equivalent:

```bash
python3 -m venv webui/.venv
webui/.venv/bin/pip install -r webui/requirements.txt
webui/.venv/bin/python webui/server.py
```

Options:

```bash
webui/.venv/bin/python webui/server.py --host 127.0.0.1 --port 8765 \
  --data-dir ~/.ghostify-web --music-dir ~/.ghostify-web/music
```

Environment variables `GHOSTIFY_WEB_DATA`, `GHOSTIFY_WEB_MUSIC`, and
`GHOSTIFY_JS_RUNTIME` are also supported. The default data directory is
`~/.ghostify-web` (SQLite DB + `music/` downloads).

### Local LRCLIB SQLite wrapper (no rate limit)

The web UI defaults to a local LRCLIB wrapper backed by the full SQLite dump at
`/run/media/botolog/31ce6bfa-25bb-4b26-949f-44e0ee421d25/lrclib-db-dump-classic-20261212T131152Z.sqlite3`
(SSD copy, override with `LRCLIB_DB_PATH`). It only returns tracks whose latest
lyrics entry has non-empty timed (`synced_lyrics`) lyrics.

```bash
./webui/start_lrclib_wrapper.sh   # http://127.0.0.1:8766 (Deno + node:sqlite)
```

`webui/lrclib_client.py` has a single backend switch:

- `GHOSTIFY_LRCLIB_BACKEND=local` (default): every LRCLIB request goes to
  `GHOSTIFY_LRCLIB_LOCAL_URL` (default `http://127.0.0.1:8766`). The 40/min
  queue limiter and 429 cooldown guard are **disabled** in local mode.
- `GHOSTIFY_LRCLIB_BACKEND=online`: requests go to `https://lrclib.net` through
  the global 40-requests-per-60-seconds queued limiter and cooldown guard.

Wrapper endpoints: `GET /api/search`, `GET /api/get`, `GET /api/get/<id>`,
`GET /health`. `GET /api/lrclib/status` reports the active backend and whether
the rate limit is enabled.

### AI lyric timing prerequisites

The web server itself runs from `webui/.venv`, but GPU generation runs in a
persistent worker launched with `~/global/bin/python` (override with
`GHOSTIFY_ASR_PYTHON`). That interpreter needs `torch`, `transformers`,
`audio-separator`, `demucs`, `librosa`, `soundfile`, `numpy` and GPU access.
The worker loads htdemucs + both cached Cohere models (2.0 nano ~0.9 GB and
2.0 ~4.3 GB) once and reuses them across the songs of an active batch; the first
run downloads the 2.0 weights from Hugging Face. Both models share one vocal
separation pass, and each result stores per-model lines/LRC/words plus
transcription and pipeline timings and the slowdown ratio. Temporary vocal stems
are deleted after each song. Queue state lives in SQLite (`asr_tasks`), results
in `<data-dir>/asr/results/<song_id>.json`, and worker logs in
`<data-dir>/asr/worker.log`. Pending/running tasks resume after a server restart.

**Idle model unloading:** when the queue becomes idle (or is paused with no
running task), the manager waits `GHOSTIFY_ASR_IDLE_TIMEOUT` seconds (default
`60`; set `0` to unload immediately at queue end, negative to disable for
debugging) and then sends the worker a `shutdown` control message. The worker
runs `GpuPipeline.unload()` (drops htdemucs/Cohere models, clears stems and the
CUDA cache, collects garbage) and exits, returning all VRAM **and** RAM/CUDA
threads to the OS. The next queued task transparently starts a fresh worker and
lazily reloads the models. `POST /api/asr/unload` requests the same unload
manually (immediately when idle, or right after the current song finishes).
`GET /api/asr/status` reports `models_loaded` / `worker_loaded`,
`worker_idle_s`, `idle_timeout_s`, `unload_requested`, `last_unloaded_at` and
`last_unload_reason` alongside the worker PID and queue counts.

### Auto alignment dataset generation

The **Auto alignment dataset generation** tab in the sidebar builds a lyrics
dataset from downloaded songs in either **rigid** (one global Δt) or **non-rigid**
(per-line calculated timestamps) mode. The mode selector persists in browser
localStorage and applies to new batch runs, retries and per-song re-runs; each
task stores its own `params.mode` so mixed queues are processed according to each
task's mode.

1. **Generate dataset (all downloaded)** first fetches missing LRCLIB lyrics for
   downloaded songs that have valid audio but no stored lyrics (parallel
   prefetch, results stored on the song), then queues only downloaded songs with
   fetched lyrics; songs with no lyrics found are skipped and reported in the
   summary (`fetched_lyrics`, `lyrics_fetch_attempted`, `skipped_no_lyrics`).
   **Only songs with lyrics** queues only songs that already have stored lyrics
   (no fetching). **Re-run all** performs the same lyric prefetch and force
   re-runs every downloaded song with lyrics, including approved/rejected ones.
2. Resolve the **original** lyrics from LRCLIB (lrclib.net; stored
   non-`asr`/non-`auto-align` lyrics are a fallback). In rigid mode plain
   lyrics are rejected with reason `plain_lyrics`; in non-rigid mode plain lyrics
   are accepted because all timestamps are calculated. Missing/empty lyrics are
   kept for review with reasons `no_online_lyrics` / `empty_lyrics`.
3. Reuse an existing Cohere 2.0 full result (`models.full.words` in
   `<data-dir>/asr/results/<song_id>.json`) when present; otherwise enqueue a
   full-only ASR task (`models=["full"]`) through the normal GPU worker. Legacy
   nano-only results are re-run with 2.0 full.
4. Align original lyric tokens to Cohere 2.0's generated word tokens with a global
   monotonic LCS/fuzzy token aligner, so repeated lines map to their own ordered
   occurrence.
   - **Rigid mode**: original lyrics must be timed. Each matched line proposes
     `Δt = first matched ASR word start − original line start`; one global Δt is
     selected by weighted support within ±1500 ms plus weighted-median refinement.
     Every original line is shifted by that same Δt on a strictly increasing 10 ms
     grid (no per-line retiming). Auto-approval requires all checks: success score
     ≥ 0.72 (`0.45·token coverage + 0.25·line success rate + 0.15·matched line
     ratio + 0.15·timing inlier ratio`), token coverage ≥ 0.55, matched line ratio
     ≥ 0.55, timing inlier ratio ≥ 0.75 (±1500 ms residual), and at least 2
     timing-inlier lines.
   - **Non-rigid mode**: no global Δt. A line is **reliable** when its first token
     maps to an ASR token and its line token coverage is sufficient (≥ 0.5 for an
     exact first-word match; ≥ 0.75 for a fuzzy first-word match). Its calculated
     start time is the first matched Cohere 2.0 word start. Lines whose first word
     is missing or low confidence are **estimated** using their original LRCLIB
     timing proportion between the surrounding reliable lines (e.g. if line B is
     40/60 of the way from line A to line C in the LRCLIB lyrics, it is placed at
     the same fraction between A's and C's generated timestamps), including runs
     with multiple missing lines. Up to 2 reliable anchors before and 2 after the
     missing block provide local context for extrapolation at the head/tail and a
     local original→generated-time mapping fallback; plain lyrics without original
     timestamps fall back to line-position interpolation and spacing extrapolation.
     Times are snapped to a strictly increasing 10 ms grid. Auto-approval
     requires success score ≥ 0.65 (`0.45·token coverage + 0.30·reliable line ratio
     + 0.25·exact first-word ratio`), token coverage ≥ 0.55, reliable line ratio ≥
     0.55, and at least 2 reliable lines (`NONRIGID_ALIGN_THRESHOLDS` in
     `webui/auto_align.py`; returned as `nonrigid_thresholds` by the status API).
5. Approval behavior:
   - **Rigid**: song lyrics become the **original** timed internet lyrics shifted
     by the global Δt (`lyrics_source="auto-align"`, `offset_ms=0`); generated ASR
     lines are kept only as evidence.
   - **Non-rigid**: song lyrics become the **original lyric text with calculated
     per-line timestamps** (`calculated_lrc` / `shifted_lrc`), overwriting the old
     timings; no global Δt is used (`delta_ms=None`). Reviewers can approve a
     rejected non-rigid result with the same calculated output.
   - Low-scoring songs stay in the **Rejected / Needs review** list with metrics,
     failed checks, original vs generated lines, coverage/status/estimation
     evidence, matched 2.0 words and warnings. Rigid reviewers may supply a custom
     Δt (±3,600,000 ms clamp); non-rigid manually approves calculated timings;
     tasks can be rejected or re-run.

The dashboard polls `/api/auto-align/status` and shows live current stage/progress,
queue/approved/rejected counts, mode threshold summary, searchable task tabs with
per-task mode chips, a per-song audio preview with clickable original/calculated
timestamps, original LRC, generated 2.0 lines, calculated/shifted LRC and line
mapping (including first-word match, reliability, estimated-from evidence and
per-line tokens for non-rigid). Batch controls: **Generate dataset (all
downloaded)**, **Only songs with lyrics**, **Retry rejected**, **Re-run all**,
pause/resume, clear pending, refresh and **Export approved JSONL**. Results are
written to `<data-dir>/auto_align/results/<song_id>.json`; task ledger state is
stored in SQLite `auto_align_tasks` and resumes pending/running tasks after restart.

Auto-align endpoints accept an optional `mode` (`rigid` or `nonrigid`, with
aliases `non-rigid`/`per-line`) on enqueue requests; `retry-rejected` without a
mode preserves each rejected task's existing mode. Endpoints:
`GET /api/auto-align/status`, `GET /api/auto-align/tasks`,
`GET /api/auto-align/export`, `GET /api/auto-align/songs/<song_id>`,
`POST /api/auto-align/enqueue-all` (body options: `only_with_lyrics` default
`true`, `fetch_missing_lyrics`, `force`, `retry_rejected`, `mode`),
`POST /api/auto-align/retry-rejected`, `POST /api/auto-align/reset-all`,
missing-lyrics collector: `GET /api/lyrics/collect-missing/status`,
`POST /api/lyrics/collect-missing[/start|/pause|/resume|/cancel]`,
`POST /api/auto-align/pause|resume|clear-pending`, and
`POST /api/auto-align/songs/<song_id>/enqueue|approve|reject`.

Approved export (`GET /api/auto-align/export`) returns JSON records with
`song_id`, `title`, `artists`, `album`, `duration_ms`, `audio_path`,
`alignment_mode` / `mode`, `lyrics_source`, `original_lyrics`, `calculated_lrc`
(non-rigid), `shifted_lrc`, `line_timings` (`line_index`, `text`, `time_ms`,
`original_time_ms`, `source`, `reliable`, `estimated`, `matched_words`),
`saved_lyrics_source`, `delta_ms` (global offset for rigid, `null` for non-rigid),
`success_score`, `metrics`, `approved_at` and `approved_manually`. Result JSON
files include the full analysis: `mode`/`alignment_mode`, `original_lyrics`,
`reference`, `generated` (Cohere 2.0 words/lines/LRC), `delta_ms`, `metrics`,
`checks`, `thresholds`, `lines` (with per-line `reliable`, `estimated`, `status`,
`source`, `first_word`, `matched_words`, `asr_time_ms`, `calculated_time_ms`,
`estimated_from`, `match_confidence`), `calculated_lrc`, `shifted_lrc`, and
`warnings`.

If YouTube asks you to sign in / says "confirm you're not a bot", add yt-dlp
arguments in Settings, for example:

- `--cookies-from-browser firefox`
- `--cookies /path/to/cookies.txt`

## Files

| File | Purpose |
|---|---|
| `webui/server.py` | Stdlib `ThreadingHTTPServer`: JSON API, static files, Range audio streaming |
| `webui/backend.py` | Imports `ghostify_dl`; SQLite library; sync diff; download queue; lyrics adapter |
| `webui/asr_manager.py` | Persistent ASR task queue, reference resolution, worker supervision, result files |
| `webui/asr_pipeline.py` | GPU worker (htdemucs + both Cohere models' word timestamps/timings) and reference/ASR line alignment logic |
| `webui/auto_align.py` | Rigid (global Δt) and non-rigid (per-line first-word + neighbor estimation) original-lyrics→Cohere 2.0 alignment, confidence checks and LRC output |
| `webui/auto_align_manager.py` | Persistent auto-align task queue with per-task mode, online lyric resolution, full-model ASR reuse/queueing, mode-aware approval/rejection and result JSON |
| `webui/lyrics.py` | LRCLIB-only (lrclib.net) synced/plain lyric resolver with cooldown/cache |
| `webui/lrclib_client.py` | Swappable LRCLIB client: local SQLite wrapper (default, no rate limit) or online lrclib.net queued at 40 requests/60s |
| `webui/lrclib_local_wrapper.ts` | Deno + node:sqlite LRCLIB-compatible local API over the full LRCLIB SQLite dump (timed lyrics only) |
| `webui/start_lrclib_wrapper.sh` | Background launcher for the local LRCLIB wrapper |
| `webui/lyrics_collector.py` | Background collector fetching LRCLIB lyrics for all lyricless songs with progress/pause/stop |
| `webui/rigid_aligner.py` | In-process ONNX rigid aligner best model used by the main-player Rigid Sync button and Align Dataset tab |
| `webui/nonrigid_aligner.py` | In-process ONNX non-rigid per-line aligner ensemble (`nonrigid_best` + `nonrigid_best_b`) used by the main-player Non-rigid Sync button |
| `webui/static/` | Vanilla HTML/CSS/JS single-page UI (no build step, no CDN) |
| `webui/requirements.txt` | Desktop dependencies missing from the Android/Chaquopy environment |
| `webui/run.sh` | Convenience venv + launcher script |

## Backend reuse map

| Web feature | Existing function in `ghostify_dl.py` |
|---|---|
| Spotify metadata | `fetch_playlist()` (with `resolve_yt: false`, like the Android bridge) |
| YouTube metadata | `fetch_playlist_youtube()` |
| Track download | `make_downloader()`, `download()`, `shutdown()` |
| Lyrics | Replaced in the web UI by the LRCLIB-only `webui/lyrics.py` resolver; `make_downloader(lyrics_providers=[])` disables legacy download-time lyric providers |
| Temp cleanup | `cleanup_temp()` |
| Diagnostics | `library_diagnostics_report()`, `boot_probe()` |

Playlist diff rules mirror Android's `SyncUseCase` / `SyncDiff`: tracks are matched
by `spotify_id` (or YouTube video id), metadata edits made by the user survive sync,
in-flight downloads are not clobbered, and removed tracks have their local files deleted.

## Notes / limitations

- Public playlists only (same as Android v1); no Spotify login.
- Browser playback only plays downloaded MP3 files; the server streams them with
  HTTP Range support so seeking works.
- Changing the music storage directory only affects new downloads; existing rows keep
  their absolute file paths.
- The Android app's Spotify/mStream sync and APK updater are not part of this web UI.
