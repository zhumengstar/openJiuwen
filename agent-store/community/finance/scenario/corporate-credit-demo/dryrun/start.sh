#!/usr/bin/env bash
# 启动 AI 原生对公信贷系统 Web 演示（macOS / Linux）
set -euo pipefail

cd "$(dirname "$0")"

echo "启动 corporate-credit-demo Web 演示..."
python3 backend/app.py