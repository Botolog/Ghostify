#!/usr/bin/env bash
# Convenience launcher: creates/reuses webui/.venv and starts the server.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VENV="$ROOT/webui/.venv"
cd "$ROOT"
if [ ! -x "$VENV/bin/python" ]; then
  echo "Creating virtual environment in webui/.venv ..."
  python3 -m venv "$VENV"
  "$VENV/bin/python" -m pip install --upgrade pip
  "$VENV/bin/python" -m pip install -r webui/requirements.txt
fi
# Start the local LRCLIB SQLite wrapper unless online mode was requested.
if [ "${GHOSTIFY_LRCLIB_BACKEND:-local}" != "online" ] && command -v deno >/dev/null 2>&1; then
  if [ -f "${LRCLIB_DB_PATH:-/run/media/botolog/31ce6bfa-25bb-4b26-949f-44e0ee421d25/lrclib-db-dump-classic-20261212T131152Z.sqlite3}" ]; then
    bash "$ROOT/webui/start_lrclib_wrapper.sh" || true
  fi
fi
exec "$VENV/bin/python" webui/server.py "$@"
