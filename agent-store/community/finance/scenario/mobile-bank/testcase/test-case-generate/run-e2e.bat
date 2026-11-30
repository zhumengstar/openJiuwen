@echo off
REM ============================================================
REM End-to-end test runner (Windows)
REM Runs main.py subprocess + class API tests, ~3 seconds total
REM ============================================================
setlocal

cd /d "%~dp0"

echo ============================================================
echo  Running E2E tests: e2e\test_e2e.py
echo ============================================================
python -m pytest e2e\test_e2e.py -v

set EXITCODE=%ERRORLEVEL%
echo.
if %EXITCODE% EQU 0 (
    echo [OK] E2E tests passed
) else (
    echo [FAIL] E2E tests failed, exit code %EXITCODE%
)

endlocal & exit /b %EXITCODE%
