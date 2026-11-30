@echo off
REM 客户画像系统2.0 一键启动（本地开发/演示）
REM 后端 28030；前端 25173（与 vite.config.ts / app 默认值三方对齐）
setlocal
cd /d %~dp0

if not exist backend\.venv\Scripts\python.exe (
  echo [setup] 创建 venv（Python 3.11）...
  py -3.11 -m venv backend\.venv
  backend\.venv\Scripts\python.exe -m pip install -i https://pypi.tuna.tsinghua.edu.cn/simple -r backend\requirements.txt
)

echo [db] 迁移到基线
pushd backend
.venv\Scripts\python.exe -m alembic upgrade head
echo [seed] 写入显式合成演示数据（已存在则跳过）
.venv\Scripts\python.exe -m app.cli seed
popd

echo [backend] http://127.0.0.1:28030
start "cdp-backend" cmd /k "cd /d %~dp0backend && .venv\Scripts\python.exe -m uvicorn app.main:app --host 0.0.0.0 --port 28030"

if not exist frontend\node_modules (
  echo [frontend] npm install ...
  pushd frontend
  call npm install --no-audit --no-fund
  popd
)
echo [frontend] http://127.0.0.1:25173/cp/
start "cdp-frontend" cmd /k "cd /d %~dp0frontend && npm run dev"

echo 完成。演示口令见 backend\.env.example（本地演示用，可被环境变量覆盖）。
endlocal
