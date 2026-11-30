# Compatible with Windows PowerShell 5.1 and PowerShell 7.
[CmdletBinding()]
param(
    [ValidateSet('Start', 'Stop', 'Restart')]
    [string] $Action = 'Start',
    [string] $BaseUrl = 'https://api.deepseek.com',
    [string] $Model = 'deepseek-chat',
    [int] $ReadyTimeoutSeconds = 180,
    [ValidateSet('agent-b', 'agent-a', 'deepagent-b', 'deepagent-a', 'multi-agent')]
    [string[]] $Only = @('agent-b', 'deepagent-b', 'multi-agent'),
    [switch] $CheckOnly
)

$ErrorActionPreference = 'Stop'
$java = if ($Action -ne 'Stop') { (Get-Command java -ErrorAction Stop).Source } else { $null }
$exampleRoot = Split-Path -Parent $PSScriptRoot
$originalRoot = Join-Path $exampleRoot 'agentcore-ext-remote-a2a-tool-demo'
$services = @(
    [pscustomobject]@{
        Name = 'deepagent-b'; Port = 18194
        Directory = Join-Path $exampleRoot 'agentcore-ext-deepagent-remote-a2a-demo/agent-b-deepagent-runtime'
        Jar = 'deepagent-remote-a2a-agent-b-0.1.2.jar'
    },
    [pscustomobject]@{
        Name = 'deepagent-a'; Port = 18195
        Directory = Join-Path $exampleRoot 'agentcore-ext-deepagent-remote-a2a-demo/agent-a-deepagent-runtime'
        Jar = 'deepagent-remote-a2a-agent-a-0.1.2.jar'
    },
    [pscustomobject]@{
        Name = 'agent-b'; Port = 18191
        Directory = Join-Path $originalRoot 'agent-b-versatile-runtime'
        Jar = 'agent-b-versatile-runtime-0.1.2.jar'
    },
    [pscustomobject]@{
        Name = 'agent-a'; Port = 18190
        Directory = Join-Path $originalRoot 'agent-a-deepagent-runtime'
        Jar = 'agent-a-deepagent-runtime-0.1.2.jar'
    },
    [pscustomobject]@{
        Name = 'multi-agent'; Port = 18192
        Directory = $PSScriptRoot
        Jar = 'agentcore-ext-multi-agent-runtime-0.1.2.jar'
    }
)
$services = @($services | Where-Object { $_.Name -in $Only })

function Get-VerifiedServiceProcess {
    param($Service, [int] $ProcessId)
    $application = Get-CimInstance Win32_Process -Filter "ProcessId = $ProcessId"
    if ($null -eq $application) { return }
    $jarArgument = [regex]::Match([string] $application.CommandLine,
        '(?i)(?:^|\s)-jar\s+(?:"(?<quoted>[^"]+)"|(?<plain>\S+))')
    $jar = if ($jarArgument.Groups['quoted'].Success) {
        $jarArgument.Groups['quoted'].Value
    } else { $jarArgument.Groups['plain'].Value }
    $expected = [System.IO.Path]::GetFullPath((Join-Path $Service.Directory ('target/' + $Service.Jar)))
    $matchesJar = if ([System.IO.Path]::IsPathRooted($jar)) {
        [System.IO.Path]::GetFullPath($jar) -eq $expected
    } else {
        $jar.Replace('\', '/') -eq ('target/' + $Service.Jar)
    }
    if ($application.Name -notin @('java.exe', 'javaw.exe') -or -not $jarArgument.Success -or -not $matchesJar) {
        throw "Port $($Service.Port) belongs to an unexpected process ($ProcessId); refusing to stop it."
    }
    return $application
}

function Stop-SelectedServices {
    # Reverse startup order: callers stop before their remote dependencies.
    for ($index = $services.Count - 1; $index -ge 0; $index--) {
        $service = $services[$index]
        $applications = @($running[$service.Name])
        if ($applications.Count -eq 0) {
            Write-Host "NOT RUNNING $($service.Name), port $($service.Port)"
        }
        foreach ($application in $applications) {
            $current = Get-VerifiedServiceProcess -Service $service -ProcessId $application.ProcessId
            if ($null -eq $current) { continue }
            if ($current.CreationDate -ne $application.CreationDate) {
                throw "Process $($application.ProcessId) changed since validation; refusing to stop it."
            }
            $process = Get-Process -Id $application.ProcessId -ErrorAction SilentlyContinue
            if ($null -eq $process) { continue }
            try {
                if (-not $process.HasExited) {
                    Write-Host "STOPPING $($service.Name), PID $($process.Id). Its in-memory sessions will be lost."
                    Stop-Process -InputObject $process -ErrorAction Stop
                    if (-not $process.WaitForExit(30000)) {
                        throw "$($service.Name) did not exit within 30 seconds."
                    }
                }
                Write-Host "STOPPED $($service.Name), PID $($process.Id)"
            } finally {
                $process.Dispose()
            }
        }
    }
}

# Validate every selected service before stopping or starting any process.
$running = @{}
foreach ($service in $services) {
    $jarPath = Join-Path $service.Directory ('target/' + $service.Jar)
    if ($Action -ne 'Stop' -and -not (Test-Path -LiteralPath $jarPath -PathType Leaf)) {
        throw "JAR missing: $jarPath"
    }
    $processIds = @(Get-NetTCPConnection -State Listen -LocalPort $service.Port -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique)
    if ($Action -eq 'Start' -and $processIds.Count -gt 0) {
        throw "Port $($service.Port) is occupied (PID $($processIds -join ',')). No process has been started."
    }
    $running[$service.Name] = @(foreach ($processId in $processIds) {
        Get-VerifiedServiceProcess -Service $service -ProcessId $processId
    })
}

if ($CheckOnly) {
    Write-Host "Validated action: $Action. No process was changed."
    $services | Select-Object Name, Port, Directory, Jar
    return
}

if ($Action -eq 'Stop') {
    Stop-SelectedServices
    return
}

$runDirectory = Join-Path $PSScriptRoot ('target/service-runs/' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
$null = New-Item -ItemType Directory -Path $runDirectory
$launchEnvironment = @{
    DEEPSEEK_API_KEY = $env:DEEPSEEK_API_KEY
    DEEPSEEK_BASE_URL = $BaseUrl
    DEEPSEEK_MODEL = $Model
    DEEPSEEK_PROVIDER = 'OpenAI'
    DEEP_AGENT_COMPLETION_TIMEOUT = '600s'
    DEEP_AGENT_SKILLS_DIR = Join-Path $originalRoot 'skills'
    AGENT_B_PORT = '18191'
    AGENT_A_PORT = '18190'
    MULTI_AGENT_PORT = '18192'
    MULTI_AGENT_PUBLIC_URL = 'http://127.0.0.1:18192'
    REMOTE_A2A_CARD_URL = 'http://127.0.0.1:18191'
    DEEPAGENT_B_CARD_URL = 'http://127.0.0.1:18194'
}
$savedEnvironment = @{}
$started = @()
$secret = $null

function Wait-AgentCard {
    param($Service, $Process)
    $deadline = [DateTime]::UtcNow.AddSeconds($ReadyTimeoutSeconds)
    $cardUrl = "http://127.0.0.1:$($Service.Port)/.well-known/agent-card.json"
    while ([DateTime]::UtcNow -lt $deadline) {
        $Process.Refresh()
        if ($Process.HasExited) {
            throw "$($Service.Name) exited ($($Process.ExitCode)). Check logs: $runDirectory"
        }
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $cardUrl -TimeoutSec 3
            $card = $response.Content | ConvertFrom-Json
            if ($response.StatusCode -eq 200 -and $card.name) {
                Write-Host "READY $($Service.Name): $cardUrl"
                return
            }
        } catch {
            # Spring and remote Card discovery may still be starting.
        }
        Start-Sleep -Seconds 1
    }
    throw "Card readiness timeout for $($Service.Name). Check logs: $runDirectory"
}

try {
    if ([string]::IsNullOrWhiteSpace($launchEnvironment.DEEPSEEK_API_KEY)) {
        $secret = Read-Host 'DeepSeek API key (hidden input)' -AsSecureString
        $launchEnvironment.DEEPSEEK_API_KEY = [System.Net.NetworkCredential]::new('', $secret).Password
    }
    if ([string]::IsNullOrWhiteSpace($launchEnvironment.DEEPSEEK_API_KEY)) {
        throw 'DeepSeek API key is required.'
    }
    if ($Action -eq 'Restart') {
        Stop-SelectedServices
        foreach ($service in $services) {
            if (Get-NetTCPConnection -State Listen -LocalPort $service.Port -ErrorAction SilentlyContinue) {
                throw "Port $($service.Port) is still occupied; no replacement process was started."
            }
        }
    }
    # Child processes inherit these values. Restore the caller environment below.
    foreach ($name in $launchEnvironment.Keys) {
        $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $launchEnvironment[$name], 'Process')
    }
    foreach ($service in $services) {
        $env:AGENT_B_PORT = if ($service.Name -eq 'deepagent-b') { '18194' } else { '18191' }
        $env:AGENT_A_PORT = if ($service.Name -eq 'deepagent-a') { '18195' } else { '18190' }
        $env:REMOTE_A2A_CARD_URL = if ($service.Name -eq 'deepagent-a') {
            'http://127.0.0.1:18194'
        } else { 'http://127.0.0.1:18191' }
        $stdout = Join-Path $runDirectory ($service.Name + '.stdout.log')
        $stderr = Join-Path $runDirectory ($service.Name + '.stderr.log')
        $jarPath = Join-Path $service.Directory ('target/' + $service.Jar)
        $process = Start-Process -FilePath $java -WorkingDirectory $service.Directory `
            -ArgumentList @('-Dfile.encoding=UTF-8', '-Dsun.stdout.encoding=UTF-8', '-Dsun.stderr.encoding=UTF-8', '-jar', ('"' + $jarPath + '"')) `
            -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
        $started += [pscustomobject]@{ Name = $service.Name; Port = $service.Port; PID = $process.Id }
        Write-Host "STARTED $($service.Name), PID $($process.Id), port $($service.Port)"
        Wait-AgentCard -Service $service -Process $process
    }
    Write-Host 'All selected applications are ready. The multi-agent application hosts three DeepAgents.'
    Write-Host 'Card readiness does not yet verify model calls; follow the README verification steps.'
} finally {
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
    $launchEnvironment.Clear()
    if ($null -ne $secret) { $secret.Dispose() }
    Write-Host "Logs: $runDirectory"
    if ($started.Count -gt 0) {
        $started | Format-Table -AutoSize | Out-Host
        Write-Host 'Started applications remain running, including when a later startup fails.'
    }
}
