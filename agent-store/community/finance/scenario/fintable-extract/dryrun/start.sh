#!/bin/bash
# 财报目录提取工具 - 启动脚本 (Linux/Mac)
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

# 安装依赖
pip install -r requirements.txt -q

# 启动后端服务
echo "启动财报目录提取工具..."
python backend/app.py
