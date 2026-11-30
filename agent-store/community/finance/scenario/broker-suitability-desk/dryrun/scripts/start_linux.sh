#!/usr/bin/env bash
set -euo pipefail
DRY_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AGENT_ROOT="$(cd "$DRY_ROOT/../agent" && pwd)"
cd "$DRY_ROOT"
if [[ -f .env ]]; then set -a; source .env; set +a; fi
VENV="$DRY_ROOT/.venv-agent"
if [[ ! -d "$VENV" ]]; then python3 -m venv "$VENV"; fi
"$VENV/bin/pip" install -e "$AGENT_ROOT[runtime]"
export BSD_ROOT="$DRY_ROOT"
export BSD_SERVE_FRONTEND=1
export BSD_DEMO_MODE="${BSD_DEMO_MODE:-1}"
export BSD_AGENT_PORT="${BSD_AGENT_PORT:-8130}"
exec "$VENV/bin/python" -m broker_suitability_desk.service_cli --host 0.0.0.0 --port "${BSD_AGENT_PORT}"