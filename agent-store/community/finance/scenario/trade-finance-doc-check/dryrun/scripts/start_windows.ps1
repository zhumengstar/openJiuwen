$ErrorActionPreference = "Stop"
$DryRoot = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$AgentRoot = Join-Path (Split-Path -Parent $DryRoot) "agent"
Set-Location $DryRoot
if (Test-Path .env) { Get-Content .env | ForEach-Object { if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }; $k,$v = $_.Split('=',2); [Environment]::SetEnvironmentVariable($k.Trim(), $v.Trim(), 'Process') } }
$venv = Join-Path $DryRoot ".venv-agent"
if (-not (Test-Path $venv)) { python -m venv $venv }
& "$venv\Scripts\pip.exe" install -e "$AgentRoot[runtime]"
$env:TFD_ROOT = $DryRoot
$env:TFD_SERVE_FRONTEND = "1"
if (-not $env:TFD_DEMO_MODE) { $env:TFD_DEMO_MODE = "1" }
if (-not $env:TFD_AGENT_PORT) { $env:TFD_AGENT_PORT = "8150" }
& "$venv\Scripts\python.exe" -m trade_finance_doc_check.service_cli --host 0.0.0.0 --port $env:TFD_AGENT_PORT
