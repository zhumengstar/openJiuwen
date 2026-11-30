#!/bin/bash
set -euo pipefail
# Debt Risk Logistic Model — Linux/macOS Startup Script

echo ""
echo "============================================================"
echo "  Debt Risk Logistic Model — Web Demo"
echo "  债务违约风险评估模型"
echo "============================================================"
echo ""

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SCENARIO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

# Check Python
if ! command -v python3 &> /dev/null; then
    echo "[ERROR] Python3 not found!"
    exit 1
fi

# Install dependencies
echo "[INFO] Installing dependencies..."
if ! pip3 install -r "$SCRIPT_DIR/requirements.txt" -q; then
    echo "[ERROR] Failed to install dependencies!"
    exit 1
fi
python3 -c "import shap" || { echo "[ERROR] shap not available!"; exit 1; }

# Clean Python cache
echo "[INFO] Cleaning Python cache..."
find "$SCENARIO_DIR" -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true
find "$SCENARIO_DIR" -type f -name "*.pyc" -delete 2>/dev/null || true

# Start server (set PYTHONPATH to include agent/)
echo "[INFO] Starting Flask server..."
# 端口/主机由 .env 配置（backend/config.py 读取 FLASK_PORT / FLASK_HOST）
export PYTHONPATH="$SCENARIO_DIR/agent:$PYTHONPATH"
exec python3 "$SCRIPT_DIR/backend/app.py"
