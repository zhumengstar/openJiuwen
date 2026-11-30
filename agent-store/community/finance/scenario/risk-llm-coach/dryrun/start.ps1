# Bank Risk Coach - Windows launcher (ASCII-only for PS 5.1 compatibility)
Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  risk-llm-coach - Risk Intelligence Chat Demo" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ScenarioDir = Split-Path -Parent $ScriptDir
$AgentDir = Join-Path $ScenarioDir "agent"

try {
    python --version *>$null
    if ($LASTEXITCODE -ne 0) { throw "Python check failed" }
} catch {
    Write-Host "[ERROR] Python not found!" -ForegroundColor Red
    exit 1
}

if (-not (Test-Path "$ScriptDir\.env")) {
    Copy-Item "$ScriptDir\.env.example" "$ScriptDir\.env"
    Write-Host "[INFO] Created .env from .env.example" -ForegroundColor Yellow
}

$env:PYTHONPATH = "$AgentDir;$ScriptDir;$env:PYTHONPATH"
$ApiHost = python -c "import config; print(config.API_HOST)"
$ApiPort = python -c "import config; print(config.API_PORT)"
${scheme} = "http"

# Stop a stale backend from a previous run that is still holding the port;
# otherwise the new instance dies with "address in use" while health check
# still hits the old one (leading to a dangling Wait-Process).
$listener = Get-NetTCPConnection -LocalPort $ApiPort -State Listen `
    -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listener) {
    $oldPid = $listener.OwningProcess
    $oldCmd = (Get-CimInstance Win32_Process -Filter "ProcessId=$oldPid" `
        -ErrorAction SilentlyContinue).CommandLine
    if ($oldCmd -and $oldCmd -like "*backend\app.py*") {
        Write-Host "[INFO] Old backend instance (PID $oldPid) still running on port ${ApiPort}; stopping it first to load latest code..." -ForegroundColor Yellow
        Stop-Process -Id $oldPid -Force -ErrorAction SilentlyContinue
        Start-Sleep -Milliseconds 800
    }
}

Write-Host "[INFO] Starting FastAPI backend (${scheme}://${ApiHost}:${ApiPort}) ..." -ForegroundColor Yellow
$backend = Start-Process -FilePath python -ArgumentList "`"$ScriptDir\backend\app.py`"" `
    -WorkingDirectory $ScriptDir -PassThru -WindowStyle Hidden

Write-Host "[INFO] Waiting for backend to be ready..." -ForegroundColor Yellow
$ready = $false
for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Seconds 1
    try {
        $r = Invoke-WebRequest -Uri "${scheme}://${ApiHost}:${ApiPort}/api/health" `
            -UseBasicParsing -TimeoutSec 2
        if ($r.StatusCode -eq 200) { $ready = $true; break }
    } catch { }
}
if (-not $ready) {
    Write-Host "[ERROR] Backend failed to start, please check logs!" -ForegroundColor Red
    Stop-Process -Id $backend.Id -Force -ErrorAction SilentlyContinue
    exit 1
}
Write-Host "[OK] Backend ready: ${scheme}://${ApiHost}:${ApiPort}/" -ForegroundColor Green

Write-Host "[INFO] Backend running. Press Ctrl+C to stop..." -ForegroundColor Yellow
try {
    # Poll instead of Wait-Process so a process that already exited (e.g.
    # killed by port conflict) does not raise an unhandled error.
    while ($true) {
        if (-not (Get-Process -Id $backend.Id -ErrorAction SilentlyContinue)) {
            Write-Host "[INFO] Backend process (PID $($backend.Id)) has exited." -ForegroundColor Yellow
            break
        }
        Start-Sleep -Milliseconds 500
    }
}
finally {
    Stop-Process -Id $backend.Id -Force -ErrorAction SilentlyContinue
}
