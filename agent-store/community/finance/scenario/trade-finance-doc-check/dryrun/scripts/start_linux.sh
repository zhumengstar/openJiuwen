#!/usr/bin/env bash
set -euo pipefail
DRY_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AGENT_ROOT="$(cd "$DRY_ROOT/../agent" && pwd)"
cd "$DRY_ROOT"
if [[ -f .env ]]; then set -a; source .env; set +a; fi
VENV="$DRY_ROOT/.venv-agent"
if [[ ! -d "$VENV" ]]; then python3 -m venv "$VENV"; fi
"$VENV/bin/pip" install -e "$AGENT_ROOT[runtime]"
export TFD_ROOT="$DRY_ROOT"
export TFD_SERVE_FRONTEND=1
export TFD_DEMO_MODE="${TFD_DEMO_MODE:-1}"
export TFD_AGENT_PORT="${TFD_AGENT_PORT:-8150}"
exec "$VENV/bin/python" -m trade_finance_doc_check.service_cli --host 0.0.0.0 --port "${TFD_AGENT_PORT}"