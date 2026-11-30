#!/usr/bin/env bash
set -euo pipefail
DRY_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AGENT_ROOT="$(cd "$DRY_ROOT/../agent" && pwd)"
cd "$DRY_ROOT"
if [[ -f .env ]]; then set -a; source .env; set +a; fi
VENV="$DRY_ROOT/.venv-agent"
if [[ ! -d "$VENV" ]]; then python3 -m venv "$VENV"; fi
"$VENV/bin/pip" install -e "$AGENT_ROOT[runtime]"
export RCD_ROOT="$DRY_ROOT"
export RCD_SERVE_FRONTEND=1
export RCD_DEMO_MODE="${RCD_DEMO_MODE:-1}"
export RCD_AGENT_PORT="${RCD_AGENT_PORT:-8160}"
exec "$VENV/bin/python" -m research_compliance_desk.service_cli --host 0.0.0.0 --port "${RCD_AGENT_PORT}"