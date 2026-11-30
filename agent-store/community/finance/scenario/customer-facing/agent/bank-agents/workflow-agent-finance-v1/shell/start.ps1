# workflow-agent-finance-v1 启动脚本（Windows PowerShell）
# 用法:
#   .\start.ps1                         # 先构建再启动
#   .\start.ps1 -SkipBuild              # 跳过构建，直接启动已有 jar
#   .\start.ps1 -Port 18205 -SkipBuild
param(
    [int]$Port = 18205,
    [switch]$SkipBuild
)
$ErrorActionPreference = "Stop"

$ScriptDir  = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectDir = Split-Path -Parent $ScriptDir
$AgentDir   = Split-Path -Parent $ProjectDir
$Jar        = Join-Path $ProjectDir "target\intent-bank-workflow-agent-runtime-0.1.1.jar"

# ---------------- 可按需覆盖的配置 ----------------
if (-not $env:MAVEN_HOME) { throw "请先设置环境变量 MAVEN_HOME（Maven 安装目录）" }
$MavenHome     = $env:MAVEN_HOME
$MavenSettings = if ($env:MAVEN_SETTINGS) { $env:MAVEN_SETTINGS } else { Join-Path $MavenHome "conf\settings.xml" }
$Mvn           = Join-Path $MavenHome "bin\mvn.cmd"

if (-not $env:LLM_PROVIDER)   { $env:LLM_PROVIDER   = "__YOUR_LLM_PROVIDER__" }
if (-not $env:LLM_API_KEY)    { throw "请先设置环境变量 LLM_API_KEY（API Key 已脱敏，不再硬编码）" }
if (-not $env:LLM_API_BASE)   { $env:LLM_API_BASE   = "__YOUR_BASE_URL__" }
if (-not $env:LLM_MODEL)      { $env:LLM_MODEL      = "__YOUR_MODEL_ID__" }
if (-not $env:LLM_SSL_VERIFY) { $env:LLM_SSL_VERIFY = "true" }
$env:WORKFLOW_AGENT_PORT = "$Port"

# ---------------- 构建 ----------------
if (-not $SkipBuild -or -not (Test-Path $Jar)) {
    if (-not (Test-Path $Mvn)) { throw "未找到 mvn: $Mvn，请设置 MAVEN_HOME" }
    Write-Host "[build] $Mvn -f $AgentDir\pom.xml clean package -DskipTests"
    & $Mvn -s $MavenSettings -f (Join-Path $AgentDir "pom.xml") clean package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败" }
}

if (-not (Test-Path $Jar)) { throw "未找到可执行 jar: $Jar" }

# ---------------- 启动 ----------------
Write-Host "[run] port=$Port model=$($env:LLM_MODEL) api-base=$($env:LLM_API_BASE)"
Set-Location $ProjectDir
& java -jar $Jar
