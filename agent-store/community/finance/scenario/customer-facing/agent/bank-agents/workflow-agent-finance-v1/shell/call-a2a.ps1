# 调用 workflow-agent-finance-v1 的 A2A 接口（SSE 流式），依次验证 转账/理财/余额 三个场景。
# 用法:
#   .\call-a2a.ps1
#   .\call-a2a.ps1 -BaseUrl http://127.0.0.1:18205
param(
    [string]$BaseUrl = "http://127.0.0.1:18205"
)
$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [Text.Encoding]::UTF8

function Send-A2aMessage([string]$ContextId, [string]$TaskId, [string]$Message) {
    $requestMessage = [ordered]@{
        role      = "ROLE_USER"
        contextId = $ContextId
        parts     = @(@{ text = $Message })
    }
    if ($TaskId) { $requestMessage.taskId = $TaskId }
    $request = [ordered]@{
        jsonrpc = "2.0"
        id      = [guid]::NewGuid().ToString()
        method  = "SendStreamingMessage"
        params  = @{ message = $requestMessage }
    }
    $tmp = New-TemporaryFile
    [IO.File]::WriteAllText($tmp, ($request | ConvertTo-Json -Depth 20), (New-Object Text.UTF8Encoding($false)))
    $raw = & curl.exe -s -N -X POST "$BaseUrl/a2a/" -H "Content-Type: application/json" -H "Accept: text/event-stream" --data-binary "@$tmp"
    Remove-Item $tmp -Force -ErrorAction SilentlyContinue
    $events = @()
    foreach ($line in $raw) {
        $t = $line.Trim()
        if ($t.StartsWith("data:")) { $events += ($t.Substring(5).Trim() | ConvertFrom-Json) }
    }
    if ($events.Count -eq 0) { throw "SSE 响应中没有 JSON-RPC data 事件" }
    return [pscustomobject]@{ Events = $events }
}

function Get-Updates($Response) {
    return @($Response.Events | ForEach-Object {
        if ($_.result.statusUpdate) { $_.result.statusUpdate }
        elseif ($_.result.artifactUpdate) { $_.result.artifactUpdate }
    })
}

function Get-LastState($Response) {
    $states = @(Get-Updates $Response | ForEach-Object { if ($_.status.state) { $_.status.state } })
    if ($states.Count -gt 0) { return $states[-1] } else { return "" }
}

function Get-TaskId($Response) {
    $ids = @(Get-Updates $Response | ForEach-Object { if ($_.taskId) { [string]$_.taskId } } | Select-Object -Unique)
    if ($ids.Count -ge 1) { return $ids[0] } else { return $null }
}

function Get-Text($Response) {
    $text = ""
    foreach ($u in (Get-Updates $Response)) {
        if ($u.status.message.parts) { foreach ($p in $u.status.message.parts) { if ($p.text) { $text += $p.text } } }
        if ($u.artifact.parts) { foreach ($p in $u.artifact.parts) { if ($p.text) { $text += $p.text } } }
    }
    return $text
}

function Assert-State($Response, [string]$Expected, [string]$Label) {
    foreach ($event in $Response.Events) {
        if ($event.error) { throw "$Label JSON-RPC 错误: " + ($event.error | ConvertTo-Json -Depth 20 -Compress) }
    }
    $state = Get-LastState $Response
    if ($state -ne $Expected) { throw "$Label 状态为 '$state'，期望 '$Expected'，文本: " + (Get-Text $Response) }
}

function Invoke-Scenario([string]$Label, [string]$First, [string]$Answer) {
    $ctx = "wf-$Label-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
    Write-Host "=== 场景: $Label ==="
    $resp = Send-A2aMessage $ctx "" $First
    Assert-State $resp "TASK_STATE_INPUT_REQUIRED" "$Label-提问"
    Write-Host "  提问: $(Get-Text $resp)"
    $taskId = Get-TaskId $resp
    $resp = Send-A2aMessage $ctx $taskId $Answer
    Assert-State $resp "TASK_STATE_COMPLETED" "$Label-完成"
    Write-Host "  完成: $(Get-Text $resp)"
    Write-Host "  PASS"
}

Write-Host "A2A endpoint: $BaseUrl/a2a/"
Invoke-Scenario "transfer" "给客户1转账"   "100元"
Invoke-Scenario "invest"   "我想买理财产品" "理财产品1"
Invoke-Scenario "balance"  "帮我查一下余额" "账号1"

Write-Host ""
Write-Host "ALL PASS: 转账 / 理财 / 余额 三个场景全部调通"
