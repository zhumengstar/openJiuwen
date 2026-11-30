$ErrorActionPreference = 'Stop'
$skillTestContainer = 'da-skill-sync-test-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$skillTestPassword = [guid]::NewGuid().ToString('N')
$skillTestExit = 1
Push-Location (Resolve-Path (Join-Path $PSScriptRoot '../..'))
try {
    $null = docker run --detach --rm --name $skillTestContainer --tmpfs /var/lib/postgresql/data:rw --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD=$skillTestPassword --env POSTGRES_DB=skill_sync_test pgvector/pgvector:pg17
    if ($LASTEXITCODE -ne 0) { throw 'Synthetic PostgreSQL container failed to start' }
    $skillTestReady = $false
    for ($skillTestAttempt = 0; $skillTestAttempt -lt 40; $skillTestAttempt++) {
        docker exec $skillTestContainer pg_isready -U postgres -d skill_sync_test *> $null
        if ($LASTEXITCODE -eq 0) { $skillTestReady = $true; break }
        Start-Sleep -Milliseconds 250
    }
    if (-not $skillTestReady) { throw 'Synthetic PostgreSQL readiness timed out' }
    $env:SKILL_SYNC_PG_PORT = (docker port $skillTestContainer 5432/tcp).Trim().Split(':')[-1]
    $env:SKILL_SYNC_PG_PASSWORD = $skillTestPassword
    $env:PG_DATABASE = 'deepanalyze_test'
    $env:PG_HOST = '127.0.0.1'
    $env:PG_PORT = '1'
    npx vitest run src/services/skills/__tests__/skill-sync-pg.integration.test.ts
    $skillTestExit = $LASTEXITCODE
} finally {
    docker rm --force $skillTestContainer *> $null
    Remove-Item Env:SKILL_SYNC_PG_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SKILL_SYNC_PG_PORT -ErrorAction SilentlyContinue
    Pop-Location
}
exit $skillTestExit
