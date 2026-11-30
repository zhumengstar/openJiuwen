#!/usr/bin/env bash
# bank-oprisk-kit Web 演示环境启动脚本（Linux / macOS）
set -e

cd "$(dirname "$0")"

if [ ! -d ".venv" ]; then
  echo "[bank-oprisk-kit] 创建虚拟环境 .venv ..."
  python3 -m venv .venv
fi

source .venv/bin/activate
echo "[bank-oprisk-kit] 安装依赖 ..."
pip install -q -r requirements.txt

echo "[bank-oprisk-kit] 启动后端（http://127.0.0.1:5303）..."
cd backend
python app.py
