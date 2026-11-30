#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ -f .env ]]; then
  set -a
  # shellcheck disable=SC1091
  source .env
  set +a
fi

PYTHON="${PYTHON:-python3}"
VENV="$ROOT/.venv"
if [[ ! -x "$VENV/bin/python" ]]; then
  "$PYTHON" -m venv "$VENV"
  "$VENV/bin/pip" install -U pip
  "$VENV/bin/pip" install -r "$ROOT/backend/requirements.txt"
fi

PORT="${FACTOR_FLASK_PORT:-8520}"
HOST="${FACTOR_FLASK_HOST:-0.0.0.0}"
PIDFILE="$ROOT/.factor-mining.pid"
LOGDIR="$ROOT/logs"
mkdir -p "$LOGDIR"

if [[ -f "$PIDFILE" ]]; then
  oldpid="$(tr -d ' \n\r' < "$PIDFILE")"
  if [[ -n "$oldpid" ]] && kill -0 "$oldpid" 2>/dev/null; then
    kill "$oldpid" || true
    sleep 1
  fi
  rm -f "$PIDFILE"
fi

nohup "$VENV/bin/python" "$ROOT/backend/app.py" >> "$LOGDIR/flask.log" 2>&1 &
echo $! > "$PIDFILE"
sleep 2
curl -sf "http://127.0.0.1:${PORT}/api/health" && echo
echo "OK quant-factor-mining on http://127.0.0.1:${PORT}/"
