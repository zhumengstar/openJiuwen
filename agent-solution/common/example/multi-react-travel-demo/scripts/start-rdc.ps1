param(
    [string]$NacosAddress = '127.0.0.1:8848',
    [int]$Port = 8092,
    [string]$TenantId = 'travel-demo-dynamic'
)

$ErrorActionPreference = 'Stop'
$demoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$rdcJar = Join-Path $demoRoot '..\..\agent-bus\registry-discovery-center\target\agent-rdc-0.1.3.jar'
if (!(Test-Path -LiteralPath $rdcJar)) { throw "Build RDC first: missing $rdcJar" }
if ([string]::IsNullOrWhiteSpace($env:RDC_TOKEN)) { throw 'Set RDC_TOKEN to the same value used by the demo processes.' }
if (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue) { throw "Port $Port is occupied." }

$runRoot = Join-Path $demoRoot 'target\runs\rdc'
New-Item -ItemType Directory -Force -Path $runRoot | Out-Null
$previousToken = $env:RDC_REGISTRY_API_TOKEN
$previousAddress = $env:RDC_NACOS_SERVER_ADDR
$previousSecret = $env:RDC_ROUTE_HANDLE_SECRET
$process = $null
try {
    $env:RDC_REGISTRY_API_TOKEN = $env:RDC_TOKEN
    $env:RDC_NACOS_SERVER_ADDR = $NacosAddress
    if ([string]::IsNullOrWhiteSpace($env:RDC_ROUTE_HANDLE_SECRET)) {
        $env:RDC_ROUTE_HANDLE_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    }
    $arguments = @(
        '-Xms128m', '-Xmx512m', '-Dfile.encoding=UTF-8', "`"-DLOG_HOME=$runRoot`"",
        '-jar', "`"$rdcJar`"", "--server.port=$Port", '--openjiuwen.registry.backend=nacos',
        '--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration',
        "`"--logging.file.name=$runRoot\application.log`""
    )
    $process = Start-Process -FilePath (Get-Command java).Source -ArgumentList $arguments `
        -WorkingDirectory $runRoot -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $runRoot 'stdout.log') `
        -RedirectStandardError (Join-Path $runRoot 'stderr.log')
    @{ Pid = $process.Id; Started = $process.StartTime.ToUniversalTime().ToString('o'); Port = $Port; Jar = $rdcJar } |
        ConvertTo-Json | Set-Content -LiteralPath (Join-Path $runRoot 'process.json') -Encoding UTF8
    $deadline = (Get-Date).AddSeconds(90)
    while ((Get-Date) -lt $deadline) {
        $process.Refresh()
        if ($process.HasExited) { throw "RDC exited; inspect $runRoot\stdout.log and stderr.log." }
        try {
            $null = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/v2/agents" -TimeoutSec 10 `
                -Headers @{ Authorization = "Bearer $env:RDC_TOKEN"; 'X-Tenant-ID' = $TenantId }
            Write-Host "RDC ready on $Port, PID $($process.Id), backend=nacos ($NacosAddress)"
            return
        } catch { Start-Sleep -Seconds 2 }
    }
    throw "RDC did not become ready; inspect $runRoot."
} catch {
    if ($process -and !$process.HasExited) { $process.Kill() }
    throw
} finally {
    $env:RDC_REGISTRY_API_TOKEN = $previousToken
    $env:RDC_NACOS_SERVER_ADDR = $previousAddress
    $env:RDC_ROUTE_HANDLE_SECRET = $previousSecret
}
