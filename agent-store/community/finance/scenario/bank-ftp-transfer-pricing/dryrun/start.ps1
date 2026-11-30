# Bank FTP Transfer Pricing — Windows 启动脚本
Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  Bank FTP Transfer Pricing — Web Demo" -ForegroundColor Cyan
Write-Host "  银行 FTP 客户转移定价" -ForegroundColor Cyan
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
Write-Host "[INFO] Python: $(python --version 2>&1)" -ForegroundColor Cyan
Write-Host "[INFO] Installing dependencies..." -ForegroundColor Yellow
pip install -r "$ScriptDir\requirements.txt" -q 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Host "[ERROR] Failed to install dependencies!" -ForegroundColor Red
    exit 1
}

# 清理 Python 缓存，确保加载最新代码
Write-Host "[INFO] Cleaning caches..." -ForegroundColor Yellow
Get-ChildItem -Path "$ScenarioDir" -Recurse -Directory -Filter "__pycache__" -ErrorAction SilentlyContinue | Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
Get-ChildItem -Path "$ScenarioDir" -Recurse -File -Filter "*.pyc" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
Write-Host "[INFO] Caches cleaned" -ForegroundColor Green

# 启动服务（PYTHONPATH 包含 agent 目录）
Write-Host "[INFO] Starting Flask server..." -ForegroundColor Yellow
# 端口/主机由 .env 配置（backend/config.py 读取 FLASK_PORT / FLASK_HOST）
$env:PYTHONPATH = "$ScenarioDir\agent;$env:PYTHONPATH"
python "$ScriptDir\backend\app.py"
