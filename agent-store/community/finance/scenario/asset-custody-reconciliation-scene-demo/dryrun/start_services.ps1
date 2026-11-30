# 通过 Windows 任务计划程序后台启动 aas-system 与 webmail 服务
# Python 解释器：优先取环境变量 PYTHON_EXE，未设置时使用本机默认路径
$Python = if ($env:PYTHON_EXE) { $env:PYTHON_EXE } else { "C:\Python314\python.exe" }
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$AasDir = Join-Path $ScriptDir "aas-system"
$WebmailDir = Join-Path $ScriptDir "webmail"
$LogDir = Join-Path $ScriptDir "logs"
New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

# 杀掉残留旧进程
$oldProcs = Get-CimInstance Win32_Process -Filter "Name='python.exe' OR Name='pythonw.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -match 'app\.py' -and ($_.CommandLine -match 'aas-system' -or $_.CommandLine -match 'webmail') }
foreach ($p in $oldProcs) {
    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
}
# 删除旧任务
Unregister-ScheduledTask -TaskName "AASSystemService" -Confirm:$false -ErrorAction SilentlyContinue
Unregister-ScheduledTask -TaskName "WebmailService" -Confirm:$false -ErrorAction SilentlyContinue
Start-Sleep -Seconds 1

# 清空日志
if (Test-Path $LogDir) { Remove-Item "$LogDir\*" -Force -ErrorAction SilentlyContinue }

# 创建 AAS-System 任务
$aasAction = New-ScheduledTaskAction -Execute $Python -Argument "app.py" -WorkingDirectory $AasDir
$aasSettings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Hours 0)
Register-ScheduledTask -TaskName "AASSystemService" -Action $aasAction -Settings $aasSettings -RunLevel Highest -Force | Out-Null
Start-ScheduledTask -TaskName "AASSystemService"
Write-Host "AAS-System started via Task Scheduler on http://localhost:8000"

# 创建 Webmail 任务
$webmailAction = New-ScheduledTaskAction -Execute $Python -Argument "app.py" -WorkingDirectory $WebmailDir
Register-ScheduledTask -TaskName "WebmailService" -Action $webmailAction -Settings $aasSettings -RunLevel Highest -Force | Out-Null
Start-ScheduledTask -TaskName "WebmailService"
Write-Host "Webmail started via Task Scheduler on http://localhost:18081"

Start-Sleep -Seconds 5

# 验证
foreach ($port in @(8000, 18081)) {
    try {
        $tcp = New-Object System.Net.Sockets.TcpClient
        $tcp.Connect("localhost", $port)
        $tcp.Close()
        Write-Host ("Port {0}: ALIVE" -f $port) -ForegroundColor Green
    } catch {
        Write-Host ("Port {0}: DEAD" -f $port) -ForegroundColor Red
    }
}

# 显示进程信息 - 父进程应该是 svchost.exe
Write-Host ""
Write-Host "=== Process info ===" -ForegroundColor Cyan
$pyProcs = Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe'" -ErrorAction SilentlyContinue
foreach ($p in $pyProcs) {
    $parent = Get-CimInstance Win32_Process -Filter "ProcessId=$($p.ParentProcessId)" -ErrorAction SilentlyContinue
    $parentName = if ($parent) { $parent.Name } else { 'GONE' }
    Write-Host "  PID=$($p.ProcessId) Name=$($p.Name) Parent=$($p.ParentProcessId)($parentName)"
    Write-Host "    CMD=$($p.CommandLine)"
}
