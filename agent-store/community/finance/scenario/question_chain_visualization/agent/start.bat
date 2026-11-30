@echo off
chcp 65001 >nul
cd /d "%~dp0"

echo ==========================================
echo   Deep Research - Start Script
echo ==========================================
echo.

REM ---------- check venv ----------
if not exist "backend\.venv\Scripts\python.exe" (
    echo [ERROR] Python venv not found: backend\.venv
    echo Run: cd backend ^&^& python -m venv .venv ^&^& .venv\Scripts\pip install -r requirements.txt
    pause
    exit /b 1
)

REM ---------- check node_modules ----------
if not exist "frontend\node_modules" (
    echo [WARN] node_modules not found, running npm install...
    cd /d "%~dp0frontend"
    call npm install
    if errorlevel 1 (
        echo [ERROR] npm install failed
        cd /d "%~dp0"
        pause
        exit /b 1
    )
    cd /d "%~dp0"
)

REM ---------- start backend ----------
echo [1/2] Starting backend (Uvicorn)...
echo        http://localhost:8000
start "Backend" wt -d "%~dp0backend" cmd /k  "call .venv\Scripts\activate.bat && python main.py"

REM ---------- wait for backend health ----------
echo        Waiting for backend to be ready...
for /l %%i in (1,1,30) do (
    powershell -NoProfile -Command "try { $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8000/api/health' -UseBasicParsing -TimeoutSec 2; if ($r.StatusCode -eq 200) { exit 0 } else { exit 1 } } catch { exit 1 }" >nul 2>&1
    if not errorlevel 1 goto :backend_ready
    timeout /t 2 /nobreak >nul
)
echo [WARN] Backend not ready within 60s, starting frontend anyway.
goto :start_frontend

:backend_ready
echo        Backend is ready.

:start_frontend

REM ---------- start frontend ----------
echo [2/2] Starting frontend (Vite)...
echo        http://localhost:5173
start "Frontend" wt -d "%~dp0frontend" cmd /k "npm run dev"


echo.
echo ==========================================
echo  Both services started in new windows
echo  Backend : http://localhost:8000
echo  Frontend: http://localhost:5173
echo ==========================================
echo.
pause >nul