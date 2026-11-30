#!/usr/bin/env bash
# Bootstrap bond-assistant: venv + deps
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> bond-assistant bootstrap"
echo "Root: $ROOT"

if [ -f "$ROOT/.env" ]; then
  # shellcheck disable=SC1091
  set -a
  source "$ROOT/.env"
  set +a
  echo "Loaded .env"
fi

PYTHON="${PYTHON:-$(command -v python3 2>/dev/null || command -v python)}"
[ -n "$PYTHON" ] || { echo "python not found"; exit 127; }

echo "==> Create venv (if missing)"
if [ ! -x "$ROOT/backend/venv/bin/python" ] && [ ! -x "$ROOT/backend/venv/Scripts/python.exe" ]; then
  "$PYTHON" -m venv "$ROOT/backend/venv"
fi

if [ -x "$ROOT/backend/venv/bin/pip" ]; then
  PIP="$ROOT/backend/venv/bin/pip"
elif [ -x "$ROOT/backend/venv/Scripts/pip.exe" ]; then
  PIP="$ROOT/backend/venv/Scripts/pip.exe"
else
  echo "venv pip not found"; exit 1
fi

echo "==> Install requirements"
"$PIP" install -U pip wheel
"$PIP" install -r "$ROOT/requirements.txt"
if [ -f "$ROOT/agent/pyproject.toml" ]; then
  echo "==> Install agent package (editable)"
  "$PIP" install -e "$ROOT/agent[runtime]"
fi

echo "==> Bootstrap done."
echo "Next: edit .env (DB_* + BOND_QUOTE_API_*), init sql, then ./scripts/start.sh"
