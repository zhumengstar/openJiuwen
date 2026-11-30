# l1-moa-agent 启动脚本（Windows PowerShell）
# 用法:
#   .\start.ps1                 # 先构建再启动
#   .\start.ps1 -SkipBuild      # 跳过构建，直接启动已有 jar
#   .\start.ps1 -Port 18092 -SkipBuild
#
# 前置条件：L2 理财购买智能体已启动（默认按 http://127.0.0.1:18091 联调，
# 可用环境变量 L2_WEALTH_PURCHASE_URL 覆盖，见 assets/config/remote-agents.yml）。
#
# 模型信息脱敏：LLM_API_KEY / LLM_API_BASE / LLM_MODEL 必须由环境变量提供，
# 可写入 shell/.env.local.ps1（自行创建、勿提交版本库），脚本会自动加载。
param(
    [int]$Port = 18092,
    [switch]$SkipBuild
)
$ErrorActionPreference = "Stop"

$ScriptDir  = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectDir = Split-Path -Parent $ScriptDir
$Jar        = Join-Path $ProjectDir "target\l1-moa-agent-0.1.0.jar"

# ---------------- 可按需覆盖的配置 ----------------
$MavenHome     = if ($env:MAVEN_HOME) { $env:MAVEN_HOME } else { "D:\Program Files\apache-maven-3.9.14" }
$MavenSettings = if ($env:MAVEN_SETTINGS) { $env:MAVEN_SETTINGS } else { Join-Path $MavenHome "conf\settings.xml" }
$Mvn           = Join-Path $MavenHome "bin\mvn.cmd"

# 本地环境变量文件（可选，包含密钥，勿提交）
$EnvLocal = Join-Path $ScriptDir ".env.local.ps1"
if (Test-Path $EnvLocal) { . $EnvLocal }

if (-not $env:LLM_PROVIDER)   { $env:LLM_PROVIDER   = "__YOUR_LLM_PROVIDER__" }
if (-not $env:LLM_API_KEY)    { throw "请先设置环境变量 LLM_API_KEY（密钥不写入配置文件）" }
if (-not $env:LLM_API_BASE)   { throw "请先设置环境变量 LLM_API_BASE（模型网关地址）" }
if (-not $env:LLM_MODEL)      { throw "请先设置环境变量 LLM_MODEL（模型名称）" }
if (-not $env:LLM_SSL_VERIFY) { $env:LLM_SSL_VERIFY = "true" }
$env:MOA_AGENT_PORT = "$Port"

# ---------------- 构建 ----------------
if (-not $SkipBuild -or -not (Test-Path $Jar)) {
    if (-not (Test-Path $Mvn)) { throw "未找到 mvn: $Mvn，请设置 MAVEN_HOME" }
    Write-Host "[build] $Mvn -s $MavenSettings -f $ProjectDir\pom.xml clean package -DskipTests"
    & $Mvn -s $MavenSettings -f (Join-Path $ProjectDir "pom.xml") clean package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败" }
}

if (-not (Test-Path $Jar)) { throw "未找到可执行 jar: $Jar" }

# ---------------- 启动 ----------------
# 相对路径（assets/config）以工程根目录为基准
Set-Location $ProjectDir
Write-Host "[run] port=$Port agent=$($env:MOA_AGENT_ID) model=$($env:LLM_MODEL) l2=$($env:L2_WEALTH_PURCHASE_URL)"
& java -jar $Jar
