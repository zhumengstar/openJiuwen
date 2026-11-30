# 启动证券 QA 提示词优化 Web 演示（Windows PowerShell）
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot

Write-Host "启动 sec-qa-prompt-opt-kit Web 演示..." -ForegroundColor Cyan
Set-Location $PSScriptRoot
py -3 backend/app.py