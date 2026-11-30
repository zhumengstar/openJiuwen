#!/usr/bin/env bash
# risk-llm-coach Web 演示启动脚本（Linux/macOS）
set -e
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AGENT_DIR="$(dirname "$SCRIPT_DIR")/agent"

if ! command -v python3 >/dev/null 2>&1; then
  echo "[ERROR] python3 not found"
  exit 1
fi

[ -f "$SCRIPT_DIR/.env" ] || cp "$SCRIPT_DIR/.env.example" "$SCRIPT_DIR/.env"

export PYTHONPATH="$AGENT_DIR:$SCRIPT_DIR:$PYTHONPATH"
API_HOST=$(python3 -c "import config; print(config.API_HOST)")
API_PORT=$(python3 -c "import config; print(config.API_PORT)")

echo "[INFO] Starting FastAPI backend (http://${API_HOST}:${API_PORT}) ..."
python3 "$SCRIPT_DIR/backend/app.py" &
BACKEND_PID=$!

trap 'echo "[INFO] Stopping backend..."; kill $BACKEND_PID 2>/dev/null || true' EXIT INT TERM
wait $BACKEND_PID
