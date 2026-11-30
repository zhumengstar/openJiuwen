@echo off
REM ============================================================
REM Start backend service for agent-auto-test-platform (Windows)
REM Port controlled by PORT env var, default 8000
REM ============================================================
setlocal

cd /d "%~dp0\..\..\tools\agent-auto-test-platform\backend"

if "%PORT%"=="" set PORT=8000

echo ============================================================
echo  Starting backend service
echo  Dir: %CD%
echo  Port: %PORT%
echo ============================================================
echo.
echo  Press Ctrl+C to stop
echo.

python -m uvicorn app.main:app --host 0.0.0.0 --port %PORT%

endlocal
