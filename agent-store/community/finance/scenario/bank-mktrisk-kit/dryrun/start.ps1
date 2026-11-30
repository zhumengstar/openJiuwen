# Bank Market Risk Kit - Windows launcher (ASCII-only for PS 5.1 compatibility)
Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  Bank Market Risk Kit - Web Demo" -ForegroundColor Cyan
Write-Host "  Market Risk Dashboard (Exposure / IRRBB / VaR / Stress)" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ScenarioDir = Split-Path -Parent $ScriptDir

# Check Python
try {
    python --version *>$null
    if ($LASTEXITCODE -ne 0) { throw "Python check failed" }
} catch {
    Write-Host "[ERROR] Python not found!" -ForegroundColor Red
    exit 1
}
Write-Host "[INFO] Python: $(python --version 2>&1)" -ForegroundColor Cyan

# Create .env from example on first run
if (-not (Test-Path "$ScriptDir\.env")) {
    Copy-Item "$ScriptDir\.env.example" "$ScriptDir\.env"
    Write-Host "[INFO] Created .env from .env.example" -ForegroundColor Yellow
}

# Install dependencies
Write-Host "[INFO] Installing dependencies..." -ForegroundColor Yellow
python -m pip install -r "$ScriptDir\requirements.txt" -q 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Host "[ERROR] Failed to install dependencies!" -ForegroundColor Red
    exit 1
}

# Resolve host/ports from config.py (reads .env)
$env:PYTHONPATH = "$ScenarioDir\agent;$ScriptDir;$env:PYTHONPATH"
$ApiHost = python -c "import config; print(config.API_HOST)"
$ApiPort = python -c "import config; print(config.API_PORT)"
$DashPort = python -c "import config; print(config.DASHBOARD_PORT)"
${scheme} = "http"

# Start FastAPI backend (background)
Write-Host "[INFO] Starting FastAPI backend (${scheme}://${ApiHost}:${ApiPort}) ..." -ForegroundColor Yellow
$backend = Start-Process -FilePath python -ArgumentList "`"$ScriptDir\backend\app.py`"" `
    -WorkingDirectory $ScriptDir -PassThru -WindowStyle Hidden

# Wait for backend readiness (max 30s)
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
Write-Host "[OK] Backend ready: ${scheme}://${ApiHost}:${ApiPort}/docs" -ForegroundColor Green

# Start Streamlit dashboard (foreground; backend stops on exit)
Write-Host "[INFO] Starting Streamlit dashboard (${scheme}://localhost:${DashPort}) ..." -ForegroundColor Yellow
try {
    python -m streamlit run "$ScriptDir\frontend\dashboard.py" `
        --server.port $DashPort --server.headless true --browser.gatherUsageStats false
} finally {
    Write-Host "[INFO] Stopping backend..." -ForegroundColor Yellow
    Stop-Process -Id $backend.Id -Force -ErrorAction SilentlyContinue
}
