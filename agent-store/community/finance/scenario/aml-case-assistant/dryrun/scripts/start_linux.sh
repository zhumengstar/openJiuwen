#!/usr/bin/env bash
set -euo pipefail
DRY_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AGENT_ROOT="$(cd "$DRY_ROOT/../agent" && pwd)"
cd "$DRY_ROOT"
if [[ -f .env ]]; then set -a; source .env; set +a; fi
VENV="$DRY_ROOT/.venv-agent"
if [[ ! -d "$VENV" ]]; then python3 -m venv "$VENV"; fi
"$VENV/bin/pip" install -e "$AGENT_ROOT[runtime]"
export AML_ROOT="$DRY_ROOT"
export AML_SERVE_FRONTEND=1
export AML_DEMO_MODE="${AML_DEMO_MODE:-1}"
export AML_AGENT_PORT="${AML_AGENT_PORT:-8140}"
exec "$VENV/bin/python" -m aml_case_assistant.service_cli --host 0.0.0.0 --port "${AML_AGENT_PORT}"