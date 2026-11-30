#!/usr/bin/env bash
# Bond Agent E2E smoke（需 Agent 服务已启动）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
BASE="${BOND_AGENT_URL:-http://127.0.0.1:${BOND_AGENT_PORT:-8090}}"

echo "==> E2E smoke against $BASE"

if command -v curl >/dev/null 2>&1; then
  code=$(curl -s -o /tmp/bond_agent_health.json -w "%{http_code}" "$BASE/health" || true)
  echo "GET /health -> HTTP $code"
  if [ "$code" = "200" ]; then
    cat /tmp/bond_agent_health.json
    echo ""
    echo "OK: health"
    exit 0
  fi
fi

echo "FAIL: agent not reachable at $BASE"
echo "Start: $ROOT/scripts/deploy_agent_linux.sh"
exit 1
