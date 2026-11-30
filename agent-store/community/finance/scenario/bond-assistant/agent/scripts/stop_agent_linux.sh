#!/usr/bin/env bash
# 停止 bond-assistant Agent HTTP 服务（Linux）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PID_FILE="$ROOT/.bond-agent.pid"

if [ ! -f "$PID_FILE" ]; then
  echo "No pid file: $PID_FILE"
  exit 0
fi

PID="$(cat "$PID_FILE")"
if kill -0 "$PID" 2>/dev/null; then
  kill "$PID"
  echo "Stopped bond-assistant Agent (pid $PID)"
else
  echo "Process $PID not running"
fi
rm -f "$PID_FILE"
