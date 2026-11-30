#!/usr/bin/env bash
# agent-store：运行 bond-assistant 验收测试（Linux）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

BASE="${BOND_AGENT_URL:-http://127.0.0.1:${BOND_AGENT_PORT:-8090}}"
export BOND_AGENT_URL="$BASE"

echo "==> [agent-store] verify bond-assistant (Linux) against $BASE"

if [ -f "$ROOT/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT/.env"
  set +a
fi

if command -v curl >/dev/null 2>&1; then
  curl -sf "$BASE/health" | head -c 500
  echo ""
fi

VENV="${VERIFY_VENV:-$ROOT/.venv-agent}"
PY="$VENV/bin/python"
if [ ! -x "$PY" ]; then
  echo "Run scripts/deploy_agent_linux.sh first (creates .venv-agent)"
  exit 1
fi

WS_SKILL="$ROOT/../../workshop/skills/bond-quote-parse/SKILL.md"
[ -f "$WS_SKILL" ] || { echo "缺少 workshop Skill: $WS_SKILL"; exit 1; }

agent_running() {
  local pf="$ROOT/.bond-agent.pid"
  [ -f "$pf" ] || return 1
  local pid
  pid="$(tr -d ' \r\n' < "$pf")"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null
}

if ! "$PY" -c "import bond_quote" 2>/dev/null; then
  if agent_running; then
    echo "bond_quote 无法导入且 Agent 仍在运行。"
    echo "请先: ./scripts/stop_agent_linux.sh && ./scripts/deploy_agent_linux.sh"
    exit 1
  fi
  echo "==> Install bond-assistant-agent (editable, agent stopped)"
  "$PY" -m pip install -q -e "$ROOT/agent[runtime]"
  "$PY" -c "import bond_quote"
fi

echo "==> Install test dependencies"
"$PY" -m pip install -q -r "$ROOT/testcase/e2e/requirements-dev.txt"

echo "==> pytest"
"$PY" -m pytest "$ROOT/testcase/ut" "$ROOT/testcase/e2e/test-case-001" "$ROOT/testcase/e2e/test-case-002" -v --tb=short

echo "OK: verify done"
