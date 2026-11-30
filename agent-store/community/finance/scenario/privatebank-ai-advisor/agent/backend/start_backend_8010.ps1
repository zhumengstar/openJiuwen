# 启动 PBA 后端（默认 :8010）。可选：PBA_PORT 覆盖端口。
$ErrorActionPreference = 'Stop'

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$agentRoot = Split-Path -Parent $here
$envFile = Join-Path $agentRoot '.env'

# 装载 .env（KEY=VALUE；忽略注释与空行）
if (Test-Path $envFile) {
    Get-Content $envFile | ForEach-Object {
        if ($_ -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            $value = $Matches[2].Trim().Trim('"').Trim("'")
            [Environment]::SetEnvironmentVariable($Matches[1], $value, 'Process')
        }
    }
}

$port = if ($env:PBA_PORT) { $env:PBA_PORT } else { '8010' }

Set-Location $here
python -m uvicorn pba_backend.app:app --port $port
