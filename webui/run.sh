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
exec "$VENV/bin/python" webui/server.py "$@"
