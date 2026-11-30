# AAS-System launcher for Task Scheduler
$ErrorActionPreference = "SilentlyContinue"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$logDir = Join-Path $dir "..\logs"
if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Force -Path $logDir | Out-Null }
Set-Location $dir
$python = $env:PYTHON_EXE
if (-not $python) { throw "PYTHON_EXE not set" }
& $python app.py *>> (Join-Path $logDir "aas-system.log")
