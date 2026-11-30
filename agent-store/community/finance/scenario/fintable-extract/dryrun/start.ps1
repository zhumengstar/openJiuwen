# 财报目录提取工具 - 启动脚本 (Windows PowerShell)
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ScriptDir

# 安装依赖
pip install -r requirements.txt -q

# 启动后端服务
Write-Host "启动财报目录提取工具..."
python backend/app.py
