#!/usr/bin/env bash
set -euo pipefail
DRY_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AGENT_ROOT="$(cd "$DRY_ROOT/../agent" && pwd)"
cd "$DRY_ROOT"
if [[ -f .env ]]; then set -a; source .env; set +a; fi
VENV="$DRY_ROOT/.venv-agent"
if [[ ! -d "$VENV" ]]; then python3 -m venv "$VENV"; fi
"$VENV/bin/pip" install -e "$AGENT_ROOT[runtime]"
export IBD_ROOT="$DRY_ROOT"
export IBD_SERVE_FRONTEND=1
export IBD_DEMO_MODE="${IBD_DEMO_MODE:-1}"
export IBD_AGENT_PORT="${IBD_AGENT_PORT:-8120}"
exec "$VENV/bin/python" -m ib_disclosure_assistant.service_cli --host 0.0.0.0 --port "${IBD_AGENT_PORT}"