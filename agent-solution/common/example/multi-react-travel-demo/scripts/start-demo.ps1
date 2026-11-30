param(
    [ValidateSet('static', 'dynamic', 'mixed-trip-static', 'mixed-hotel-static')]
    [string]$Mode = 'static'
)

$ErrorActionPreference = 'Stop'
$demoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$runRoot = Join-Path $demoRoot "target\runs\$Mode"
foreach ($key in @('LLM_API_KEY', 'LLM_API_BASE', 'LLM_MODEL')) {
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($key))) {
        throw "Set $key in the current shell before starting the demo."
    }
}
if ($Mode -ne 'static' -and [string]::IsNullOrWhiteSpace($env:RDC_TOKEN)) {
    throw 'Set RDC_TOKEN and start RDC/Nacos before using dynamic discovery.'
}

$roles = @(
    @{ Name = 'hotel'; Port = 18093; PortVariable = 'TRAVEL_HOTEL_PORT'; Card = '/a2a/agents/travel-hotel/.well-known/agent-card.json' },
    @{ Name = 'trip'; Port = 18092; PortVariable = 'TRAVEL_TRIP_PORT'; Card = '/.well-known/agent-card.json' },
    @{ Name = 'mainplan'; Port = 18091; PortVariable = 'TRAVEL_MAINPLAN_PORT'; Card = '/.well-known/agent-card.json' }
)
foreach ($role in $roles) {
    $configuredPort = [Environment]::GetEnvironmentVariable($role.PortVariable)
    if ($configuredPort) { $role.Port = [int]$configuredPort }
    $role.Jar = Join-Path $demoRoot "agent-$($role.Name)\target\travel-demo-$($role.Name)-0.1.2.jar"
    if (!(Test-Path -LiteralPath $role.Jar)) { throw "Build the demo first: missing $($role.Jar)" }
    if (Get-NetTCPConnection -State Listen -LocalPort $role.Port -ErrorAction SilentlyContinue) {
        throw "Port $($role.Port) is already occupied. Stop the existing process or change the TRAVEL_*_PORT variables."
    }
}
if (@($roles.Port | Select-Object -Unique).Count -ne $roles.Count) { throw 'Each runtime needs a distinct port.' }
New-Item -ItemType Directory -Force -Path $runRoot | Out-Null
$started = @()
try {
    foreach ($role in $roles) {
        $roleLogRoot = Join-Path $runRoot $role.Name
        New-Item -ItemType Directory -Force -Path $roleLogRoot | Out-Null
        $arguments = @(
            '-Xms128m', '-Xmx768m', '-Dfile.encoding=UTF-8', "`"-DLOG_HOME=$roleLogRoot`"",
            '-jar', "`"$($role.Jar)`"", "--spring.profiles.active=$Mode",
            "`"--logging.file.name=$roleLogRoot\application.log`""
        )
        $process = Start-Process -FilePath (Get-Command java).Source -ArgumentList $arguments `
            -WorkingDirectory $demoRoot -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput (Join-Path $roleLogRoot 'stdout.log') `
            -RedirectStandardError (Join-Path $roleLogRoot 'stderr.log')
        $started += [pscustomobject]@{
            Role = $role.Name; Pid = $process.Id; Jar = $role.Jar
            Started = $process.StartTime.ToUniversalTime().ToString('o'); Port = $role.Port
        }
        $started | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $runRoot 'processes.json') -Encoding UTF8
        $ready = $false
        $deadline = (Get-Date).AddSeconds(120)
        while ((Get-Date) -lt $deadline) {
            $process.Refresh()
            if ($process.HasExited) { throw "$($role.Name) exited. See $roleLogRoot\stderr.log and stdout.log." }
            try {
                $null = Invoke-RestMethod -Uri "http://127.0.0.1:$($role.Port)$($role.Card)" -TimeoutSec 3
                $ready = $true
                break
            } catch { Start-Sleep -Seconds 2 }
        }
        if (!$ready) { throw "$($role.Name) did not become ready within 120 seconds. See $roleLogRoot." }
        Write-Host "$($role.Name) ready on $($role.Port), PID $($process.Id), profile $Mode"
    }
    Write-Host "Logs and process manifest: $runRoot"
} catch {
    foreach ($entry in $started) {
        $current = Get-Process -Id $entry.Pid -ErrorAction SilentlyContinue
        if ($current -and $current.StartTime.ToUniversalTime().ToString('o') -eq $entry.Started) {
            Stop-Process -Id $entry.Pid -Force -ErrorAction SilentlyContinue
        }
    }
    throw
}
