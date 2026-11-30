# =============================================================================
# deploy-compose.ps1 —— FRC 容器化部署（交付包自建镜像形态）· Windows 版
#
# 适用：Windows 10/11 + Docker Desktop（含 compose v2 插件）。客户侧无需
#       JDK、Maven、Node——交付包内含构建产物（仓内 tools/deploy/delivery/ 为
#       模板，产物由 build-delivery-package.sh 组装注入），本机 docker compose
#       build 即成镜像，不依赖任何私有镜像仓。与 Linux 版 deploy-compose.sh 七步对齐：
#   1) 前置检查（docker / compose v2 / 端口与磁盘）
#   2) 准备工作目录，从交付包拷入编排、构建上下文与配置
#   3) 校验 .env 必填项（缺项直接拒绝，不允许静默回落代码内默认密钥）
#   4) docker compose build 构建业务镜像 → compose up
#   5) 等 mysql healthy + lead 健康检查
#   6) 灌入种子 SQL（技能包元数据 + 种子账号，幂等）
#   7) 端到端验收探针
#
# 用法（PowerShell）：
#   .\deploy-compose.ps1 -DryRun              # 先干跑：只做前置检查与配置校验
#   .\deploy-compose.ps1                      # 构建镜像 + 正式部署（默认 C:\frc-delivery）
#   .\deploy-compose.ps1 -WorkDir D:\frc      # 自定义工作目录
#
# Windows 专属注意（两道闸，勿绕过）：
#   · 灌 SQL 不走 PowerShell 管道——PS 会按系统代码页重编码，中文必乱码且不可逆；
#     一律借 cmd /c 的 < 重定向保原始字节。因此要求工作目录等路径不含空格、
#     TEST_DB_PASSWORD 不含 cmd 元字符（& | < > ^ % " 及空白，建议纯字母数字），
#     不满足时脚本直接拒绝。
#   · 探活一律显式 curl.exe（PowerShell 的 curl 是 Invoke-WebRequest 别名）。
#
# 幂等：重复执行安全。compose up -d 只重建有变化的容器；种子 SQL 为
#       INSERT IGNORE / ON DUPLICATE KEY，重复灌入不会产生重复行。
# =============================================================================
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$WorkDir = 'C:\frc-delivery',
    [string]$DeliverySrc = '',
    [string]$EnvFile = '',
    [int]$LeadPort = 0,   # 0 ⇒ 从 .env 的 LEAD_PORT 解析，最后回落 8080
    [switch]$DryRun
)

# 控制台按 UTF-8 解码容器日志（GBK 控制台直接解码中文会花）
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding $false } catch { }

# ── 可覆盖参数默认值（脚本内不硬编码任何环境地址）────────────────────────
if (-not $DeliverySrc) {
    # tools/deploy 上两级 = smart-research，交付包在其 tools/deploy/delivery
    $DeliverySrc = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\tools\deploy\delivery'))
}
if (-not $EnvFile) { $EnvFile = Join-Path $WorkDir '.env' }
# 端口真值链：-LeadPort 参数 > .env 的 LEAD_PORT > 8080。compose 的宿主端口映射读 .env，
# 健康检查/验收必须用同一个值，否则 .env 改端口后永远探 8080。
if ($LeadPort -eq 0) {
    $LeadPort = 8080
    if (Test-Path $EnvFile) {
        $m = Select-String -Path $EnvFile -Pattern '^\s*LEAD_PORT=(.*)$' | Select-Object -Last 1
        if ($m) {
            $v = $m.Matches[0].Groups[1].Value.Trim().Trim('"').Trim("'")
            if ($v -match '^\d+$') { $LeadPort = [int]$v }
        }
    }
}
$ComposeFile = Join-Path $WorkDir 'docker-compose.yml'
$LogFile = Join-Path $WorkDir 'deploy.log'
$script:DbPassword = ''    # 由 Step-ValidateEnv 从 .env 读出，灌种子用

# ── 日志 ──────────────────────────────────────────────────────────────────
function Write-Log([string]$Message) {
    $line = '[{0}] {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Message
    Write-Host $line
    try { Add-Content -Path $LogFile -Value $line -Encoding UTF8 } catch { }
}
function Die([string]$Message) { Write-Log "ERROR: $Message"; exit 1 }
function Warn([string]$Message) { Write-Log "WARN: $Message" }

# ── 1. 前置检查 ───────────────────────────────────────────────────────────
function Step-Preflight {
    Write-Log '>>> 前置检查'
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        Die 'Docker 未安装（需 Docker Desktop，含 docker compose v2 插件）'
    }
    $null = docker compose version 2>&1
    if ($LASTEXITCODE -ne 0) {
        Die "docker compose v2 插件不可用（注意是 'docker compose' 带空格，不是 'docker-compose'）"
    }
    Write-Log "docker: $(docker --version)"
    $cv = (docker compose version --short 2>$null | Out-String).Trim()
    if (-not $cv) { $cv = 'unknown' }
    Write-Log "compose: $cv"

    # Docker Desktop 是否在运行（CLI 在而 daemon 未起是 Windows 最常见首败）
    docker info *> $null
    if ($LASTEXITCODE -ne 0) {
        Die 'docker daemon 未运行——请先启动 Docker Desktop，待其就绪后重试'
    }

    if (-not (Get-Command curl.exe -ErrorAction SilentlyContinue)) {
        Die 'curl.exe 不可用（Windows 10 1803+ 自带）；健康检查与验收依赖它'
    }

    # 端口占用检查：lead 唯一对外入口
    if (Get-NetTCPConnection -LocalPort $LeadPort -State Listen -ErrorAction SilentlyContinue) {
        Warn "端口 $LeadPort 已被占用，compose up 会失败；请先释放或改端口映射"
    }

    # 磁盘空间检查
    $drive = Get-PSDrive -Name $WorkDir.Substring(0, 1) -ErrorAction SilentlyContinue
    if ($drive -and $drive.Free -lt 20GB) {
        Warn ('工作目录所在盘可用空间 <20G（当前 {0:N1}G），建议留足镜像与数据卷空间' -f ($drive.Free / 1GB))
    }

    # cmd /c < 重定向灌 SQL 的前提：路径不含空格（见文件头说明）
    foreach ($p in @($WorkDir, $EnvFile, $DeliverySrc)) {
        if ($p -match '\s') {
            Die "路径含空格（$p）——灌 SQL 的 cmd 重定向会解析失败；请改用无空格路径（如 C:\frc-delivery）"
        }
    }
}

# ── 2. 准备工作目录 ───────────────────────────────────────────────────────
function Step-Prepare {
    Write-Log ">>> 准备工作目录 $WorkDir"
    if (-not (Test-Path (Join-Path $DeliverySrc 'docker-compose.yml'))) {
        Die "交付包不存在: $DeliverySrc（用 -DeliverySrc 指定）"
    }
    if (-not (Test-Path $WorkDir)) { New-Item -ItemType Directory -Path $WorkDir -Force | Out-Null }

    # 完整性闸放在任何清空/拷贝之前：交付包残缺时直接中止，不能先把可用的工作目录清掉再 Die
    if (-not (Test-Path (Join-Path $DeliverySrc 'images\lead-agent\app.jar'))) {
        Die '交付包不完整：缺构建产物 images/lead-agent/app.jar（在能构建的机器上先跑 tools/deploy/build-delivery-package.sh 组装，再整体拷到目标机）'
    }

    # 编排 + 表结构（文件直拷）
    foreach ($f in 'docker-compose.yml', 'schema.sql') {
        Copy-Item -Path (Join-Path $DeliverySrc $f) -Destination $WorkDir -Force
    }
    # 构建上下文 + 外置配置 + 种子
    # images / seed 必须先清空再拷：只合并不清理时，上一版交付包里有、这一版已删除的
    # 旧 jar / 旧技能包 zip 会一直留在工作目录，被重复 build 进镜像、重复灌进 MinIO。
    # config 保持「合并 + 覆盖同名」，不整体清空——外置配置是环境真值，客户会就地改。
    foreach ($d in 'images', 'config', 'seed') {
        $dest = Join-Path $WorkDir $d
        if (Test-Path $dest) {
            if ($d -eq 'config') { }
            else { Remove-Item -Path $dest -Recurse -Force }
        }
        if (-not (Test-Path $dest)) { New-Item -ItemType Directory -Path $dest -Force | Out-Null }
        Copy-Item -Path (Join-Path $DeliverySrc "$d\*") -Destination $dest -Recurse -Force
    }
    if (-not (Test-Path $EnvFile)) {
        Copy-Item -Path (Join-Path $DeliverySrc '.env.example') -Destination $EnvFile -Force
    }
    Write-Log '已就位：docker-compose.yml / images/ / schema.sql / config/ / seed/ / .env'
}

# ── 3. 校验 .env ──────────────────────────────────────────────────────────
# 必填项缺一即拒（compose 内已设 :? 闸，此处提前给出人话提示）
function Read-EnvFile([string]$Path) {
    # 记事本等编辑器易把 .env 存成 CRLF：值尾粘 \r 会破坏 compose --env-file 解析，就地规范为 LF。
    # ⚠ 只能按「字节」把 0D 0A 折成 0A，不能 ReadAllText（按 UTF-8 解码）再写回：
    #    .env 若被客户存成 GBK/ANSI，UTF-8 解码会把中文注释解成 U+FFFD，写回即**不可逆损坏**。
    $full = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path)
    $bytes = [IO.File]::ReadAllBytes($full)
    if ($bytes.Length -gt 1 -and ($bytes -contains 13)) {
        $out = New-Object 'System.Collections.Generic.List[byte]'
        for ($i = 0; $i -lt $bytes.Length; $i++) {
            if ($bytes[$i] -eq 13 -and ($i + 1) -lt $bytes.Length -and $bytes[$i + 1] -eq 10) { continue }
            $out.Add($bytes[$i])
        }
        if ($out.Count -lt $bytes.Length) {
            [IO.File]::WriteAllBytes($full, $out.ToArray())
            Warn '.env 含 CRLF 换行，已就地规范为 LF（字节级替换，文件编码未变）'
        }
    }
    $map = @{}
    foreach ($line in (Get-Content -Path $Path -Encoding UTF8)) {
        $t = $line.Trim()
        if ($t.Length -eq 0 -or $t.StartsWith('#')) { continue }
        $idx = $t.IndexOf('=')
        if ($idx -lt 1) { continue }
        $k = $t.Substring(0, $idx).Trim()
        $v = $t.Substring($idx + 1).Trim()
        if ($v.Length -ge 2 -and (($v[0] -eq '"' -and $v[-1] -eq '"') -or ($v[0] -eq "'" -and $v[-1] -eq "'"))) {
            $v = $v.Substring(1, $v.Length - 2)
        }
        $map[$k] = $v
    }
    return $map
}

function Step-ValidateEnv {
    Write-Log ">>> 校验 $EnvFile"
    if (-not (Test-Path $EnvFile)) { Die ".env 不存在：$EnvFile" }
    $envMap = Read-EnvFile $EnvFile

    # 密码含 cmd 元字符会让灌 SQL 的 cmd /c 解析出错，提前拦（建议纯字母数字）
    $dbpw = [string]$envMap['TEST_DB_PASSWORD']
    if ($dbpw -match '[\s&|<>^%"]') {
        Die 'TEST_DB_PASSWORD 含 cmd 元字符（空白 & | < > ^ % "）——Windows 版灌 SQL 走 cmd 重定向，请换纯字母数字密码'
    }

    $missing = @()
    # 模型三项（API_KEY / API_BASE / MODEL_NAME）全在闸内：占位放行会出现
    # 「部署报成功、模型不可用且无告警」的假绿（2026-10-30 金融仓冒烟实测 B1）。
    foreach ($k in 'TEST_DB_PASSWORD', 'TEST_MINIO_USER', 'TEST_MINIO_PASSWORD',
                   'API_KEY', 'API_BASE', 'MODEL_NAME',
                   'CRYPTO_AES_KEY', 'JWT_SECRET', 'REGISTRY_SERVICE_TOKEN') {
        $v = ''
        if ($envMap.ContainsKey($k)) { $v = [string]$envMap[$k] }
        # 空值、模板占位（含「填」字）或 __YOUR_* 历史占位都算未填
        if ([string]::IsNullOrWhiteSpace($v) -or $v.Contains('填') -or $v.Contains('__YOUR_')) { $missing += $k }
    }
    if ($missing.Count -gt 0) {
        Die ('以下必填项未配置：' + ($missing -join ' '))
    }

    # JWT_SECRET 长度闸（HMAC-SHA256 要求 ≥32 字节）
    $jwts = [string]$envMap['JWT_SECRET']
    if ($jwts.Length -lt 32) {
        Die "JWT_SECRET 长度 $($jwts.Length) < 32 字节，请更换为足够长的随机串"
    }

    # 默认值告警（不阻断，但要看见）
    if ([string]$envMap['JWT_DEFAULT_PASSWORD'] -like '*Admin@123*') {
        Warn 'JWT_DEFAULT_PASSWORD 使用了示例值，生产环境请更换并在首登后立即改密'
    }
    # 检索源未配置不阻断——联网检索降级，写作不断链
    $pb = [string]$envMap['PETAL_SEARCH_BASE_URL']
    $pk = [string]$envMap['PETAL_SEARCH_API_KEY']
    if (([string]::IsNullOrWhiteSpace($pb) -or $pb.Contains('填')) -and
        ([string]::IsNullOrWhiteSpace($pk) -or $pk.Contains('填'))) {
        Warn '检索源未配置（PETAL_SEARCH_BASE_URL / PETAL_SEARCH_API_KEY 为空或占位）——报告联网检索将降级；如需带来源的报告，请在 .env 填写后重启 fin-mcp-server'
    }
    $script:DbPassword = $dbpw
    Write-Log "必填项齐全（JWT_SECRET $($jwts.Length) 字节）"
}

# ── 4. 构建业务镜像并拉起 ─────────────────────────────────────────────────
function Invoke-Compose {
    # 统一编排入口：-f / --env-file 用绝对路径，免受当前目录影响
    & docker compose -f $ComposeFile --env-file $EnvFile @args
}

function Step-BuildAndUp {
    Write-Log '>>> 构建业务镜像并启动（交付包内含构建产物，无需 JDK / Maven / Node）'
    Invoke-Compose build
    if ($LASTEXITCODE -ne 0) { Die '镜像构建失败，检查 images/ 下构建产物是否完整' }
    Invoke-Compose up -d
    if ($LASTEXITCODE -ne 0) { Die 'compose up 失败，查上方输出' }
    Write-Log 'compose 已拉起（core 档：mysql / redis / minio / lead-agent / fin-mcp-server）'
}

# ── 5. 健康检查 ───────────────────────────────────────────────────────────
function Step-WaitHealthy {
    Write-Log '>>> 等待服务就绪（mysql 首启含 schema 初始化，约 1~2 分钟）'
    $i = 0
    for (; $i -lt 60; $i++) {
        $null = Invoke-Compose exec -T mysql mysqladmin ping -h localhost --silent 2>$null
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 5
    }
    if ($i -ge 60) { Die 'mysql 未在 300s 内就绪，查 docker compose logs mysql' }
    Write-Log 'mysql 已就绪'

    for ($i = 0; $i -lt 60; $i++) {
        & curl.exe -sf -o NUL "http://localhost:$LeadPort/"
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 5
    }
    if ($i -ge 60) { Die "lead-agent 未在 300s 内响应，查 docker compose logs lead-agent" }
    Write-Log "lead-agent 已就绪（http://localhost:$LeadPort/）"
}

# ── 6. 灌种子 ─────────────────────────────────────────────────────────────
function Invoke-MysqlFile([string]$SqlFile) {
    # ⚠ 灌 SQL 不走 PowerShell 管道（会按系统代码页重编码，中文必乱码不可逆），
    #    借 cmd /c 的 < 重定向保原始字节；路径无空格已在 preflight 拦截。
    $cmd = 'docker compose -f {0} --env-file {1} exec -T mysql mysql -uroot -p{2} --default-character-set=utf8mb4 fin_framework < {3}' -f $ComposeFile, $EnvFile, $script:DbPassword, $SqlFile
    cmd /c $cmd
}

function Get-SkillCount {
    # 返回 skill 行数；表不存在 / 查询失败返回 -1
    $out = Invoke-Compose exec -T mysql mysql -uroot ("-p" + $script:DbPassword) fin_framework -N -B -e 'SELECT COUNT(*) FROM skill' 2>$null
    if ($LASTEXITCODE -ne 0) { return -1 }
    $s = "$out".Trim()
    if ($s -eq '' -or $s -notmatch '^\d+$') { return -1 }
    return [int]$s
}

function Step-Seed {
    Write-Log '>>> 灌入种子数据（技能包元数据 + 种子账号）'

    # ① skill 表元数据
    $cnt = Get-SkillCount
    if ($cnt -lt 0) {
        Warn 'skill 表尚不存在（等 lead 启动后 JPA 自动建表），本轮跳过元数据灌入'
    } else {
        # INSERT IGNORE 幂等，无条件执行——不能按「表非空则跳过」：
        # lead 启动即插 1 条内置行，会把全新部署误判为已灌
        # ⚠ 必须带 --default-character-set=utf8mb4，否则中文存为乱码（不可逆）
        Invoke-MysqlFile (Join-Path $WorkDir 'seed\skills\skill-rows.sql')
        if ($LASTEXITCODE -ne 0) { Die 'skill 元数据灌入失败' }
        Write-Log "skill 元数据已灌入（幂等，当前 $(Get-SkillCount) 行）"
    }

    # ② 种子账号（幂等，ON DUPLICATE KEY 会把密码重置回预置值——首登后立即改密）
    Invoke-MysqlFile (Join-Path $WorkDir 'seed\user-rows.sql')
    if ($LASTEXITCODE -ne 0) { Die '种子账号灌入失败' }
    Write-Log '种子账号已就绪（初始密码为 user-rows.sql 预置值，见 delivery/INIT.md §5；首登后立即改密）'

    # ③ 技能包 zip → MinIO skills 桶（由 skill-seed 一次性容器自动完成，此处只验结果）
    $n = (Invoke-Compose logs skill-seed | Select-String '已就绪').Count
    if ($n -gt 0) { Write-Log '技能包已灌入 MinIO skills 桶' }
    else { Warn 'skill-seed 未见完成日志，查 docker compose logs skill-seed' }
}

# ── 7. 验收 ───────────────────────────────────────────────────────────────
function Step-Verify {
    Write-Log '>>> 验收探针'
    $ok = 0

    & curl.exe -sf -o NUL "http://localhost:$LeadPort/"
    if ($LASTEXITCODE -eq 0) { Write-Log '✓ 管理面 200'; $ok++ } else { Warn '✗ 管理面不可达' }

    & curl.exe -sf -o NUL "http://localhost:$LeadPort/user/"
    if ($LASTEXITCODE -eq 0) { Write-Log '✓ 用户面 200'; $ok++ } else { Warn '✗ 用户面不可达' }

    $n = Get-SkillCount
    if ($n -gt 0) { Write-Log "✓ 技能资产 $n 条"; $ok++ } else { Warn '✗ 技能资产为空' }

    # 登录冒烟（页面 200 ≠ 能用，2026-10-30 金融仓冒烟实测 B2）：种子账号预置密码见
    # delivery/INIT.md §5。首登改密后本探针转 WARN 属预期，不算部署失败（warn 不阻断）。
    $loginBody = '{"username":"admin","password":"Admin@123"}'
    $loginCode = (& curl.exe -s -o NUL -w '%{http_code}' --max-time 10 -X POST "http://localhost:$LeadPort/api/user/login" -H 'Content-Type: application/json' -d $loginBody 2>$null)
    if ("$loginCode" -eq '200') { Write-Log '✓ 种子账号登录冒烟 200'; $ok++ }
    else { Warn "✗ 登录冒烟 HTTP $loginCode（种子账号已改密属预期；未改密则查 docker compose logs lead-agent）" }

    Write-Log "验收 $ok/4 项通过。完整验收（跑一次真报告 / 导出 / 评分）见 deployment-guide.html 第五节"
    Warn '验收探针不含写作链路：模型三项已过必填闸，连通性仍须按 INIT.md §5 跑一次真报告确认'
}

# ── main ──────────────────────────────────────────────────────────────────
if (-not (Test-Path $WorkDir)) { New-Item -ItemType Directory -Path $WorkDir -Force | Out-Null }
Write-Log '========== FRC 容器化部署开始（Windows）=========='
Step-Preflight
Step-Prepare
Step-ValidateEnv
if ($DryRun) {
    Write-Log '========== dry-run 结束（未启动任何容器）=========='
    exit 0
}
Step-BuildAndUp
Step-WaitHealthy
Step-Seed
Step-Verify
Write-Log '========== 部署完成 =========='
Write-Log "管理面 http://localhost:$LeadPort/   用户面 http://localhost:$LeadPort/user/"
