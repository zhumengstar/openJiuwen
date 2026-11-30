@echo off
REM Visual Regression Test Runner Script (Windows)
REM 视觉回归测试运行脚本

setlocal enabledelayedexpansion

echo.
echo 🎨 首页视觉回归测试工具
echo ================================
echo.

REM 检查参数
set ACTION=%1
if "%ACTION%"=="" set ACTION=run

if /i "%ACTION%"=="generate" goto :generate
if /i "%ACTION%"=="update" goto :generate
if /i "%ACTION%"=="-u" goto :generate
if /i "%ACTION%"=="--update" goto :generate

if /i "%ACTION%"=="run" goto :run
if /i "%ACTION%"=="test" goto :run
if /i "%ACTION%"=="-t" goto :run
if /i "%ACTION%"=="--test" goto :run

if /i "%ACTION%"=="ui" goto :ui
if /i "%ACTION%"=="-i" goto :ui
if /i "%ACTION%"=="--ui" goto :ui

if /i "%ACTION%"=="desktop" goto :desktop
if /i "%ACTION%"=="-d" goto :desktop
if /i "%ACTION%"=="--desktop" goto :desktop

if /i "%ACTION%"=="mobile" goto :mobile
if /i "%ACTION%"=="-m" goto :mobile
if /i "%ACTION%"=="--mobile" goto :mobile

if /i "%ACTION%"=="hover" goto :hover
if /i "%ACTION%"=="-h" goto :hover
if /i "%ACTION%"=="--hover" goto :hover

if /i "%ACTION%"=="dark" goto :dark
if /i "%ACTION%"=="--dark" goto :dark

if /i "%ACTION%"=="report" goto :report
if /i "%ACTION%"=="-r" goto :report
if /i "%ACTION%"=="--report" goto :report

if /i "%ACTION%"=="help" goto :help
if /i "%ACTION%"=="-help" goto :help
if /i "%ACTION%"=="--help" goto :help

echo ❌ 未知命令: %ACTION%
echo.
echo 使用 'scripts\visual-regression.bat help' 查看帮助
goto :eof

:generate
echo 📸 生成基准快照模式
echo --------------------------------
echo ⚠️  注意: 这将更新所有基准快照！
echo.
set /p CONFIRM="确认继续? (y/N): "
if /i not "%CONFIRM%"=="y" (
  echo ❌ 已取消
  goto :eof
)
echo.
echo 🚀 生成基准快照...
npx playwright test e2e/homepage-visual-regression.spec.ts --update-snapshots --project=chromium --reporter=list
echo.
echo ✅ 基准快照已生成！
echo 📁 快照位置: e2e\homepage-visual-regression.spec.ts-snapshots\chromium\
goto :eof

:run
echo 🧪 运行视觉回归测试
echo --------------------------------
echo.
npx playwright test e2e/homepage-visual-regression.spec.ts --project=chromium --reporter=list
echo.
echo ✅ 测试完成！
goto :eof

:ui
echo 🎭 UI 模式（可视化调试）
echo --------------------------------
echo.
npx playwright test e2e/homepage-visual-regression.spec.ts --ui
goto :eof

:desktop
echo 🖥️  仅运行桌面端测试
echo --------------------------------
echo.
npx playwright test e2e/homepage-visual-regression.spec.ts -g "桌面端" --project=chromium --reporter=list
goto :eof

:mobile
echo 📱 仅运行移动端测试
echo --------------------------------
echo.
npx playwright test e2e/homepage-visual-regression.spec.ts -g "移动端" --project=chromium --reporter=list
goto :eof

:hover
echo 🎯 仅运行悬停效果测试
echo --------------------------------
echo.
npx playwright test e2e/homepage-visual-regression.spec.ts -g "悬停" --project=chromium --reporter=list
goto :eof

:dark
echo 🌙 仅运行深色模式测试
echo --------------------------------
echo.
npx playwright test e2e/homepage-visual-regression.spec.ts -g "深色模式" --project=chromium --reporter=list
goto :eof

:report
echo 📊 打开测试报告
echo --------------------------------
echo.
npx playwright show-report
goto :eof

:help
echo 使用方法:
echo.
echo   scripts\visual-regression.bat [命令]
echo.
echo 可用命令:
echo.
echo   generate, update, -u, --update
echo       生成/更新基准快照
echo.
echo   run, test, -t, --test (默认)
echo       运行视觉回归测试
echo.
echo   ui, -i, --ui
echo       以 UI 模式运行（可视化调试）
echo.
echo   desktop, -d, --desktop
echo       仅运行桌面端测试
echo.
echo   mobile, -m, --mobile
echo       仅运行移动端测试
echo.
echo   hover, -h, --hover
echo       仅运行悬停效果测试
echo.
echo   dark, --dark
echo       仅运行深色模式测试
echo.
echo   report, -r, --report
echo       打开测试报告
echo.
echo   help, -help, --help
echo       显示此帮助信息
echo.
echo 示例:
echo.
echo   # 生成基准快照
echo   scripts\visual-regression.bat generate
echo.
echo   # 运行所有测试
echo   scripts\visual-regression.bat run
echo.
echo   # UI 模式调试
echo   scripts\visual-regression.bat ui
echo.
echo   # 仅测试桌面端
echo   scripts\visual-regression.bat desktop
echo.
goto :eof
