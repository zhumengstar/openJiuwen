$ErrorActionPreference='Stop'
$r01Container='da-r01-test-'+[guid]::NewGuid().ToString('N').Substring(0,12)
Push-Location (Join-Path $PSScriptRoot '../..')
try {
 docker run --detach --rm --name $r01Container --tmpfs /var/lib/postgresql/data:rw --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD=synthetic_r01_only --env POSTGRES_DB=session_delete_test pgvector/pgvector:pg17
 if($LASTEXITCODE -ne 0){throw 'Isolated PostgreSQL failed'}
 for($i=0;$i -lt 80;$i++){docker exec $r01Container pg_isready -U postgres -d session_delete_test *> $null; if($LASTEXITCODE -eq 0){break}; Start-Sleep -Milliseconds 250}
 $env:R01_PG_PORT=(docker port $r01Container 5432/tcp).Trim().Split(':')[-1]
 $env:PG_DATABASE='deepanalyze_test'; $env:PG_HOST='127.0.0.1'; $env:PG_PORT='1'
 npx vitest run tests/r01-real-pg.test.ts
 $r01Exit=$LASTEXITCODE
} finally {docker rm --force $r01Container *> $null; Remove-Item Env:R01_PG_PORT -ErrorAction SilentlyContinue; Pop-Location}
exit $r01Exit
