# 启动 AI 原生对公信贷系统 Web 演示（Windows PowerShell）
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot

Write-Host "启动 corporate-credit-demo Web 演示..." -ForegroundColor Cyan
Set-Location $PSScriptRoot
py -3 backend/app.py