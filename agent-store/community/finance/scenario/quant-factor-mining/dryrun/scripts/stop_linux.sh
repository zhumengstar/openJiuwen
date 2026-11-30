#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PIDFILE="$ROOT/.factor-mining.pid"
if [[ -f "$PIDFILE" ]]; then
  pid="$(tr -d ' \n\r' < "$PIDFILE")"
  if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
    kill "$pid" || true
    echo "Stopped pid $pid"
  fi
  rm -f "$PIDFILE"
else
  echo "No pid file"
fi
