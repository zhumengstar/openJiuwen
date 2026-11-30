#!/usr/bin/env bash
# 智能陪练 E2E smoke（需 Flask 服务已启动）
set -euo pipefail

BASE="${TRAINEE_AGENT_URL:-http://127.0.0.1:5000}"

echo "==> E2E smoke against $BASE"

if command -v curl >/dev/null 2>&1; then
  code=$(curl -s -o /tmp/trainee_health.json -w "%{http_code}" "$BASE/login.html" || true)
  echo "GET /login.html -> HTTP $code"
  if [ "$code" = "200" ]; then
    echo "OK: service reachable"
    exit 0
  fi
fi

echo "FAIL: service not reachable at $BASE"
echo "Start: cd dryrun && python web_app.py"
exit 1
