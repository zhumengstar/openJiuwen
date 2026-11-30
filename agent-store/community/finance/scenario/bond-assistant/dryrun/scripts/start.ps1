# 启动 Flask 后台（Windows PowerShell）
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $Root "backend"))) {
  $Root = $PSScriptRoot
  if (-not (Test-Path (Join-Path $Root "backend"))) {
    throw "请在 community/bond-assistant 下执行本脚本"
  }
}
Set-Location $Root

$envFile = Join-Path $Root ".env"
if (Test-Path $envFile) {
  Get-Content $envFile | ForEach-Object {
    if ($_ -match '^\s*#' -or $_ -match '^\s*$') { return }
    if ($_ -match '^\s*([^=]+)=(.*)$') {
      $k = $Matches[1].Trim()
      $v = $Matches[2].Trim().Trim('"').Trim("'")
      [Environment]::SetEnvironmentVariable($k, $v, "Process")
    }
  }
}

$port = if ($env:PORT_BACKEND) { [int]$env:PORT_BACKEND } else { 8511 }
$agentHost = if ($env:BOND_AGENT_HOST) { $env:BOND_AGENT_HOST } else { "127.0.0.1" }
$agentPort = if ($env:BOND_AGENT_PORT) { [int]$env:BOND_AGENT_PORT } else { 8090 }
$startAgent = if ($env:START_AGENT) { $env:START_AGENT } else { "1" }
$py = Join-Path $Root "backend\venv\Scripts\python.exe"
if (-not (Test-Path $py)) { $py = "python" }

$logDir = Join-Path $Root "log"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$logFile = Join-Path $logDir "backend.log"
$pidFile = Join-Path $Root ".backend.pid"

$env:PYTHONPATH = $Root
Set-Location (Join-Path $Root "backend")

Write-Host "==> 启动 Backend (port=$port) ..."
$errFile = Join-Path $logDir "backend.err.log"
$proc = Start-Process -FilePath $py -ArgumentList "app.py" `
  -WorkingDirectory (Join-Path $Root "backend") `
  -RedirectStandardOutput $logFile `
  -RedirectStandardError $errFile `
  -PassThru -WindowStyle Hidden
$proc.Id | Set-Content $pidFile -Encoding ascii
Start-Sleep -Seconds 2
if ($proc.HasExited) {
  Write-Host "启动失败，请查看 log\backend.log / log\backend.err.log"
  if (Test-Path $errFile) { Get-Content $errFile -Tail 30 }
  exit 2
}
Write-Host "Backend 已启动 PID=$($proc.Id)"
Write-Host "健康检查: http://127.0.0.1:$port/api/health"
Write-Host "登录页:   http://127.0.0.1:$port/login.html"

if ($startAgent -eq "1") {
  $agentBin = Join-Path $Root "backend\venv\Scripts\bond-agent-serve.exe"
  $agentCmd = Get-Command bond-agent-serve -ErrorAction SilentlyContinue
  $agentLog = Join-Path $logDir "agent.log"
  $agentErr = Join-Path $logDir "agent.err.log"
  $agentPidFile = Join-Path $Root ".agent.pid"
  Write-Host "==> 启动 Agent (host=$agentHost port=$agentPort) ..."
  if (Test-Path $agentBin) {
    $ap = Start-Process -FilePath $agentBin -ArgumentList "--host",$agentHost,"--port",$agentPort `
      -WorkingDirectory $Root `
      -RedirectStandardOutput $agentLog `
      -RedirectStandardError $agentErr `
      -PassThru -WindowStyle Hidden
  } elseif ($agentCmd) {
    $ap = Start-Process -FilePath $agentCmd.Source -ArgumentList "--host",$agentHost,"--port",$agentPort `
      -WorkingDirectory $Root `
      -RedirectStandardOutput $agentLog `
      -RedirectStandardError $agentErr `
      -PassThru -WindowStyle Hidden
  } else {
    Write-Host "未找到 bond-agent-serve，跳过 Agent（可先 scripts/bootstrap.ps1）"
    $ap = $null
  }
  if ($ap) {
    $ap.Id | Set-Content $agentPidFile -Encoding ascii
    Write-Host "Agent 已启动 PID=$($ap.Id)"
  }
}
