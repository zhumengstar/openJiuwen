#!/usr/bin/env bash
# Start Studio IR balance-inquiry A2A runtime (agent-service-app).
# Credentials from env only — do not commit secrets.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ -z "${LLM_API_KEY:-}" || "${LLM_API_KEY}" == "your-api-key-here" ]]; then
  echo "LLM_API_KEY missing. Export LLM_API_KEY / LLM_BASE_URL / LLM_MODEL (do not write into repo files)." >&2
  exit 2
fi

# DEMO_SMOKE=true → Ready 上断言；main 在 run 返回后 stop Handler + shutdownAll + exit.
# Prefer non-web type so no Tomcat threads remain after SpringApplication.exit.
export DEMO_SMOKE="${DEMO_SMOKE:-false}"
if [[ "${DEMO_SMOKE}" == "true" ]]; then
  export SPRING_MAIN_WEB_APPLICATION_TYPE="${SPRING_MAIN_WEB_APPLICATION_TYPE:-none}"
fi
mvn -q -DskipTests spring-boot:run
