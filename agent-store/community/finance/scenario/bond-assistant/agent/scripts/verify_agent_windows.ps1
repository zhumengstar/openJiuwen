# agent-store：运行 bond-assistant 验收测试（Windows）
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path | Split-Path -Parent
Set-Location $Root

$port = if ($env:BOND_AGENT_PORT) { $env:BOND_AGENT_PORT } else { "8090" }
$base = if ($env:BOND_AGENT_URL) { $env:BOND_AGENT_URL.TrimEnd('/') } else { "http://127.0.0.1:$port" }
$env:BOND_AGENT_URL = $base

Write-Host "==> [agent-store] verify bond-assistant (Windows) against $base"

$dotenv = Join-Path $Root ".env"
if (Test-Path $dotenv) {
    Get-Content $dotenv | ForEach-Object {
        if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
        $k, $v = $_ -split '=', 2
        Set-Item -Path "env:$($k.Trim())" -Value $v.Trim()
    }
}

try {
    $r = Invoke-WebRequest -Uri "$base/health" -UseBasicParsing -TimeoutSec 5
    Write-Host $r.Content
} catch {
    Write-Warning "/health failed: $_"
}

$venv = Join-Path $Root ".venv-agent"
$py = Join-Path $venv "Scripts\python.exe"
if (-not (Test-Path $py)) {
    throw "Run scripts/deploy_agent_windows.ps1 first (creates .venv-agent)"
}

$workshopSkill = Join-Path $Root "..\..\workshop\skills\bond-quote-parse\SKILL.md"
if (-not (Test-Path $workshopSkill)) {
    throw "缺少 workshop Skill: $workshopSkill"
}

function Test-BondQuoteImport {
    & $py -c "import bond_quote" 2>$null
    return ($LASTEXITCODE -eq 0)
}

function Test-AgentProcessRunning {
    $pidFile = Join-Path $Root ".bond-agent.pid"
    if (-not (Test-Path $pidFile)) { return $false }
    $agentPidText = (Get-Content $pidFile -Raw).Trim()
    if ($agentPidText -notmatch '^\d+$') { return $false }
    return $null -ne (Get-Process -Id ([int]$agentPidText) -ErrorAction SilentlyContinue)
}

if (-not (Test-BondQuoteImport)) {
    if (Test-AgentProcessRunning) {
        throw "bond_quote missing while Agent is running. Run stop_agent_windows.ps1, then deploy_agent_windows.ps1, then verify again."
    }
    Write-Host "==> Install bond-assistant-agent (editable, agent stopped)"
    & $py -m pip install -q -e "$Root\agent[runtime]"
    if (-not (Test-BondQuoteImport)) {
        throw "bond_quote still missing. Remove .venv-agent\Lib\site-packages\~ond-assistant-agent* and redeploy."
    }
}

Write-Host "==> Install test dependencies"
& $py -m pip install -q -r "$Root\testcase\e2e\requirements-dev.txt"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "==> pytest"
& $py -m pytest "$Root\testcase\ut" "$Root\testcase\e2e\test-case-001" "$Root\testcase\e2e\test-case-002" -v --tb=short
$pytestExit = $LASTEXITCODE
if ($pytestExit -ne 0) {
    Write-Host "VERIFY FAILED (pytest exit $pytestExit)" -ForegroundColor Red
    exit $pytestExit
}

Write-Host "OK: verify done"
