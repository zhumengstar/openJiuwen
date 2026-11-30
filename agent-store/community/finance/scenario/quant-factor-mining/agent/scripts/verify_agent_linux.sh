#!/usr/bin/env bash
# agent-store：验收 quant-factor-mining（Linux）— 健康检查
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

BASE="${FACTOR_AGENT_URL:-http://127.0.0.1:${FACTOR_AGENT_PORT:-8092}}"

echo "==> [agent-store] verify quant-factor-mining (Linux) against $BASE"

if [ -f "$ROOT/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT/.env"
  set +a
fi

resp="$(curl -sf "$BASE/health")"
echo "$resp"
if ! echo "$resp" | grep -q '"workshop_loaded"[[:space:]]*:[[:space:]]*true'; then
  echo "workshop_loaded is false"
  exit 1
fi
if ! echo "$resp" | grep -q '"llm_configured"[[:space:]]*:[[:space:]]*true'; then
  echo "WARN: llm_configured is false（对话将不可用）"
fi
echo "OK: verify done"
