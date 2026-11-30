# -*- coding: utf-8 -*-
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path | Split-Path -Parent
Set-Location $Root

$dotenv = Join-Path $Root ".env"
if (Test-Path $dotenv) {
    Get-Content $dotenv | ForEach-Object {
        if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
        $k, $v = $_ -split '=', 2
        Set-Item -Path "env:$($k.Trim())" -Value $v.Trim()
    }
}

$python = (Get-Command python -ErrorAction SilentlyContinue).Source
if (-not $python) { throw "python not found" }

$venv = Join-Path $Root ".venv"
$venvPython = Join-Path $venv "Scripts\python.exe"
if (-not (Test-Path $venvPython)) {
    & $python -m venv $venv
    & $venvPython -m pip install -U pip
    & $venvPython -m pip install -r (Join-Path $Root "backend\requirements.txt")
}

$port = if ($env:FACTOR_FLASK_PORT) { $env:FACTOR_FLASK_PORT } else { "8520" }
$hostAddr = if ($env:FACTOR_FLASK_HOST) { $env:FACTOR_FLASK_HOST } else { "0.0.0.0" }
$pidFile = Join-Path $Root ".factor-mining.pid"
$logDir = Join-Path $Root "logs"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$logFile = Join-Path $logDir "flask.log"

if (Test-Path $pidFile) {
    $old = (Get-Content $pidFile -Raw).Trim()
    if ($old -match '^\d+$') {
        Stop-Process -Id ([int]$old) -Force -ErrorAction SilentlyContinue
    }
    Remove-Item $pidFile -ErrorAction SilentlyContinue
}

$appPath = Join-Path $Root "backend\app.py"
$proc = Start-Process -FilePath $venvPython -ArgumentList @($appPath) `
    -RedirectStandardOutput $logFile -RedirectStandardError $logFile `
    -PassThru -WindowStyle Hidden
$proc.Id | Set-Content $pidFile -NoNewline
Start-Sleep -Seconds 3

try {
    $resp = Invoke-WebRequest -Uri "http://127.0.0.1:${port}/api/health" -UseBasicParsing -TimeoutSec 10
    Write-Host "OK quant-factor-mining on http://127.0.0.1:${port}/"
    Write-Host $resp.Content
} catch {
    Write-Warning "health check failed; see $logFile"
    if (Test-Path $logFile) { Get-Content $logFile -Tail 40 }
    throw
}
