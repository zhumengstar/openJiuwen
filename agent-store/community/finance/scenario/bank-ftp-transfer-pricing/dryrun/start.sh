#!/bin/bash
set -euo pipefail
# Bank FTP Transfer Pricing — Linux/macOS Startup Script

echo ""
echo "============================================================"
echo "  Bank FTP Transfer Pricing — Web Demo"
echo "  银行 FTP 客户转移定价"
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
pip3 install -r "$SCRIPT_DIR/requirements.txt" -q

# Clean Python cache
echo "[INFO] Cleaning Python cache..."
find "$SCENARIO_DIR" -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true
find "$SCENARIO_DIR" -type f -name "*.pyc" -delete 2>/dev/null || true

# Start server (set PYTHONPATH to include agent/)
echo "[INFO] Starting Flask server..."
# 端口/主机由 .env 配置（backend/config.py 读取 FLASK_PORT / FLASK_HOST）
export PYTHONPATH="$SCENARIO_DIR/agent:$PYTHONPATH"
exec python3 "$SCRIPT_DIR/backend/app.py"
