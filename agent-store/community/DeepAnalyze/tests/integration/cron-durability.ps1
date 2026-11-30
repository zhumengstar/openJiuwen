param([string]$ToolsRoot)
$ErrorActionPreference = 'Stop'
$tsRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
if (-not $ToolsRoot) { $ToolsRoot = [IO.Path]::GetFullPath((Join-Path $tsRoot '..\..\..\..\DeepAnalyze-develop')) }
if (-not (Test-Path -LiteralPath (Join-Path $ToolsRoot 'packages\scheduler\src\occurrences.ts'))) { throw 'ToolsRoot must point to the modified tool platform' }
$containerName = 'synthetic-cron-' + [guid]::NewGuid().ToString('N').Substring(0,12)
$created = $false
$saved = @{}
foreach ($key in @('SYNTHETIC_CRON_PG_PORT','CRON_TEST_TOOL_PLATFORM_ROOT','PG_HOST','PG_PORT','PG_DATABASE')) { $saved[$key] = [Environment]::GetEnvironmentVariable($key,'Process') }
try {
  $env:CRON_TEST_TOOL_PLATFORM_ROOT = $ToolsRoot
  # No deployed credentials or volumes. Trust is confined to an ephemeral,
  # loopback-only synthetic database and the container is removed on exit.
  $containerId = docker run --detach --rm --name $containerName --env POSTGRES_HOST_AUTH_METHOD=trust --env POSTGRES_DB=synthetic_cron_test --publish 127.0.0.1::5432 pgvector/pgvector:pg17
  if ($LASTEXITCODE -ne 0) { throw 'Synthetic PostgreSQL could not start' }
  $created = $true
  $endpoint = docker port $containerName 5432/tcp
  if ($LASTEXITCODE -ne 0 -or $endpoint -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Synthetic database must bind only to loopback' }
  $env:SYNTHETIC_CRON_PG_PORT = $Matches[1]
  $ready = $false
  for ($attempt=0; $attempt -lt 30; $attempt++) {
    # Initial image setup briefly runs a Unix-socket-only temporary server.
    # Wait for the final TCP server rather than mistaking that phase for ready.
    docker exec $containerName pg_isready --host 127.0.0.1 --username postgres --dbname synthetic_cron_test *> $null
    if ($LASTEXITCODE -eq 0) { $ready=$true; break }
    Start-Sleep -Milliseconds 500
  }
  if (-not $ready) { throw 'Synthetic PostgreSQL did not become ready' }
  Push-Location $ToolsRoot
  try {
    node --experimental-strip-types --test packages/scheduler/tests/occurrences.integration.test.ts packages/scheduler/tests/spec-agreement.test.ts packages/service-main/tests/cron-actions.test.ts packages/service-knowledge/tests/cron-reindex.test.ts
    if ($LASTEXITCODE -ne 0) { throw 'Platform cron checks failed' }
  } finally { Pop-Location }
  $env:PG_HOST='127.0.0.1'; $env:PG_PORT='1'; $env:PG_DATABASE='deepanalyze_test'
  Push-Location $tsRoot
  try {
    npx vitest run src/services/cron/__tests__/platform-pull.test.ts src/services/cron/__tests__/scheduler-platform.test.ts src/services/cron/__tests__/execution-journal.integration.test.ts
    if ($LASTEXITCODE -ne 0) { throw 'TS cron checks failed' }
    # Serial: the cross-service test deliberately resets the same synthetic DB.
    npx vitest run tests/integration/cron-ack-loss.test.ts
    if ($LASTEXITCODE -ne 0) { throw 'Cross-service lost-ACK recovery failed' }
  } finally { Pop-Location }
} finally {
  foreach ($key in $saved.Keys) { [Environment]::SetEnvironmentVariable($key,$saved[$key],'Process') }
  if ($created) {
    # Stop only the exact container created by this invocation.
    docker stop $containerName *> $null
  }
}
