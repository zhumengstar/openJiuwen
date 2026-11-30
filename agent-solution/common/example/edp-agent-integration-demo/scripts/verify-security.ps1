# ============================================================
# 安全能力一键验证脚本（D1~D5）
#
# 用法（在 demo 根目录或任意目录执行均可）：
#   powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 -SkipBuild     # 已打包过时跳过 mvn
#   powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 -SkipCert      # 已生成过证书时跳过证书
#   powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 -KeepArtifacts # 完成后保留中间产物便于排查
#   powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 -HttpPort 18190 -HttpsPort 18443
#
# 说明：脚本会自动完成 打包 -> 生成证书 -> 依次启动/验证/停止 D1~D5。
#       每条检查实时打印 PASS/FAIL，启动失败会打印应用日志尾部，最后输出汇总；
#       完成后默认清理中间产物（tls/、logs/、target/vrf-*.log），保留 target/*.jar。
# 需要本机已具备：java、mvn、curl.exe、keytool.exe，并确保 Redis 可连（默认 localhost:6379）。
# ============================================================
param(
    [switch]$SkipBuild,
    [switch]$SkipCert,
    [switch]$KeepArtifacts,
    [ValidateRange(1, 65535)][int]$HttpPort = 8190,
    [ValidateRange(1, 65535)][int]$HttpsPort = 8443
)

$ErrorActionPreference = "Stop"

# 脚本所在目录为 scripts/，demo 根目录是其父目录
$demoDir = Split-Path $PSScriptRoot -Parent
Set-Location $demoDir

$curl = "curl.exe"
$jar  = "target/customer-agent-app-0.1.2.jar"
$java = $null

# 本地验证用的占位环境变量（满足框架的非空校验；LLM 后端指向 dummy，不会真正调用）
$env:EDP_AGENT_MODEL_BASE_URL   = "https://dummy.example.com/v1"
$env:EDP_AGENT_VERSATILE_A2A_URL = "http://127.0.0.1:9999"
$env:DEEPSEEK_API_KEY           = "dummy-key"

# ---------- 结果收集 ----------
$results = @()
function Add-Result([string]$Scenario, [string]$Check, [bool]$Pass, [string]$Detail) {
    $mark = if ($Pass) { "PASS" } else { "FAIL" }
    $script:results += [PSCustomObject]@{
        Scenario = $Scenario
        Check    = $Check
        Result   = $mark
        Detail   = $Detail
    }
    $color = if ($Pass) { "Green" } else { "Red" }
    Write-Host ("[{0}] {1,-4} {2,-44} {3}" -f $mark, $Scenario, $Check, $Detail) -ForegroundColor $color
}

# ---------- 前置检查 ----------
function Require-Cmd([string]$Name) {
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) {
        throw "缺少命令：$Name（请确认已安装并加入 PATH）"
    }
}

# ---------- 工具函数 ----------
function Wait-Port([int]$Port, [int]$TimeoutSec = 45) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

function Wait-PortFree([int]$Port, [int]$TimeoutSec = 10) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)) { return $true }
        Start-Sleep -Milliseconds 300
    }
    return $false
}

function Start-App([string]$Profile, [int]$Port, [string]$Tag) {
    if (-not (Wait-PortFree $Port 1)) {
        throw "端口 $Port 已被占用，无法可靠启动验证实例"
    }
    New-Item -ItemType Directory -Force target | Out-Null
    $javaArgs = @("-jar", $jar, "--server.port=$Port")
    if ($Profile) { $javaArgs += "--spring.profiles.active=$Profile" }
    $outLog = "target/vrf-$Tag.out.log"
    $errLog = "target/vrf-$Tag.err.log"
    Write-Host "  启动应用（profile='$Profile'，端口 $Port）..."
    $proc = Start-Process -FilePath $java -ArgumentList $javaArgs -WorkingDirectory $demoDir `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $outLog -RedirectStandardError $errLog
    if (-not (Wait-Port $Port)) {
        Write-Host "  应用启动超时" -ForegroundColor Red
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
        foreach ($f in @($outLog, $errLog)) {
            if (Test-Path $f) {
                Write-Host "  ----- $f（尾部）-----" -ForegroundColor Yellow
                Get-Content $f -Tail 40
            }
        }
        throw "应用启动超时（profile='$Profile'，端口 $Port）"
    }
    Write-Host "  应用已就绪（PID $($proc.Id)）"
    Start-Sleep -Seconds 1
    return $proc
}

function Stop-App($Proc) {
    if ($Proc -and -not $Proc.HasExited) {
        Stop-Process -Id $Proc.Id -Force -ErrorAction SilentlyContinue
        Wait-Process -Id $Proc.Id -Timeout 10 -ErrorAction SilentlyContinue
    }
}

# 返回 HTTP 状态码；失败/无状态码返回 -1
function Get-HttpCode {
    param(
        [Parameter(Mandatory = $true)][string]$Url,
        [string]$Method = "GET",
        [string]$Body = $null,
        [string[]]$Headers = @(),
        [string[]]$ExtraArgs = @()
    )
    $curlArgs = @("-s", "-o", "NUL", "-w", "%{http_code}")
    $curlArgs += $ExtraArgs
    if ($Method -eq "POST") { $curlArgs += @("-X", "POST") }
    foreach ($h in $Headers) { $curlArgs += @("-H", $h) }
    if ($null -ne $Body -and $Body -ne "") { $curlArgs += @("-d", $Body) }
    $curlArgs += $Url
    $raw = (& $curl @curlArgs 2>$null | Out-String).Trim()
    if ([string]::IsNullOrWhiteSpace($raw) -or $raw -eq "000") { return -1 }
    return [int]$raw
}

# 使用客户端证书访问指定 URL，并断言期望状态码。
function Test-MtlsStatus([string]$Url, [int]$ExpectedStatus, [string]$UserId = "") {
    $oldErrorActionPreference = $ErrorActionPreference
    try {
        # native stderr 由退出码统一判断，避免 JDK 警告被 PowerShell 当成终止错误。
        $ErrorActionPreference = "Continue"
        $mtlsOut = & $java (Join-Path $PSScriptRoot "MtlsClient.java") `
            "tls/client.p12" "demo-tls-pass" $Url $ExpectedStatus $UserId 2>&1
        $status = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $oldErrorActionPreference
    }
    $ok = ($status -eq 0)
    if (-not $ok) {
        $txt = ($mtlsOut | Out-String).Trim()
        if ($txt) { Write-Host "  MtlsClient 输出：$txt" -ForegroundColor Yellow }
    }
    return $ok
}

# ---------- 清理 ----------
function Cleanup-Artifacts {
    if ($KeepArtifacts) {
        Write-Host "`n[清理] 已跳过（-KeepArtifacts），保留中间产物便于排查。"
        return
    }
    Write-Host "`n[清理] 删除中间过程产物（tls/、logs/、target/vrf-*.log）..."
    foreach ($p in @("tls", "logs")) {
        if (Test-Path $p) { Remove-Item -Path $p -Recurse -Force -ErrorAction SilentlyContinue }
    }
    Get-ChildItem -Path target -Filter "vrf-*.log" -ErrorAction SilentlyContinue |
        Remove-Item -Force -ErrorAction SilentlyContinue
    Write-Host "[清理] 完成（保留 target/*.jar）。"
}

# ---------- 主流程 ----------
$exitCode = 0
try {
    Require-Cmd "java"
    Require-Cmd "mvn"
    Require-Cmd "curl.exe"
    Require-Cmd "keytool.exe"

    # keytool 需要 JAVA_HOME；未设置时从 keytool 路径自动推导
    if (-not $env:JAVA_HOME) {
        $kt = (Get-Command keytool.exe -ErrorAction Stop).Source
        $env:JAVA_HOME = Split-Path (Split-Path $kt -Parent) -Parent
        Write-Host "JAVA_HOME 未设置，自动推导为：$env:JAVA_HOME"
    }
    $java = Join-Path $env:JAVA_HOME "bin\java.exe"
    if (-not (Test-Path -LiteralPath $java)) {
        throw "JAVA_HOME 下找不到 Java：$java"
    }

    # ---------- 构建 & 证书 ----------
    if (-not $SkipBuild) {
        Write-Host "`n[构建] mvn package ..."
        & mvn package "-Dmaven.test.skip=true" -q
        if ($LASTEXITCODE -ne 0) { throw "mvn package 失败" }
    }
    if (-not (Test-Path $jar)) {
        throw "找不到 $jar，请先执行 mvn package"
    }

    if (-not $SkipCert) {
        Write-Host "`n[证书] 生成本地 TLS 物料 ..."
        & powershell -ExecutionPolicy Bypass -File "scripts\generate-tls-material.ps1"
        if ($LASTEXITCODE -ne 0) { throw "证书生成失败" }
    }
    if (-not (Test-Path "tls\server.p12") -or -not (Test-Path "tls\client.p12")) {
        throw "缺少 tls\server.p12 / tls\client.p12，请先运行 scripts\generate-tls-material.ps1"
    }

    # ---------- 场景验证 ----------
    Write-Host "`n========== 开始验证 D1~D5 =========="

    # D1 默认关闭
    Write-Host "`n===== D1 默认关闭（HTTP $HttpPort，无鉴权） =====" -ForegroundColor Cyan
    $d1 = Start-App $null $HttpPort "d1"
    try {
        $c = Get-HttpCode "http://127.0.0.1:$HttpPort/health"
        Add-Result "D1" "GET /health 默认无鉴权 200" ($c -eq 200) "HTTP $c"
        $c = Get-HttpCode "http://127.0.0.1:$HttpPort/.well-known/agent-card.json"
        Add-Result "D1" "GET agent-card 默认无鉴权 200" ($c -eq 200) "HTTP $c"
        $c = Get-HttpCode "http://127.0.0.1:$HttpPort/.well-known/agent-card.json" `
            -Headers @("X-User-ID: demo-user-1")
        Add-Result "D1" "GET agent-card 带身份头仍 200" ($c -eq 200) "HTTP $c"
    } finally {
        Stop-App $d1; $null = Wait-PortFree $HttpPort
    }

    # D2 总开关门控
    Write-Host "`n===== D2 总开关门控（security-authonly） =====" -ForegroundColor Cyan
    $d2 = Start-App "security-authonly" $HttpPort "d2"
    try {
        $c = Get-HttpCode "http://127.0.0.1:$HttpPort/.well-known/agent-card.json"
        Add-Result "D2" "仅开 auth 子开关，无头仍 200（总开关门控）" ($c -eq 200) "HTTP $c"
    } finally {
        Stop-App $d2; $null = Wait-PortFree $HttpPort
    }

    # D3 打开鉴权
    Write-Host "`n===== D3 打开鉴权（security-auth） =====" -ForegroundColor Cyan
    $d3 = Start-App "security-auth" $HttpPort "d3"
    try {
        $c = Get-HttpCode "http://127.0.0.1:$HttpPort/.well-known/agent-card.json"
        Add-Result "D3" "agent-card 无 X-User-ID -> 403" ($c -eq 403) "HTTP $c"
        $c = Get-HttpCode "http://127.0.0.1:$HttpPort/.well-known/agent-card.json" `
            -Headers @("X-User-ID: demo-user-1")
        Add-Result "D3" "带 X-User-ID -> 200" ($c -eq 200) "HTTP $c"
    } finally {
        Stop-App $d3; $null = Wait-PortFree $HttpPort
    }

    # D4 打开 TLS（单向）
    Write-Host "`n===== D4 打开 TLS（security-tls） =====" -ForegroundColor Cyan
    $d4 = Start-App "security-tls" $HttpsPort "d4"
    try {
        $c = Get-HttpCode "https://127.0.0.1:$HttpsPort/health" -ExtraArgs @("-k")
        Add-Result "D4" "HTTPS /health 200（TLS 生效）" ($c -eq 200) "HTTP $c"
        $c = Get-HttpCode "http://127.0.0.1:$HttpsPort/health"
        Add-Result "D4" "明文 HTTP $HttpsPort 不再可用" ($c -ne 200) "HTTP $c"
    } finally {
        Stop-App $d4; $null = Wait-PortFree $HttpsPort
    }

    # D5 mTLS + auth
    Write-Host "`n===== D5 mTLS + auth（security-mtls） =====" -ForegroundColor Cyan
    $d5 = Start-App "security-mtls" $HttpsPort "d5"
    try {
        $c = Get-HttpCode "https://127.0.0.1:$HttpsPort/health" -ExtraArgs @("-k")
        Add-Result "D5" "无客户端证书 -> 握手失败" ($c -lt 0) "HTTP $c"
        $url = "https://127.0.0.1:$HttpsPort/.well-known/agent-card.json"
        $ok = Test-MtlsStatus $url 403
        Add-Result "D5" "带客户端证书、无身份头 -> 403" $ok "MtlsClient"
        $ok = Test-MtlsStatus $url 200 "demo-user-1"
        Add-Result "D5" "带客户端证书和 X-User-ID -> 200" $ok "MtlsClient"
    } finally {
        Stop-App $d5; $null = Wait-PortFree $HttpsPort
    }

    # ---------- 汇总 ----------
    Write-Host "`n========== 验证结果汇总 =========="
    $results | Format-Table -AutoSize

    $total  = @($results).Count
    $failed = @($results | Where-Object { $_.Result -eq "FAIL" }).Count
    $passed = $total - $failed
    Write-Host "合计 $total 项：通过 $passed，失败 $failed。"
    if ($failed -gt 0) {
        Write-Host "验证未全部通过。" -ForegroundColor Red
        $exitCode = 1
    } else {
        Write-Host "D1~D5 全部验证通过。" -ForegroundColor Green
    }
}
finally {
    Cleanup-Artifacts
}

exit $exitCode
