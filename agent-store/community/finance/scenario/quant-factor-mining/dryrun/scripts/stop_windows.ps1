$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path | Split-Path -Parent
$pidFile = Join-Path $Root ".factor-mining.pid"
if (Test-Path $pidFile) {
    $pid = (Get-Content $pidFile -Raw).Trim()
    if ($pid -match '^\d+$') {
        Stop-Process -Id ([int]$pid) -Force -ErrorAction SilentlyContinue
        Write-Host "Stopped pid $pid"
    }
    Remove-Item $pidFile -ErrorAction SilentlyContinue
} else {
    Write-Host "No pid file"
}
