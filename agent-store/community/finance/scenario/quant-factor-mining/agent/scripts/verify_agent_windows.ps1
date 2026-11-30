# agent-store：验收 quant-factor-mining（Windows）— 健康检查
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path | Split-Path -Parent
Set-Location $Root

$dotenv = Join-Path $Root ".env"
if (Test-Path $dotenv) {
    Get-Content $dotenv | ForEach-Object {
        if ($_ -match '^\s*#' -or $_ -notmatch '=') { return }
        $k, $v = $_ -split '=', 2
        Set-Item -Path "env:$($k.Trim())" -Value $v.Trim()
    }
    Write-Host "Loaded .env"
}

$port = if ($env:FACTOR_AGENT_PORT) { $env:FACTOR_AGENT_PORT } else { "8092" }
$base = if ($env:FACTOR_AGENT_URL) { $env:FACTOR_AGENT_URL.TrimEnd('/') } else { "http://127.0.0.1:$port" }

Write-Host "==> [agent-store] verify quant-factor-mining (Windows) against $base"

$resp = Invoke-WebRequest -Uri "$base/health" -UseBasicParsing -TimeoutSec 5
Write-Host $resp.Content
$json = $resp.Content | ConvertFrom-Json
if (-not $json.workshop_loaded) {
    throw "workshop_loaded is false"
}
if (-not $json.llm_configured) {
    if ($json.demo_mode) {
        Write-Host "llm_configured=false，demo_mode=true（本地演示因子可用）"
    } else {
        Write-Warning "llm_configured is false（请配置 FACTOR_AGENT_* 或设 FACTOR_DEMO_MODE=1）"
    }
}
Write-Host "OK: verify done"
