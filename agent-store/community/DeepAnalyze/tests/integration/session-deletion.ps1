$ErrorActionPreference = 'Stop'
$sessionTestContainer = 'da-session-delete-test-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$sessionTestPassword = [guid]::NewGuid().ToString('N')
$sessionTestExit = 1
Push-Location (Resolve-Path (Join-Path $PSScriptRoot '../..'))
try {
    $null = docker run --detach --rm --name $sessionTestContainer --tmpfs /var/lib/postgresql/data:rw --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD=$sessionTestPassword --env POSTGRES_DB=session_delete_test pgvector/pgvector:pg17
    if ($LASTEXITCODE -ne 0) { throw 'Synthetic PostgreSQL container failed to start' }
    $sessionTestReady = $false
    for ($sessionTestAttempt = 0; $sessionTestAttempt -lt 80; $sessionTestAttempt++) {
        docker exec $sessionTestContainer pg_isready -h 127.0.0.1 -U postgres -d session_delete_test *> $null
        if ($LASTEXITCODE -eq 0) { $sessionTestReady = $true; break }
        Start-Sleep -Milliseconds 250
    }
    if (-not $sessionTestReady) { throw 'Synthetic PostgreSQL readiness timed out' }
    $env:SESSION_DELETE_PG_PORT = (docker port $sessionTestContainer 5432/tcp).Trim().Split(':')[-1]
    $env:SESSION_DELETE_PG_PASSWORD = $sessionTestPassword
    $env:PG_DATABASE = 'deepanalyze_test'
    $env:PG_HOST = '127.0.0.1'
    $env:PG_PORT = '1'
    npx vitest run src/services/session/__tests__/session-deletion-pg.integration.test.ts
    $sessionTestExit = $LASTEXITCODE
} finally {
    docker rm --force $sessionTestContainer *> $null
    Remove-Item Env:SESSION_DELETE_PG_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SESSION_DELETE_PG_PORT -ErrorAction SilentlyContinue
    Pop-Location
}
exit $sessionTestExit
