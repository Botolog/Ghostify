#!/usr/bin/env bash
# Start the local LRCLIB SQLite wrapper (Deno + node:sqlite) in the background.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DATA_DIR="${GHOSTIFY_WEB_DATA:-$HOME/.ghostify-web}"
mkdir -p "$DATA_DIR"
PIDFILE="$DATA_DIR/lrclib_local_wrapper.pid"
LOGFILE="$DATA_DIR/lrclib_local_wrapper.log"
HOST="${LRCLIB_LOCAL_HOST:-127.0.0.1}"
PORT="${LRCLIB_LOCAL_PORT:-8766}"
DB="${LRCLIB_DB_PATH:-/run/media/botolog/31ce6bfa-25bb-4b26-949f-44e0ee421d25/lrclib-db-dump-classic-20261212T131152Z.sqlite3}"

if [ -f "$PIDFILE" ]; then
  OLD="$(cat "$PIDFILE" 2>/dev/null || true)"
  if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
    echo "LRCLIB local wrapper already running (pid $OLD) on http://$HOST:$PORT"
    exit 0
  fi
fi
if [ ! -f "$DB" ]; then
  echo "LRCLIB SQLite dump not found: $DB" >&2
  exit 1
fi
if ! command -v deno >/dev/null 2>&1; then
  echo "deno is required to run the LRCLIB local wrapper" >&2
  exit 1
fi
export LRCLIB_DB_PATH="$DB" LRCLIB_LOCAL_HOST="$HOST" LRCLIB_LOCAL_PORT="$PORT"
nohup setsid deno run \
  --allow-read \
  --allow-net="$HOST:$PORT" \
  --allow-env \
  "$ROOT/webui/lrclib_local_wrapper.ts" >> "$LOGFILE" 2>&1 &
echo $! > "$PIDFILE"
for _ in $(seq 1 100); do
  if curl -sf --max-time 1 "http://$HOST:$PORT/health" >/dev/null 2>&1; then break; fi
  sleep 0.2
done
echo "Started LRCLIB local wrapper (pid $(cat "$PIDFILE")) on http://$HOST:$PORT"
