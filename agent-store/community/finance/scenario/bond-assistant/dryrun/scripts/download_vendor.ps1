# Download frontend vendor assets (Windows PowerShell)
# Usage: .\scripts\download_vendor.ps1
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $Root "frontend"))) {
  throw "Run this script from community/bond-assistant"
}
Set-Location $Root

function Find-GitBash {
  $candidates = @()
  $gitCmd = Get-Command git -ErrorAction SilentlyContinue
  if ($gitCmd -and $gitCmd.Source) {
    $gitDir = Split-Path (Split-Path $gitCmd.Source -Parent) -Parent
    $candidates += (Join-Path $gitDir "bin\bash.exe")
  }
  $candidates += @(
    "C:\Program Files\Git\bin\bash.exe",
    "C:\Program Files (x86)\Git\bin\bash.exe",
    (Join-Path $env:LOCALAPPDATA "Programs\Git\bin\bash.exe")
  )
  foreach ($p in $candidates) {
    if ($p -and (Test-Path -LiteralPath $p)) { return $p }
  }
  return $null
}

$bash = Find-GitBash
if (-not $bash) {
  throw "Git Bash (bash.exe) not found. Install Git for Windows and retry."
}

$rootUnix = ($Root -replace "\\", "/")
$shUnix = (($Root + "\scripts\download_vendor_js.sh") -replace "\\", "/")
Write-Host "==> download vendor via $bash"
& $bash -lc "VENDOR_DIR='$rootUnix/frontend/common/js/vendor' bash '$shUnix'"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$css = Join-Path $Root "frontend\common\js\vendor\bootstrap.min.css"
if (-not (Test-Path -LiteralPath $css)) {
  throw "Missing frontend\common\js\vendor\bootstrap.min.css"
}
$len = (Get-Item -LiteralPath $css).Length
Write-Host "==> OK bootstrap.min.css ($len bytes)"
