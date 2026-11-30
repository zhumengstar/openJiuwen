#!/usr/bin/env bash
# Run FEAT-031 §4 Studio IR demo with env-injected LLM credentials.
# Never commits secrets — loads local .env if present.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ -f .env ]]; then
  set -a
  # shellcheck disable=SC1091
  source .env
  set +a
fi

if [[ -z "${LLM_API_KEY:-}" || "${LLM_API_KEY}" == "your-api-key-here" ]]; then
  echo "LLM_API_KEY missing. cp .env.example .env and fill secrets (gitignored)." >&2
  exit 2
fi

mvn -q -DskipTests package exec:java -Dexec.args="$*"
