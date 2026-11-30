@echo off
REM ============================================================
REM Start backend service (Windows)
REM Port controlled by SERVICE_PORT env var, default 8009
REM ============================================================
setlocal

cd /d "%~dp0\..\..\dryrun\backend"

if "%SERVICE_PORT%"=="" set SERVICE_PORT=8009

echo ============================================================
echo  Starting backend service
echo  Dir: %CD%
echo  Port: %SERVICE_PORT%
echo  AGENT_BASE_URL=%AGENT_BASE_URL%
echo  AGENT_TOKEN=%AGENT_TOKEN%
echo ============================================================
echo.
echo  Press Ctrl+C to stop
echo.

python main.py

endlocal
