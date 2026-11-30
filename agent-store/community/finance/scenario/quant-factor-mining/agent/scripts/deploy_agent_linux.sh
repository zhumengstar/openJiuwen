#!/usr/bin/env bash
# agent-store：部署 quant-factor-mining Agent HTTP 服务（Linux）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> [agent-store] deploy quant-factor-mining Agent (Linux)"
echo "Root: $ROOT"

if [ -f "$ROOT/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT/.env"
  set +a
  echo "Loaded .env"
fi

PYTHON="${PYTHON:-$(command -v python3 2>/dev/null || command -v python)}"
[ -n "$PYTHON" ] || { echo "python not found"; exit 127; }

VENV="$ROOT/.venv-agent"
if [ ! -x "$VENV/bin/python" ]; then
  echo "==> Create venv: $VENV"
  "$PYTHON" -m venv "$VENV"
fi

WS_SKILL="$ROOT/../../../workshop/skills/quant-factor-mining/SKILL.md"
[ -f "$WS_SKILL" ] || { echo "缺少本地 workshop Skill: $WS_SKILL"; exit 1; }

echo "==> Install quant-factor-mining-agent (editable)"
"$VENV/bin/pip" install -U pip wheel
"$VENV/bin/pip" install -e "$ROOT[runtime]"

PORT="${FACTOR_AGENT_PORT:-8092}"
HOST="${FACTOR_AGENT_HOST:-0.0.0.0}"
PID_FILE="$ROOT/.quant-factor-agent.pid"
LOG_FILE="$ROOT/logs/quant-factor-agent.log"
mkdir -p "$ROOT/logs"

if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "Agent already running (pid $(cat "$PID_FILE")). Run scripts/stop_agent_linux.sh first."
  exit 1
fi

echo "==> Start uvicorn on ${HOST}:${PORT}"
nohup "$VENV/bin/quant-factor-agent-serve" --host "$HOST" --port "$PORT" >>"$LOG_FILE" 2>&1 &
echo $! >"$PID_FILE"
sleep 8

if curl -sf "http://127.0.0.1:${PORT}/health" >/dev/null; then
  echo "OK: Agent health -> http://127.0.0.1:${PORT}/health"
  echo "Log: $LOG_FILE"
else
  echo "WARN: health check failed; see $LOG_FILE"
  exit 1
fi
