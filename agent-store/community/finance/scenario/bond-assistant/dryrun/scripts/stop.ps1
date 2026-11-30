# 停止 Flask 后台与 Agent（Windows PowerShell）
$ErrorActionPreference = "Continue"
$Root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $Root "backend"))) { $Root = $PSScriptRoot }

function Stop-PidFile([string]$pidFile, [string]$label) {
  if (Test-Path $pidFile) {
    $procId = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1).Trim()
    if ($procId) {
      Write-Host "停止 $label PID $procId ..."
      Stop-Process -Id ([int]$procId) -Force -ErrorAction SilentlyContinue
    }
    Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
  }
}

Stop-PidFile (Join-Path $Root ".backend.pid") "Backend"
Stop-PidFile (Join-Path $Root ".agent.pid") "Agent"

$port = 8511
$agentPort = 8090
$envFile = Join-Path $Root ".env"
if (Test-Path $envFile) {
  $line = Get-Content $envFile | Where-Object { $_ -match '^\s*PORT_BACKEND=' } | Select-Object -First 1
  if ($line -match '=(\d+)') { $port = [int]$Matches[1] }
  $aline = Get-Content $envFile | Where-Object { $_ -match '^\s*BOND_AGENT_PORT=' } | Select-Object -First 1
  if ($aline -match '=(\d+)') { $agentPort = [int]$Matches[1] }
}
foreach ($p in @($port, $agentPort)) {
  Get-NetTCPConnection -LocalPort $p -ErrorAction SilentlyContinue |
    ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }
}
Write-Host "已停止（若仍占用端口请手动结束进程）"
