# Bootstrap bond-assistant (Windows): venv + deps
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

Write-Host "==> bond-assistant bootstrap"
Write-Host "Root: $Root"

if (Test-Path "$Root\.env") {
  Get-Content "$Root\.env" | ForEach-Object {
    if ($_ -match '^\s*#' -or $_ -match '^\s*$') { return }
    if ($_ -match '^\s*([^=]+)=(.*)$') {
      $k = $Matches[1].Trim()
      $v = $Matches[2].Trim().Trim('"').Trim("'")
      [Environment]::SetEnvironmentVariable($k, $v, "Process")
    }
  }
  Write-Host "Loaded .env"
}

$Python = Get-Command python -ErrorAction SilentlyContinue
if (-not $Python) { throw "python not found" }

$venvPy = Join-Path $Root "backend\venv\Scripts\python.exe"
if (-not (Test-Path $venvPy)) {
  Write-Host "==> Create venv"
  & python -m venv (Join-Path $Root "backend\venv")
}

$pip = Join-Path $Root "backend\venv\Scripts\pip.exe"
Write-Host "==> Install requirements"
& $pip install -U pip wheel
& $pip install -r (Join-Path $Root "requirements.txt")
if (Test-Path (Join-Path $Root "agent\pyproject.toml")) {
  Write-Host "==> Install agent package"
  & $pip install -e "$(Join-Path $Root 'agent')[runtime]"
}

Write-Host "==> Bootstrap done."
Write-Host "Next: edit .env (DB_* + BOND_QUOTE_API_*), init sql, then .\scripts\start.ps1"
