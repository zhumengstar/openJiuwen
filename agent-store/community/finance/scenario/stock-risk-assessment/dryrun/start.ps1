# 股票组合风险评估与计量 - Windows PowerShell 启动脚本

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

Write-Host "==========================================" -ForegroundColor Cyan
Write-Host "  股票组合风险评估与计量 - 启动中..." -ForegroundColor Cyan
Write-Host "==========================================" -ForegroundColor Cyan

# 检查 Python
$pythonVersion = python --version 2>&1
Write-Host "Python 版本: $pythonVersion"

# 创建虚拟环境（如果不存在）
if (-not (Test-Path "venv")) {
    Write-Host "创建虚拟环境..."
    python -m venv venv
}

# 激活虚拟环境
& .\venv\Scripts\Activate.ps1

# 安装依赖
Write-Host "安装依赖..."
pip install -r requirements.txt -q

# 复制环境变量模板
if (-not (Test-Path ".env")) {
    Copy-Item .env.example .env
    Write-Host "已创建 .env 文件，可根据需要修改配置"
}

# 启动服务
Write-Host ""
Write-Host "启动 Flask 服务..." -ForegroundColor Green
Write-Host "访问地址: http://localhost:5200" -ForegroundColor Green
Write-Host "==========================================" -ForegroundColor Cyan
python backend/app.py
