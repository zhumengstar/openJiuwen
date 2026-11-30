# agent-store：停止 quant-factor-mining Agent HTTP 服务（Windows）
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path | Split-Path -Parent
$pidFile = Join-Path $Root ".quant-factor-agent.pid"

if (-not (Test-Path $pidFile)) {
    Write-Host "No pid file: $pidFile"
    exit 0
}

$agentPidText = (Get-Content $pidFile -Raw).Trim()
if ($agentPidText -notmatch '^\d+$') {
    Write-Host "Invalid pid in file: $pidFile"
    Remove-Item $pidFile -ErrorAction SilentlyContinue
    exit 0
}

$agentPid = [int]$agentPidText
$proc = Get-Process -Id $agentPid -ErrorAction SilentlyContinue
if ($proc) {
    Stop-Process -Id $agentPid -Force
    Start-Sleep -Seconds 1
    Write-Host "Stopped quant-factor-mining Agent (pid $agentPid)"
} else {
    Write-Host "Process $agentPid not running (stale pid file)"
}
Remove-Item $pidFile -ErrorAction SilentlyContinue
