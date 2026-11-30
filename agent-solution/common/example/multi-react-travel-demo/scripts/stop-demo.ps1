param(
    [ValidateSet('static', 'dynamic', 'mixed-trip-static', 'mixed-hotel-static')]
    [string]$Mode = 'static'
)

$ErrorActionPreference = 'Stop'
$demoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$manifest = Join-Path $demoRoot "target\runs\$Mode\processes.json"
if (!(Test-Path -LiteralPath $manifest)) { throw "No process manifest: $manifest" }
foreach ($entry in @(Get-Content -LiteralPath $manifest -Raw | ConvertFrom-Json)) {
    $process = Get-Process -Id $entry.Pid -ErrorAction SilentlyContinue
    if (!$process) { continue }
    if ($process.StartTime.ToUniversalTime() -ne ([DateTime]$entry.Started).ToUniversalTime()) {
        Write-Warning "PID $($entry.Pid) has been reused; leaving it running."
        continue
    }
    Stop-Process -Id $entry.Pid -Force
    Write-Host "Stopped $($entry.Role), PID $($entry.Pid)"
}
# Stop-Process is a hard stop on Windows. Dynamic registrations age out by RDC heartbeat TTL.
