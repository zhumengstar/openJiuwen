# Initialize MySQL schema from sql/init_bond_all.sql (Windows)
# Forces utf8mb4 to avoid GBK client mangling Chinese text.
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $Root "sql\init_bond_all.sql"))) {
  throw "Run from community/bond-assistant (sql/init_bond_all.sql missing)"
}

function Find-Mysql {
  $cmd = Get-Command mysql -ErrorAction SilentlyContinue
  if ($cmd) { return $cmd.Source }
  $candidates = @(
    "D:\MySQL\MySQL Server 8.0\bin\mysql.exe",
    "C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
    "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe",
    "C:\xampp\mysql\bin\mysql.exe"
  )
  foreach ($p in $candidates) {
    if (Test-Path -LiteralPath $p) { return $p }
  }
  return $null
}

# Load .env
$envFile = Join-Path $Root ".env"
if (Test-Path $envFile) {
  Get-Content $envFile | ForEach-Object {
    if ($_ -match '^\s*#' -or $_ -match '^\s*$') { return }
    if ($_ -match '^\s*([^=]+)=(.*)$') {
      $k = $Matches[1].Trim()
      $v = $Matches[2].Trim().Trim('"').Trim("'")
      [Environment]::SetEnvironmentVariable($k, $v, "Process")
    }
  }
}

$user = $env:DB_USER
$host = if ($env:DB_HOST) { $env:DB_HOST } else { "127.0.0.1" }
$port = if ($env:DB_PORT) { $env:DB_PORT } else { "3306" }
$pwd = $env:DB_PASSWORD
if (-not $user) { throw "DB_USER missing in .env" }

$mysql = Find-Mysql
if (-not $mysql) { throw "mysql client not found. Add MySQL bin to PATH." }

$sql = Join-Path $Root "sql\init_bond_all.sql"
Write-Host "==> init db via $mysql (utf8mb4) user=$user host=$host"
$env:MYSQL_PWD = $pwd
try {
  $argList = @(
    "--default-character-set=utf8mb4",
    "-u", $user,
    "-h", $host,
    "-P", $port
  )
  # Use cmd redirection so file bytes are not re-encoded by PowerShell
  $cmdLine = '"' + $mysql + '" ' + ($argList -join ' ') + ' < "' + $sql + '"'
  cmd.exe /c $cmdLine
  if ($LASTEXITCODE -ne 0) { throw "mysql import failed, exit=$LASTEXITCODE" }
} finally {
  Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue
}

$db = if ($env:DB_NAME) { $env:DB_NAME } else { "bond_assistant_db" }
Write-Host "==> verify rooms in $db"
& $mysql --default-character-set=utf8mb4 -u $user -h $host -P $port $db -e "SELECT COUNT(*) AS room_cnt FROM bond_room WHERE status=1; SELECT room_id, room_name FROM bond_room ORDER BY room_id LIMIT 3;"
Write-Host "==> done"
