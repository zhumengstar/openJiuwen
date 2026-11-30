# Entity Risk Logistic Model — Windows 启动脚本
Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  Entity Risk Logistic Model — Web Demo" -ForegroundColor Cyan
Write-Host "  主体违约风险评估模型" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ScenarioDir = Split-Path -Parent $ScriptDir

# 检查 Python
try {
    python --version *>$null
    if ($LASTEXITCODE -ne 0) { throw "Python check failed" }
} catch {
    Write-Host "[ERROR] Python not found!" -ForegroundColor Red
    exit 1
}

# 安装依赖
Write-Host "[INFO] Installing dependencies..." -ForegroundColor Yellow
pip install -r "$ScriptDir\requirements.txt" -q
if ($LASTEXITCODE -ne 0) {
    Write-Host "[ERROR] Failed to install dependencies!" -ForegroundColor Red
    exit 1
}

# 启动服务（PYTHONPATH 包含 agent 目录）
Write-Host "[INFO] Starting Flask server..." -ForegroundColor Yellow
# 端口/主机由 .env 配置（backend/config.py 读取 FLASK_PORT / FLASK_HOST）
$env:PYTHONPATH = "$ScenarioDir\agent;$env:PYTHONPATH"
python "$ScriptDir\backend\app.py"
