$ErrorActionPreference = "Stop"
$DryRoot = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$AgentRoot = Join-Path (Split-Path -Parent $DryRoot) "agent"
Set-Location $DryRoot
if (Test-Path .env) { Get-Content .env | ForEach-Object { if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }; $k,$v = $_.Split('=',2); [Environment]::SetEnvironmentVariable($k.Trim(), $v.Trim(), 'Process') } }
$venv = Join-Path $DryRoot ".venv-agent"
if (-not (Test-Path $venv)) { python -m venv $venv }
& "$venv\Scripts\pip.exe" install -e "$AgentRoot[runtime]"
$env:BSD_ROOT = $DryRoot
$env:BSD_SERVE_FRONTEND = "1"
if (-not $env:BSD_DEMO_MODE) { $env:BSD_DEMO_MODE = "1" }
if (-not $env:BSD_AGENT_PORT) { $env:BSD_AGENT_PORT = "8130" }
& "$venv\Scripts\python.exe" -m broker_suitability_desk.service_cli --host 0.0.0.0 --port $env:BSD_AGENT_PORT
