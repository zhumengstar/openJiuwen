$ErrorActionPreference = 'Stop'
$demoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$manifest = Join-Path $demoRoot 'target\runs\rdc\process.json'
if (!(Test-Path -LiteralPath $manifest)) { throw "No process manifest: $manifest" }
$entry = Get-Content -LiteralPath $manifest -Raw | ConvertFrom-Json
$process = Get-Process -Id $entry.Pid -ErrorAction SilentlyContinue
if (!$process) { return }
if ($process.StartTime.ToUniversalTime() -ne ([DateTime]$entry.Started).ToUniversalTime()) {
    throw "PID $($entry.Pid) has been reused; leaving it running."
}
Stop-Process -Id $entry.Pid -Force
Write-Host "Stopped RDC, PID $($entry.Pid)"
