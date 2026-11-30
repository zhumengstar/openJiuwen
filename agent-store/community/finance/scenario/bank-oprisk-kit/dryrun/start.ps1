# bank-oprisk-kit Web 演示环境启动脚本（Windows PowerShell）
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not (Test-Path ".venv")) {
    Write-Host "[bank-oprisk-kit] 创建虚拟环境 .venv ..."
    python -m venv .venv
}

& ".\.venv\Scripts\Activate.ps1"
Write-Host "[bank-oprisk-kit] 安装依赖 ..."
pip install -q -r requirements.txt

Write-Host "[bank-oprisk-kit] 启动后端（http://127.0.0.1:5303）..."
Set-Location backend
python app.py
