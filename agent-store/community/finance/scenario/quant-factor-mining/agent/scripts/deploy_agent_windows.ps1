# agent-store：部署 quant-factor-mining Agent HTTP 服务（Windows）
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path | Split-Path -Parent
Set-Location $Root

Write-Host "==> [agent-store] deploy quant-factor-mining Agent (Windows)"

$dotenv = Join-Path $Root ".env"
if (Test-Path $dotenv) {
    Get-Content $dotenv | ForEach-Object {
        if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
        $k, $v = $_ -split '=', 2
        Set-Item -Path "env:$($k.Trim())" -Value $v.Trim()
    }
    Write-Host "Loaded .env"
}

$python = (Get-Command python -ErrorAction SilentlyContinue).Source
if (-not $python) { throw "python not found" }

$venv = Join-Path $Root ".venv-agent"
$venvPython = Join-Path $venv "Scripts\python.exe"
if (-not (Test-Path $venvPython)) {
    Write-Host "==> Create venv: $venv"
    & $python -m venv $venv
}

$pidFile = Join-Path $Root ".quant-factor-agent.pid"
if (Test-Path $pidFile) {
    $oldPidText = (Get-Content $pidFile -Raw).Trim()
    if ($oldPidText -match '^\d+$') {
        $oldPid = [int]$oldPidText
        $oldProc = Get-Process -Id $oldPid -ErrorAction SilentlyContinue
        if ($oldProc) {
            Write-Host "==> Stopping existing Agent (pid $oldPid)"
            Stop-Process -Id $oldPid -Force
            Start-Sleep -Seconds 2
        }
    }
    Remove-Item $pidFile -ErrorAction SilentlyContinue
}

$workshopSkill = Join-Path $Root "..\..\..\workshop\skills\quant-factor-mining\SKILL.md"
if (-not (Test-Path $workshopSkill)) { throw "缺少本地 workshop Skill: $workshopSkill" }

Write-Host "==> Install quant-factor-mining-agent (editable)"
& $venvPython -m pip install -U pip wheel
& $venvPython -m pip install -e ($Root + "[runtime]")

$port = if ($env:FACTOR_AGENT_PORT) { $env:FACTOR_AGENT_PORT } else { "8092" }
$hostAddr = if ($env:FACTOR_AGENT_HOST) { $env:FACTOR_AGENT_HOST } else { "0.0.0.0" }
$logDir = Join-Path $Root "logs"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$logFile = Join-Path $logDir "quant-factor-agent.log"
$errFile = Join-Path $logDir "quant-factor-agent.err.log"
$serveBin = Join-Path $venv "Scripts\quant-factor-agent-serve.exe"

Write-Host "==> Start uvicorn on ${hostAddr}:${port}"
$proc = Start-Process -FilePath $serveBin `
    -ArgumentList @("--host", $hostAddr, "--port", $port) `
    -RedirectStandardOutput $logFile `
    -RedirectStandardError $errFile `
    -PassThru -WindowStyle Hidden
$proc.Id | Set-Content $pidFile -NoNewline
Start-Sleep -Seconds 8

try {
    $resp = Invoke-WebRequest -Uri "http://127.0.0.1:${port}/health" -UseBasicParsing -TimeoutSec 5
    Write-Host "OK: Agent health -> http://127.0.0.1:${port}/health"
    Write-Host $resp.Content
    Write-Host "Log: $logFile (stderr: $errFile)"
} catch {
    Write-Warning "health check failed; see $logFile and $errFile"
    if (Test-Path $errFile) { Get-Content $errFile -Tail 20 }
    throw
}
