#!/bin/bash
set -euo pipefail
# Open Market Risk Kit — Linux/macOS Startup Script

SCHEME="http"

echo ""
echo "============================================================"
echo "  Open Market Risk Kit — Web Demo"
echo "  市场风险计量看板（敞口 / IRRBB / VaR / 资本 / 压力 / What-If）"
echo "============================================================"
echo ""

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SCENARIO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$SCRIPT_DIR"

# Check Python
if ! command -v python3 &> /dev/null; then
    echo "[ERROR] Python3 not found!"
    exit 1
fi
echo "[INFO] Python: $(python3 --version 2>&1)"

# Create .env on first run
if [ ! -f .env ]; then
    cp .env.example .env
    echo "[INFO] Created .env from .env.example"
fi

# Install dependencies
echo "[INFO] Installing dependencies..."
if ! python3 -m pip install -r requirements.txt -q; then
    echo "[ERROR] Failed to install dependencies!"
    exit 1
fi

# Paths & ports (ports configured via .env, read by config.py)
export PYTHONPATH="$SCENARIO_DIR/agent:$SCRIPT_DIR:${PYTHONPATH:-}"
API_HOST="$(python3 -c 'import config; print(config.API_HOST)')"
API_PORT="$(python3 -c 'import config; print(config.API_PORT)')"
DASH_PORT="$(python3 -c 'import config; print(config.DASHBOARD_PORT)')"

# Start FastAPI backend (background)
echo "[INFO] Starting FastAPI backend (${SCHEME}://${API_HOST}:${API_PORT}) ..."
python3 backend/app.py &
BACKEND_PID=$!
trap 'kill "$BACKEND_PID" 2>/dev/null || true' EXIT INT TERM

# Wait for backend ready (max 30s)
echo "[INFO] Waiting for backend to be ready..."
READY=0
for _ in $(seq 1 30); do
    sleep 1
    if python3 -c "import urllib.request; urllib.request.urlopen('${SCHEME}://${API_HOST}:${API_PORT}/api/health', timeout=2)" 2>/dev/null; then
        READY=1
        break
    fi
done
if [ "$READY" -ne 1 ]; then
    echo "[ERROR] Backend failed to start, please check logs!"
    exit 1
fi
echo "[OK] Backend ready: ${SCHEME}://${API_HOST}:${API_PORT}/docs"

# Start Streamlit dashboard (foreground; backend stops on exit via trap)
echo "[INFO] Starting Streamlit dashboard (${SCHEME}://localhost:${DASH_PORT}) ..."
exec python3 -m streamlit run frontend/dashboard.py \
    --server.port "$DASH_PORT" --server.headless true --browser.gatherUsageStats false
