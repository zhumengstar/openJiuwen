#!/usr/bin/env bash
# agent-store：部署 bond-assistant Agent HTTP 服务（Linux）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> [agent-store] deploy bond-assistant Agent (Linux)"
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

WS_SKILL="$ROOT/../../workshop/skills/bond-quote-parse/SKILL.md"
WS_PROMPT="$ROOT/../../workshop/skills/bond-quote-parse/references/system_prompt_v5.txt"
AGENT_PARSE="$ROOT/agent/bond_quote/parse_api.py"
[ -f "$WS_SKILL" ] || { echo "缺少 workshop Skill: $WS_SKILL"; exit 1; }
[ -f "$WS_PROMPT" ] || { echo "缺少 Skill 提示词: $WS_PROMPT"; exit 1; }
[ -f "$AGENT_PARSE" ] || { echo "缺少 Agent 解析编排: $AGENT_PARSE"; exit 1; }

echo "==> Install bond-assistant-agent (editable)"
"$VENV/bin/pip" install -U pip wheel
"$VENV/bin/pip" install -e "$ROOT/agent[runtime]"

PORT="${BOND_AGENT_PORT:-8090}"
HOST="${BOND_AGENT_HOST:-0.0.0.0}"
PID_FILE="$ROOT/.bond-agent.pid"
LOG_FILE="$ROOT/logs/bond-agent.log"
mkdir -p "$ROOT/logs"

if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "Agent already running (pid $(cat "$PID_FILE")). Run scripts/stop_agent_linux.sh first."
  exit 1
fi

echo "==> Start uvicorn on ${HOST}:${PORT}"
nohup "$VENV/bin/bond-agent-serve" --host "$HOST" --port "$PORT" >>"$LOG_FILE" 2>&1 &
echo $! >"$PID_FILE"
sleep 15

if curl -sf "http://127.0.0.1:${PORT}/health" >/dev/null; then
  echo "OK: Agent health -> http://127.0.0.1:${PORT}/health"
  echo "Log: $LOG_FILE"
else
  echo "WARN: health check failed; see $LOG_FILE"
  exit 1
fi
