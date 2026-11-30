@echo off
REM ============================================================
REM Unit test runner for agent-auto-test-platform (Windows)
REM All tests use mocks - no external service required
REM ============================================================
setlocal

cd /d "%~dp0"

echo ============================================================
echo  Running unit tests: ut\test_all.py
echo ============================================================
python -m pytest ut\test_all.py -v

set EXITCODE=%ERRORLEVEL%
echo.
if %EXITCODE% EQU 0 (
    echo [OK] Unit tests passed
) else (
    echo [FAIL] Unit tests failed, exit code %EXITCODE%
)

endlocal & exit /b %EXITCODE%
