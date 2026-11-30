#!/usr/bin/env bash
# 客户画像系统2.0 一键启动（macOS/Linux 本地开发/演示）
# 后端 28030；前端 25173
set -euo pipefail
cd "$(dirname "$0")"

PY=python3.11
if [ ! -x backend/.venv/bin/python ]; then
  echo "[setup] 创建 venv（Python 3.11）..."
  "$PY" -m venv backend/.venv
  backend/.venv/bin/python -m pip install -i https://pypi.tuna.tsinghua.edu.cn/simple -r backend/requirements.txt
fi

echo "[db] 迁移到基线"
(cd backend && .venv/bin/python -m alembic upgrade head)
echo "[seed] 写入显式合成演示数据（已存在则跳过）"
(cd backend && .venv/bin/python -m app.cli seed)

echo "[backend] http://127.0.0.1:28030"
(cd backend && .venv/bin/python -m uvicorn app.main:app --host 0.0.0.0 --port 28030) &
BACKEND_PID=$!

if [ ! -d frontend/node_modules ]; then
  echo "[frontend] npm install ..."
  (cd frontend && npm install --no-audit --no-fund)
fi
echo "[frontend] http://127.0.0.1:25173/cp/"
(cd frontend && npm run dev) &
FRONTEND_PID=$!

trap 'kill $BACKEND_PID $FRONTEND_PID 2>/dev/null || true' INT TERM
wait
