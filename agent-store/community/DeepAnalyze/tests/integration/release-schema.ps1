$ErrorActionPreference = 'Stop'
$sessionTestContainer = 'da-f13-schema-test-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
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
    npx vitest run src/store/__tests__/schema-fence-pg.integration.test.ts
    $sessionTestExit = $LASTEXITCODE
    if ($sessionTestExit -eq 0) {
      # Use the actual production bundle against an empty isolated DB: fail closed,
      # without repairing schema, opening HTTP listeners or starting a worker.
      $env:PG_PORT = $env:SESSION_DELETE_PG_PORT
      $env:PG_USER = 'postgres'
      $env:PG_PASSWORD = $sessionTestPassword
      $env:PG_DATABASE = 'session_delete_test'
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js --verify-only
      if ($LASTEXITCODE -ne 1) { throw 'Production verify-only bundle must fail on an unmigrated database' }
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js
      if ($LASTEXITCODE -ne 0) { throw 'Production one-shot migration failed against fresh isolated PostgreSQL' }
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js --verify-only
      if ($LASTEXITCODE -ne 0) { throw 'Production verify-only did not admit migrated schema' }
      # Each mutation is rolled back in the same isolated database session.
      $f57faults = @(
        'ALTER TABLE remote_task_recovery DROP COLUMN lease_owner',
        'DROP POLICY recovery_scope ON remote_task_recovery',
        'ALTER POLICY recovery_scope ON remote_task_recovery USING (true)',
        'ALTER POLICY recovery_scope ON remote_task_recovery WITH CHECK (true)',
        'ALTER TABLE remote_task_recovery NO FORCE ROW LEVEL SECURITY',
        'ALTER TABLE remote_task_recovery DISABLE ROW LEVEL SECURITY',
        'ALTER TABLE remote_task_recovery ALTER COLUMN reason DROP NOT NULL',
        'ALTER TABLE remote_task_recovery ALTER COLUMN attempts TYPE bigint',
        'ALTER TABLE remote_task_recovery DROP CONSTRAINT remote_task_recovery_task_id_fkey',
        'ALTER TABLE remote_task_recovery DROP CONSTRAINT remote_task_recovery_session_id_fkey'
      )
      $f57source = Get-Content src/store/schema-fence.ts -Raw
      $f57sql = [regex]::Match($f57source, 'export const REMOTE_SCHEMA_SQL = `([\s\S]*?)`;').Groups[1].Value
      foreach ($f57fault in $f57faults) {
        $f57result = "BEGIN; $f57fault; SELECT ($f57sql) AS ready; ROLLBACK;" | docker exec -i $sessionTestContainer psql -XAt -v ON_ERROR_STOP=1 -U postgres -d session_delete_test
        if ($LASTEXITCODE -ne 0 -or $f57result -notcontains 'f') { throw "057 admission accepted fault: $f57fault" }
      }
      $f13versions = docker exec $sessionTestContainer psql -At -U postgres -d session_delete_test -c 'SELECT string_agg(version::text,chr(44) ORDER BY version) FROM _pg_migrations WHERE version>=53;'
      if ($f13versions.Trim() -ne '53,54,55,56,57') { throw 'Production CLI omitted or reordered a v3 data-plane migration' }
      docker exec $sessionTestContainer psql -U postgres -d session_delete_test -c 'DELETE FROM _pg_migrations WHERE version=57;' *> $null
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js --verify-only
      if ($LASTEXITCODE -ne 1) { throw 'Schema 056 must not pass declared schema 057 readiness' }
      docker exec $sessionTestContainer psql -U postgres -d session_delete_test -c "INSERT INTO _pg_migrations(version,name) VALUES(57,'synthetic_verified'); ALTER TABLE settings DISABLE TRIGGER capture_embedding_reindex_request;" *> $null
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js --verify-only
      if ($LASTEXITCODE -ne 1) { throw 'Disabled 056 request capture must block readiness' }
      docker exec $sessionTestContainer psql -U postgres -d session_delete_test -c 'ALTER TABLE settings ENABLE TRIGGER capture_embedding_reindex_request; ALTER TABLE cron_execution_journal RENAME TO synthetic_missing_journal;' *> $null
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js --verify-only
      if ($LASTEXITCODE -ne 1) { throw 'Missing 054 journal must block readiness' }
      docker exec $sessionTestContainer psql -U postgres -d session_delete_test -c 'ALTER TABLE synthetic_missing_journal RENAME TO cron_execution_journal;' *> $null
      & 'C:/Users/zhong/AppData/Roaming/npm/node_modules/bun/bin/bun.exe' run dist/store/migrate-cli.js --verify-only
      if ($LASTEXITCODE -ne 0) { throw 'Repaired complete schema must pass readonly readiness' }

    }
} finally {
    docker rm --force $sessionTestContainer *> $null
    Remove-Item Env:SESSION_DELETE_PG_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SESSION_DELETE_PG_PORT -ErrorAction SilentlyContinue
    Pop-Location
}
exit $sessionTestExit
