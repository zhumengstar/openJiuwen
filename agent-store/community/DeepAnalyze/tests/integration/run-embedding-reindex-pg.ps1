param([string]$PlatformRoot = '')
$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if (-not $PlatformRoot) { $PlatformRoot = (Resolve-Path (Join-Path $projectRoot '../../../../DeepAnalyze-develop')).Path }
$testContainer = 'da-embedding-test-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$testPassword = [guid]::NewGuid().ToString('N')
$testExit = 1
Push-Location $PlatformRoot
try {
    $null = docker run --pull never --detach --rm --name $testContainer --tmpfs /var/lib/postgresql/data:rw --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD=$testPassword --env POSTGRES_DB=synthetic_cron_test pgvector/pgvector:pg17
    if ($LASTEXITCODE -ne 0) { throw 'Synthetic PostgreSQL container failed to start' }
    $ready = $false
    for ($attempt = 0; $attempt -lt 40; $attempt++) {
        docker exec $testContainer pg_isready -U postgres -d synthetic_cron_test *> $null
        if ($LASTEXITCODE -eq 0) { $ready = $true; break }
        Start-Sleep -Milliseconds 250
    }
    if (-not $ready) { throw 'Synthetic PostgreSQL readiness timed out' }
    $env:SYNTHETIC_CRON_PG_PORT = (docker port $testContainer 5432/tcp).Trim().Split(':')[-1]
    $env:PGPASSWORD = $testPassword
    $env:SYNTHETIC_TS_ROOT = $projectRoot
    node --experimental-strip-types --test --test-reporter=spec packages/service-knowledge/tests/embedding-maintenance.integration.test.ts
    $testExit = $LASTEXITCODE
} finally {
    docker rm --force $testContainer *> $null
    Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SYNTHETIC_CRON_PG_PORT -ErrorAction SilentlyContinue
    Remove-Item Env:SYNTHETIC_TS_ROOT -ErrorAction SilentlyContinue
    Pop-Location
}
exit $testExit
