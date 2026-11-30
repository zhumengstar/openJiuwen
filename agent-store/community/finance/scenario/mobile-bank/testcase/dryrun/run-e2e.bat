@echo off
REM ============================================================
REM End-to-end test runner (Windows)
REM Prerequisite: backend service running (default http://127.0.0.1:8009)
REM Optional: frontend nginx running (http://127.0.0.1:8080)
REM ============================================================
setlocal

cd /d "%~dp0"

if "%E2E_BASE_URL%"=="" set E2E_BASE_URL=http://127.0.0.1:8009
if "%E2E_FRONTEND_URL%"=="" set E2E_FRONTEND_URL=http://127.0.0.1:8080

echo ============================================================
echo  End-to-end tests
echo  E2E_BASE_URL=%E2E_BASE_URL%
echo  E2E_FRONTEND_URL=%E2E_FRONTEND_URL%
echo ============================================================

echo.
echo [1/2] Probing backend service...
python -c "import os,sys; import requests; sys.exit(0 if requests.get(os.environ['E2E_BASE_URL']+'/health', timeout=3).status_code==200 else 1)"
if errorlevel 1 (
    echo [SKIP] Backend not reachable. Run start-backend.bat first.
    exit /b 2
) else (
    echo [OK] Backend reachable
)

echo.
echo [2/2] Running E2E cases...
python -m pytest e2e\test_e2e.py -v

set EXITCODE=%ERRORLEVEL%
echo.
if %EXITCODE% EQU 0 (
    echo [OK] E2E passed ^(or reasonably skipped^)
) else (
    echo [FAIL] E2E failed, exit code %EXITCODE%
)

endlocal & exit /b %EXITCODE%
