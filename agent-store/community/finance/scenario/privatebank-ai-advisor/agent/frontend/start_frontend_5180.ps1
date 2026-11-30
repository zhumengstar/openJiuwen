# 启动 PBA 前端（:5180 strictPort），/api 代理到后端（默认 :8010）。
$ErrorActionPreference = 'Stop'

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $env:VITE_API_TARGET) { $env:VITE_API_TARGET = 'http://127.0.0.1:8010' }

Set-Location $here
npm run dev -- --port 5180 --strictPort
