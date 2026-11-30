#!/usr/bin/env bash
# =============================================================================
# deploy.sh —— FRC 源码构建部署（研发 / 内网自建形态）
#
# 适用：能从源码构建的环境（需 JDK 17 + Maven + Docker）。
#       从源码构建 lead jar 与三端前端，部署到本机部署目录并重启 lead。
#
# 与 deploy-compose.sh 的分工：
#   deploy-compose.sh = 拉现成镜像、compose 拉起（客户交付，无需构建）
#   deploy.sh         = 从源码构建、裸进程部署（研发自建，可控可调试）
#
# 关键设计：
#   · lead 重启是唯一有「不可用窗口」的动作 → 三层保护：
#       构建成功校验（fat jar 体积闸）→ 覆盖前备份 → 启动后健康检查 + 自动回滚
#   · 前端静态资源由 Spring 实时读盘（file:${STATIC_DIR}），覆盖即生效，不重启
#   · 外置配置 mvp-config.yaml / edd-bank-mapping.yaml 只在缺失时用模板补齐，不覆盖环境真值
#   · admin 与 user 部署路径不同（static/ 根 vs static/user/），
#     admin 同步必须 --exclude='/user'，否则 --delete 会删掉 user 子目录
#
# 定位：应用层热部署工具（构建 lead jar 与前端 → 同步 static → 同步 /app/seed →
#   补外置配置 → 部署 jar + 重启 + 健康检查回滚）。「从零部署」的完整链路另含：
#   基础设施（tools/deploy/data-plane/docker-compose.yml）、fin-mcp-server 容器
#   （--with-mcp / start-fin-mcp.sh）、种子灌库（--with-seed）——见 deployment-guide.html 3.2。
#
# 用法：
#   ./deploy.sh                 # 全量：构建 + 部署（应用层热部署）
#   ./deploy.sh --build-only    # 只构建，不动线上
#   ./deploy.sh --deploy-only   # 只部署已有产物
#   ./deploy.sh --with-seed     # 部署后灌种子（skill/user SQL + 技能 zip → MinIO；首次部署用）
#   ./deploy.sh --with-mcp      # 构建并启动 fin-mcp-server 检索容器（可与其它参数组合）
#
# 前置：
#   · 上游制品已在 ~/.m2（见 deployment-guide.html 第 3.3 节 bootstrap）
#   · scripts/start-lead.sh 由 step_deploy_scripts 随仓同步（环境无关：真实凭证在 .env）
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SR_HOME="$(cd "$SCRIPT_DIR/../.." && pwd)"   # tools/deploy 上两级 = smart-research

# ── 可覆盖参数（全部走环境变量，脚本内不硬编码任何环境地址）────────────────
PROJECT_DIR="${PROJECT_DIR:-$SR_HOME}"
DEPLOY_DIR="${DEPLOY_DIR:-/opt/fin-framework}"       # jar + static + scripts 所在
LEAD_JAR_NAME="${LEAD_JAR_NAME:-lead-agent-0.2.0.jar}"
# JAVA_HOME：优先环境变量 → /opt/jdk-17 → 由 PATH 上的 java 反推（兼容发行版自带 JDK）
if [ -z "${JAVA_HOME:-}" ]; then
    if [ -x /opt/jdk-17/bin/java ]; then
        JAVA_HOME=/opt/jdk-17
    elif command -v java >/dev/null 2>&1; then
        JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
    else
        JAVA_HOME=/opt/jdk-17
    fi
fi
NODE_IMAGE="${NODE_IMAGE:-node:18-alpine}"
# LEAD_PORT 真值链：调用者环境变量 > 部署目录 .env > 默认 8080。
# start-lead.sh 会 source $DEPLOY_DIR/.env，lead 实际监听端口以 .env 为准；
# 此处不读同一真值时，.env 改端口后健康检查会探错端口 → 误回滚健康的新版本。
# （只提取 LEAD_PORT 单行，不整体 source，避免 .env 其它变量覆盖脚本逻辑）
if [ -z "${LEAD_PORT:-}" ] && [ -f "$DEPLOY_DIR/.env" ]; then
    # || true：.env 未写 LEAD_PORT 时 grep 返回 1，pipefail 传播成赋值退出码，
    # set -e 直接退出——此处日志函数尚未定义，现象是零输出 exit 1。
    LEAD_PORT="$(grep -E '^LEAD_PORT=' "$DEPLOY_DIR/.env" | tail -1 | cut -d= -f2- | tr -d "\"'[:space:]")" || true
fi
LEAD_PORT="${LEAD_PORT:-8080}"
HEALTHCHECK_TIMEOUT="${HEALTHCHECK_TIMEOUT:-60}"     # 秒
LOG_FILE="${LOG_FILE:-$DEPLOY_DIR/deploy.log}"
# --with-seed 用的基础设施容器名（与 data-plane 编排的 container_name 对齐）
SEED_MYSQL_CONTAINER="${SEED_MYSQL_CONTAINER:-fin-mysql}"
SEED_MINIO_CONTAINER="${SEED_MINIO_CONTAINER:-fin-minio}"

DO_BUILD=1; DO_DEPLOY=1; WITH_SEED=0; WITH_MCP=0
for a in "$@"; do
    case "$a" in
        --build-only)  DO_DEPLOY=0 ;;
        --deploy-only) DO_BUILD=0 ;;
        --with-seed)   WITH_SEED=1 ;;
        --with-mcp)    WITH_MCP=1 ;;
        *) echo "未知参数: $a"; exit 2 ;;
    esac
done

# ── 日志 ──────────────────────────────────────────────────────────────────
log()  { local m="[$(date '+%F %T')] $*"; echo "$m"; echo "$m" >> "$LOG_FILE" 2>/dev/null || true; }
die()  { log "ERROR: $*"; exit 1; }
warn() { log "WARN: $*"; }

STATIC_DIR="$DEPLOY_DIR/static"
LEAD_SCRIPTS="$DEPLOY_DIR/scripts"
# 种子目录：两个启动期 seeder 经 FreeWritingPresetSeeder.seedDir() 解析
# （env SR_SEED_DIR > -Dsr.seed.dir > /app/seed 容器内路径）。镜像形态由 Dockerfile
# `COPY seed/ /app/seed/` 提供；裸进程形态同步到部署目录，由 start-lead.sh 导出
# SR_SEED_DIR 接上——原默认 /app/seed 是容器绝对路径，宿主/Windows 裸跑不存在，
# seeder 恒 skip（实测：装完自由写作入口缺失，agent 列表为空）。
SEED_DIR="${SEED_DIR:-$DEPLOY_DIR/seed}"

# ── 构建 ──────────────────────────────────────────────────────────────────
step_build_lead_jar() {
    log "=== 构建 lead jar ==="
    [ -x "$JAVA_HOME/bin/java" ] || die "JDK 17 不存在: $JAVA_HOME"
    export JAVA_HOME
    export PATH="$JAVA_HOME/bin:$PATH"
    command -v mvn >/dev/null 2>&1 || die "Maven 未安装（或未加入 PATH）"

    # SDK 装配（E1 后两棵树同构）：lead 只依赖 frc-sdk 坐标——framework 六域 + standalone-mvp
    # 已 shade 进单 jar，SDK 源码出仓（应用 reactor pom.xml 不含这些模块，SDK 源码 reactor
    # 在 pom-sdk.xml，归 tools/sdk-pipeline）。不能按 agents/framework 目录存在性判「开发树」：
    # 源码仓该目录仍在（SDK 流水线输入），根 reactor 却早已没有它们，-pl 直接报
    # Could not find the selected project。
    # 装配优先级：m2 已有 → 跳过；否则 install-sdk-jars 取件装配（交付树 conf 自带本次
    # TAG；源码仓 conf 的 TAG 按设计留空 → fail-closed，传 SDK_RELEASE_TAG=sdk-v<版本>-<提交12位>
    # 指定，或先跑 SDK 流水线把 jar 装进 m2）。
    local sdk_ver
    sdk_ver="$(sed -n 's:.*<sdk.version>\(.*\)</sdk.version>.*:\1:p' "$PROJECT_DIR/pom.xml" | head -1 | tr -d ' \t')"
    [ -n "$sdk_ver" ] || die "根 pom <sdk.version> 解析为空"
    if [ -f "$HOME/.m2/repository/com/openjiuwen/frc-sdk/$sdk_ver/frc-sdk-$sdk_ver.jar" ]; then
        log "m2 已有 frc-sdk $sdk_ver，跳过取件装配"
    else
        log "装配 frc-sdk $sdk_ver（install-sdk-jars 取件 → m2）"
        sh "$SCRIPT_DIR/install-sdk-jars.sh" --d2 >> "$LOG_FILE" 2>&1 \
            || die "SDK 装配失败（先跑 sh tools/deploy/install-sdk-jars.sh --print-config 检查取件源与 TAG，详见 $LOG_FILE）"
    fi

    # lead-agent 自身也 clean：classes 未变时 maven 会跳过 repackage，
    # fat jar 里嵌的还是旧依赖模块。公开树下 -am 只会带出 model-gateway，不会碰已摘除的六域。
    ( cd "$PROJECT_DIR" && mvn -Dmaven.clean.failOnError=false \
        -pl agents/lead-agent -am clean package -DskipTests ) >> "$LOG_FILE" 2>&1 \
        || die "lead-agent 构建失败（详见 $LOG_FILE）"

    LEAD_JAR_PATH="$PROJECT_DIR/agents/lead-agent/target/$LEAD_JAR_NAME"
    [ -f "$LEAD_JAR_PATH" ] || die "构建产物不存在: $LEAD_JAR_PATH"
    local sz; sz=$(stat -c%s "$LEAD_JAR_PATH")
    # fat jar 体积闸：<50MB 说明 repackage 没生效（打出的是 thin jar），部署上去必起不来
    [ "$sz" -gt 52428800 ] || die "jar 体积 $((sz/1024/1024))MB < 50MB，疑似非 fat jar，拒绝部署"
    log "lead jar 就绪: $LEAD_JAR_PATH ($((sz/1024/1024))MB)"
}

step_build_frontends() {
    log "=== 构建前端（admin / user）==="
    local use_docker=0
    if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
        use_docker=1
        docker image inspect "$NODE_IMAGE" >/dev/null 2>&1 || docker pull "$NODE_IMAGE"
    elif command -v npm >/dev/null 2>&1; then
        # 研发机常见：Docker daemon 没起，但本机有 Node/npm。构建前端不需要容器。
        log "Docker 不可用，改用本机 npm 构建前端"
    else
        die "前端构建需要 Docker（daemon 可达）或 Node/npm，二者都没有"
    fi

    if [ "$use_docker" -eq 1 ]; then
        docker run --rm -v "$PROJECT_DIR/dryrun/admin":/app -w /app "$NODE_IMAGE" \
            sh -c "npm install --no-audit && npm run build" >> "$LOG_FILE" 2>&1 \
            || die "admin 前端构建失败（详见 $LOG_FILE）"
    else
        ( cd "$PROJECT_DIR/dryrun/admin" && npm install --no-audit --no-fund && npm run build ) \
            >> "$LOG_FILE" 2>&1 || die "admin 前端构建失败（详见 $LOG_FILE）"
    fi
    [ -f "$PROJECT_DIR/dryrun/admin/dist/index.html" ] || die "admin 产物缺失"

    # 挂载 dryrun/ 而非 user/：vite 的 @fragments 别名指向 ../ 需访问兄弟碎片目录。
    # 本机 npm 直接从 dryrun/user 构建即可访问父目录。
    if [ "$use_docker" -eq 1 ]; then
        docker run --rm -v "$PROJECT_DIR/dryrun":/app -w /app/user "$NODE_IMAGE" \
            sh -c "npm install --no-audit && npm run build" >> "$LOG_FILE" 2>&1 \
            || die "user 前端构建失败（详见 $LOG_FILE）"
    else
        ( cd "$PROJECT_DIR/dryrun/user" && npm install --no-audit --no-fund && npm run build ) \
            >> "$LOG_FILE" 2>&1 || die "user 前端构建失败（详见 $LOG_FILE）"
    fi
    [ -f "$PROJECT_DIR/dryrun/user/dist/index.html" ] || die "user 产物缺失"

    log "前端产物就绪（admin/dist、user/dist）"
}

# ── 部署静态资源（不重启）──────────────────────────────────────────────────
step_deploy_static() {
    log "=== 部署静态资源 ==="
    mkdir -p "$STATIC_DIR/user"
    # rsync 的 --delete 用来清掉旧 hash 资源；Git Bash / 精简镜像里常没有 rsync，
    # 退回 cp 前先手工清空目标（admin 根要保留 user/ 子目录）。
    if command -v rsync >/dev/null 2>&1; then
        # --exclude='/user' 是硬约束：admin 部署在 static/ 根，user 在其子目录，
        # 不加此参数 --delete 会把 user 整个删掉
        rsync -a --delete --exclude='/user' "$PROJECT_DIR/dryrun/admin/dist/" "$STATIC_DIR/" \
            || die "admin 静态同步失败"
        rsync -a --delete "$PROJECT_DIR/dryrun/user/dist/" "$STATIC_DIR/user/" \
            || die "user 静态同步失败"
    else
        find "$STATIC_DIR" -mindepth 1 -maxdepth 1 ! -name user -exec rm -rf {} + 2>/dev/null || true
        cp -a "$PROJECT_DIR/dryrun/admin/dist/." "$STATIC_DIR/" || die "admin 静态同步失败"
        find "$STATIC_DIR/user" -mindepth 1 -delete 2>/dev/null || true
        cp -a "$PROJECT_DIR/dryrun/user/dist/." "$STATIC_DIR/user/" || die "user 静态同步失败"
    fi
    log "静态资源已同步（Spring 实时读盘，无需重启）"
}

# ── 部署启动脚本 ─────────────────────────────────────────────────────────
# start-lead.sh 环境无关（真实凭证都在 .env，脚本内只有 ${VAR:-默认} 兜底），
# 每次随仓同步；与仓内不同则先留 .bak 再覆盖。此前 deploy.sh 从不落 scripts：
# 全新机器部署必死于「启动脚本不存在」，存量部署目录也吃不到脚本修复
# （SR_SEED_DIR 兜底导出断链即实例）。.env 不在本步范围（真值在环境侧，不覆盖）。
step_deploy_scripts() {
    log "=== 部署启动脚本 ==="
    mkdir -p "$LEAD_SCRIPTS"
    if [ -f "$LEAD_SCRIPTS/start-lead.sh" ] \
        && ! cmp -s "$SCRIPT_DIR/start-lead.sh" "$LEAD_SCRIPTS/start-lead.sh"; then
        cp -a "$LEAD_SCRIPTS/start-lead.sh" "$LEAD_SCRIPTS/start-lead.sh.bak"
        log "已有 start-lead.sh 与仓内不同，备份 → start-lead.sh.bak 后覆盖"
    fi
    cp "$SCRIPT_DIR/start-lead.sh" "$LEAD_SCRIPTS/start-lead.sh" || die "start-lead.sh 同步失败"
    chmod +x "$LEAD_SCRIPTS/start-lead.sh" 2>/dev/null || true
    log "启动脚本已同步 → $LEAD_SCRIPTS/start-lead.sh"
}

# ── 部署种子文件（自由写作预置 / 模板种子）────────────────────────────────
# 两个启动期 seeder 的种子经 start-lead.sh 的 SR_SEED_DIR 指到 "$DEPLOY_DIR/seed"
# （镜像形态由 Dockerfile `COPY seed/ /app/seed/` + 容器内默认路径提供）：
#   · FreeWritingPresetSeeder：free-report-agent-def.json + skills/consulting-analysis.zip
#   · AgentTemplateService ：agent-templates.json
# 裸进程形态必须由本步骤补齐，否则启动日志报「种子文件缺失，跳过预置」，
# 自由写作入口与模板画廊缺失。须在 step_deploy_jar（重启 lead）之前执行。
step_deploy_seed() {
    log "=== 部署种子文件 ==="
    local src="$PROJECT_DIR/agents/lead-agent/seed"
    if [ ! -d "$src" ]; then warn "种子源目录不存在，跳过: $src"; return 0; fi
    mkdir -p "$SEED_DIR/skills"
    if command -v rsync >/dev/null 2>&1; then
        rsync -a --delete "$src/" "$SEED_DIR/" || die "种子文件同步失败"
    else
        find "$SEED_DIR" -mindepth 1 -maxdepth 1 -exec rm -rf {} + 2>/dev/null || true
        cp -a "$src/." "$SEED_DIR/" || die "种子文件同步失败"
    fi
    log "种子文件已同步 → $SEED_DIR"
}

# ── 部署外置配置（写作引擎开关 / EDD 银行取数映射）────────────────────────
# 这两份「不入镜像」的外置文件（compose 形态由 delivery/config 挂载）：
#   · mvp-config.yaml        MvpConfig 按 CWD 解析 → start-lead.sh 已 cd "$DEPLOY_DIR"
#   · edd-bank-mapping.yaml  路径由 start-lead.sh 的 EDD_BANK_MAPPING_PATH 指到 "$DEPLOY_DIR"
# 只在缺失时用仓内模板补齐，**不覆盖**：部署目录上的该文件是环境真值（可能含 provider 等
# 环境特化项），覆盖会把环境配置打回模板。
step_deploy_external_config() {
    log "=== 部署外置配置 ==="
    local tpl_dir="$PROJECT_DIR/tools/deploy/delivery/config"
    _seed_if_absent "$tpl_dir/mvp-config.yaml"        "mvp-config.yaml"
    _seed_if_absent "$tpl_dir/prompt-config.yaml"     "prompt-config.yaml"
    _seed_if_absent "$tpl_dir/deepagent-prompt.md"    "deepagent-prompt.md"
    _seed_if_absent "$tpl_dir/edd-bank-mapping.yaml"  "edd-bank-mapping.yaml"

    # 写作硬门提醒（ReportAgentFactory：kb / mcp / web 至少一个可用源，否则「拒绝开始写作」）。
    # 模板的 web_search.provider 是空的（真实密钥不入仓），新环境若智能体又未绑知识库、未挂 MCP，
    # 报告会一路跑到章节写作才失败——这里提前说清，省一次无效长跑。
    grep -qE '^web_search:' "$DEPLOY_DIR/mvp-config.yaml" 2>/dev/null || {
        warn "mvp-config.yaml 未配 web_search.provider——智能体须有可用检索源，否则写作会被拒绝"
        warn "仅需跑通主链路可临时追加：web_search: / provider: petal"
    }
}

_seed_if_absent() {
    local tpl="$1" dst="$DEPLOY_DIR/$2"
    [ -f "$tpl" ] || { warn "模板缺失，跳过: $tpl"; return 0; }
    if [ -f "$dst" ]; then
        log "保留已有环境配置: $dst"
    else
        cp "$tpl" "$dst" && log "已从模板补齐: $dst"
    fi
}

# ── 停 lead 进程 ──────────────────────────────────────────────────────────
# Windows 上运行中的 JVM 会锁住 jar，rename 覆盖会死于 Device or resource busy；
# 替换 jar / 回滚 jar 前都需要先停。优先按 .lead-pid 停，再做端口兜底。
_stop_lead() {
    local pid
    pid="$(cat "$DEPLOY_DIR/.lead-pid" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        log "停 lead 进程（pid=$pid）"
        kill "$pid" 2>/dev/null || true
        sleep 4
        kill -9 "$pid" 2>/dev/null || true
    fi
    # 端口兜底：pid 文件丢失或 pid 已被系统复用时，只有按端口才能找到持锁进程。
    # ⚠ 不能直接 fuser -k：同一端口上跑的可能是无关服务（实测会误杀 nginx），
    # 必须逐个核对 /proc/<pid>/cmdline 里确实是本 lead jar 才停。
    if command -v fuser >/dev/null 2>&1; then
        local p ours=""
        for p in $(fuser "${LEAD_PORT}/tcp" 2>/dev/null | tr -s ' ' '\n' | grep -E '^[0-9]+$' || true); do
            if tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null | grep -qF -- "$LEAD_JAR_NAME"; then
                ours="$ours $p"
            fi
        done
        if [ -n "$ours" ]; then
            log "按端口兜底停 lead（${LEAD_PORT}/tcp pid:$ours）"
            kill -9 $ours 2>/dev/null || true
            sleep 2
        fi
    fi
    # 必须删：残留 pid 被系统复用后，下次 kill -0 会假阳性去杀无关进程。
    rm -f "$DEPLOY_DIR/.lead-pid"
}

# ── 部署 jar（唯一有不可用窗口的动作）──────────────────────────────────────
step_deploy_jar() {
    log "=== 部署 lead jar ==="
    local dest="$DEPLOY_DIR/$LEAD_JAR_NAME"
    local bak="$dest.bak"
    local src="${LEAD_JAR_PATH:-$PROJECT_DIR/agents/lead-agent/target/$LEAD_JAR_NAME}"
    [ -f "$src" ] || die "待部署 jar 不存在: $src"
    # 前置校验：下面第 3 步可能为了绕开持锁而停进程，若启动脚本缺失就再也拉不起来。
    # 必须在任何「会停服务」的动作之前确认它能启动，否则失败模式会从降级变成中断。
    [ -x "$LEAD_SCRIPTS/start-lead.sh" ] || die "启动脚本不存在: $LEAD_SCRIPTS/start-lead.sh"

    # 1) 备份（读运行中的 jar 不受持锁影响；备份失败时旧版本仍在跑，属无损中止）
    if [ -f "$dest" ]; then
        cp -a "$dest" "$bak" || die "备份旧 jar 失败: $bak（服务仍在运行旧版本）"
        log "已备份旧 jar → $bak"
    fi

    # 2) 新 jar 先落到旁路文件：dest.new 是新文件，不会撞上运行中 JVM 的持锁
    #    这两步失败时 dest 压根没被改动，旧版本仍在跑，中止即为无损；
    #    切勿在此「用 bak 恢复 dest」——dest 正被运行中的 JVM 持锁，那条 rename 自己就会失败。
    cp "$src" "$dest.new" || { warn "拷贝失败"; rm -f "$dest.new"; die "部署中止（服务仍在运行旧版本）"; }
    [ "$(stat -c%s "$dest.new")" -gt 52428800 ] || {
        rm -f "$dest.new"; die "新 jar 体积异常，已中止（服务仍在运行旧版本）"
    }

    # 3) 原子替换。Windows 上运行中的 JVM 锁着 jar，rename 覆盖会死于 Device or resource
    #    busy；Linux 允许覆盖运行中的 jar，压根不经过下面的停进程分支。
    #    ⚠ 只要为此停过进程，后续任一步失败都必须把旧 jar 拉起来，否则失败模式会从
    #    「降级（旧版在跑）」退化成「中断（DOWN）」——故下面每个 die 前都补一次补偿启动。
    local mv_err=""
    if ! mv_err="$(mv -f "$dest.new" "$dest" 2>&1)"; then
        warn "替换失败（$mv_err）——停进程后重试一次"
        _stop_lead
        if ! mv_err="$(mv -f "$dest.new" "$dest" 2>&1)"; then
            rm -f "$dest.new"
            # 两次都失败说明 dest 没被改到，旧 jar 原样还在；但进程已为此停掉，必须拉起来
            bash "$LEAD_SCRIPTS/start-lead.sh" >> "$LOG_FILE" 2>&1 || true
            die "替换 jar 失败: $mv_err （旧 jar 保留，已尝试重新拉起，请检查 $LOG_FILE）"
        fi
    fi

    # 4) 同步外置 prompt 配置（从 jar 内嵌的 standalone-mvp 里提取，供热改）
    _sync_prompt_config "$dest"

    # 5) 重启（start-lead.sh 存在性已在函数入口校验过）
    log "调用 start-lead.sh ..."
    bash "$LEAD_SCRIPTS/start-lead.sh" >> "$LOG_FILE" 2>&1 || true

    # 6) 健康检查 + 自动回滚
    if _healthcheck; then
        log "lead 重启成功且健康"
        rm -f "$bak"
        return 0
    fi

    if [ ! -f "$bak" ]; then
        die "lead 健康检查失败，且无备份可回滚（首次部署）——服务当前 DOWN，需人工介入"
    fi
    warn "健康检查失败，自动回滚到备份 jar"
    # 回滚同样要过「运行中 JVM 锁 jar」这关：新版本进程此刻在跑并持有 dest，
    # Windows 上直接 rename 会失败。服务本来就不健康，先停没有额外损失。
    _stop_lead
    mv -f "$bak" "$dest" || die "回滚失败：旧 jar 仍停留在 $bak，$dest 仍是健康检查不通过的新 jar——服务 DOWN，需人工介入"
    bash "$LEAD_SCRIPTS/start-lead.sh" >> "$LOG_FILE" 2>&1 || true
    if _healthcheck; then
        die "已回滚到旧 jar（新代码未上线）——请检查 $LOG_FILE 中 lead 启动日志"
    else
        die "回滚后仍不健康——服务 DOWN，需人工介入"
    fi
}

_sync_prompt_config() {
    local jar="$1"
    command -v unzip >/dev/null 2>&1 || { warn "unzip 缺失，跳过 prompt 配置同步"; return 0; }
    local inner
    inner=$(unzip -l "$jar" 2>/dev/null | awk '/standalone-mvp-.*\.jar/{print $4; exit}') || true
    if [ -z "$inner" ]; then
        # 0.4.0 起 standalone-mvp 已 shade 进 frc-sdk 单 jar，明文资源也不再以独立 jar 存在
        # （jar 内只有 *.enc）。外置明文由 step_deploy_external_config 从 delivery/config 补齐。
        log "未发现内嵌 standalone-mvp jar（单 jar 布局），跳过 jar 内 prompt 提取"
        return 0
    fi
    local tmp=/tmp/__frc_prompt_extract
    rm -rf "$tmp"; mkdir -p "$tmp"
    unzip -o -j "$jar" "$inner" -d "$tmp" >/dev/null 2>&1 || { rm -rf "$tmp"; return 0; }
    local base; base=$(basename "$inner")
    for f in deepagent-prompt.md prompt-config.yaml; do
        if unzip -o -j "$tmp/$base" "$f" -d "$DEPLOY_DIR" >/dev/null 2>&1; then
            log "已同步 $f → $DEPLOY_DIR（可热改）"
        fi
    done
    rm -rf "$tmp"
}

_healthcheck() {
    local i=0 limit=$(( HEALTHCHECK_TIMEOUT / 2 ))
    while [ $i -lt "$limit" ]; do
        if (echo > /dev/tcp/127.0.0.1/"$LEAD_PORT") 2>/dev/null; then return 0; fi
        sleep 2; i=$((i+1))
    done
    return 1
}

# ── fin-mcp-server 检索容器（--with-mcp）───────────────────────────────────
# 实际构建/拉起逻辑在 start-fin-mcp.sh（镜像缺失才构建，幂等 up -d）。
# 排在 step_deploy_jar 之前：lead 首启会按 MCP_SEARCH_BASE_URL 种子化检索源端点，
# MCP 容器先就绪可让首轮写作即可用联网检索。
step_mcp() {
    log "=== 构建并启动 fin-mcp-server（--with-mcp）==="
    DEPLOY_DIR="$DEPLOY_DIR" bash "$SCRIPT_DIR/start-fin-mcp.sh" >> "$LOG_FILE" 2>&1 \
        || die "fin-mcp-server 启动失败（详见 $LOG_FILE；可稍后单独跑 tools/deploy/start-fin-mcp.sh）"
    log "fin-mcp-server 已就绪（宿主 8085）"
}

# ── 灌种子（--with-seed；对照形态 A：deploy-compose.sh step_seed）───────────
# 三件事：skill 元数据 → MySQL、种子账号 → MySQL、技能 zip → MinIO skills 桶。
# 必须排在 step_deploy_jar 之后：skill / sys_user 表由 lead 启动时 JPA 自动建表。
# ⚠ SQL 必带 --default-character-set=utf8mb4，否则中文乱码不可逆（只能清表重灌）。
# ⚠ user-rows.sql 含 ON DUPLICATE KEY：重灌会把种子账号密码重置回预置值（与形态 A 一致）。
_load_seed_env() {
    [ -f "$DEPLOY_DIR/.env" ] || die "部署目录 .env 不存在: $DEPLOY_DIR/.env（--with-seed 需要其中的凭证）"
    set -a; . "$DEPLOY_DIR/.env"; set +a
    : "${TEST_DB_PASSWORD:?--with-seed 需要 .env 配置 TEST_DB_PASSWORD}"
    : "${TEST_MINIO_USER:?--with-seed 需要 .env 配置 TEST_MINIO_USER}"
    : "${TEST_MINIO_PASSWORD:?--with-seed 需要 .env 配置 TEST_MINIO_PASSWORD}"
}

step_seed_db() {
    log "=== 灌种子 SQL（skill 元数据 + 种子账号）==="
    local sql_dir="$PROJECT_DIR/tools/deploy/delivery/seed"
    docker inspect "$SEED_MYSQL_CONTAINER" >/dev/null 2>&1 \
        || die "MySQL 容器不存在: $SEED_MYSQL_CONTAINER（先拉起基础设施：data-plane/docker-compose.yml；容器名可用 SEED_MYSQL_CONTAINER 覆盖）"

    # skill 元数据：表非空则跳过（幂等，INSERT IGNORE）
    local cnt
    cnt=$(docker exec -i "$SEED_MYSQL_CONTAINER" mysql -uroot -p"$TEST_DB_PASSWORD" fin_framework -N -B \
          -e "SELECT COUNT(*) FROM skill" 2>/dev/null | tr -d '[:space:]' || echo "")
    if [ -z "$cnt" ]; then
        warn "skill 表尚不存在（lead 未完成建表？）——跳过 skill 元数据灌入"
    elif [ "$cnt" = "0" ]; then
        docker exec -i "$SEED_MYSQL_CONTAINER" mysql -uroot -p"$TEST_DB_PASSWORD" \
            --default-character-set=utf8mb4 fin_framework < "$sql_dir/skills/skill-rows.sql" \
            || die "skill 元数据灌入失败"
        log "skill 元数据已灌入"
    else
        log "skill 表已有 $cnt 行，跳过元数据灌入"
    fi

    # 种子账号：幂等，但 ON DUPLICATE KEY 会把密码重置回预置值——首登后立即改密
    docker exec -i "$SEED_MYSQL_CONTAINER" mysql -uroot -p"$TEST_DB_PASSWORD" \
        --default-character-set=utf8mb4 fin_framework < "$sql_dir/user-rows.sql" \
        || die "种子账号灌入失败"
    log "种子账号已就绪（重灌会重置回预置密码——首登后立即改密）"
}

step_seed_minio() {
    log "=== 灌技能包 zip → MinIO skills 桶 ==="
    local zips="$PROJECT_DIR/tools/deploy/delivery/seed/skills/zips"
    [ -d "$zips" ] || { warn "技能 zip 目录不存在，跳过: $zips"; return 0; }
    docker inspect "$SEED_MINIO_CONTAINER" >/dev/null 2>&1 \
        || die "MinIO 容器不存在: $SEED_MINIO_CONTAINER（先拉起基础设施：data-plane/docker-compose.yml；容器名可用 SEED_MINIO_CONTAINER 覆盖）"
    local mc_image="${SEED_MC_IMAGE:-minio/mc:latest}"
    docker image inspect "$mc_image" >/dev/null 2>&1 || docker pull "$mc_image" \
        || die "minio/mc 镜像拉取失败（离线环境先 docker load，并用 SEED_MC_IMAGE 指定本地 tag）"
    # data-plane 端口只绑 127.0.0.1 → mc 借宿主网络直连；alias 凭证走 MC_HOST_ 环境变量
    docker run --rm --network host \
        -e "MC_HOST_local=http://${TEST_MINIO_USER}:${TEST_MINIO_PASSWORD}@127.0.0.1:${MINIO_PORT:-9000}" \
        -v "$zips:/zips:ro" "$mc_image" sh -c \
        'until mc mb --ignore-existing local/skills 2>/dev/null; do echo "[seed] waiting for minio..."; sleep 3; done; mc mirror --overwrite /zips/ local/skills/ && echo "[seed] 技能包已灌入 skills 桶"' \
        >> "$LOG_FILE" 2>&1 || die "技能 zip 灌入 MinIO 失败（详见 $LOG_FILE）"
    log "技能包已灌入 MinIO skills 桶"
}

# ── 前置检查 ──────────────────────────────────────────────────────────────
step_check_prereqs() {
    log "=== 前置检查 ==="
    # pandoc：报告 Word(.docx) 导出依赖（md→docx 外部进程，见 ReportExportService pandoc.bin）。
    # 镜像形态由 Dockerfile 打入；裸进程形态需宿主机具备——缺失仅影响 docx 导出（PDF/Markdown 不受影响）。
    if command -v pandoc >/dev/null 2>&1; then
        log "pandoc 就绪: $(pandoc --version | head -1)"
    else
        warn "未检测到 pandoc —— 报告 Word(.docx) 导出会失败（PDF/Markdown 不受影响）"
        warn "安装：apt-get install -y pandoc"
    fi

    if [ $DO_DEPLOY -eq 1 ]; then
        # SEED_DIR 默认 /app/seed 是镜像内路径，裸进程形态非 root 运行会写失败——
        # 提前报清，而不是等到 rsync 才死（可 sudo 运行，或 SEED_DIR=<可写路径> 覆盖）
        if [ -d "$SEED_DIR" ]; then
            [ -w "$SEED_DIR" ] || die "SEED_DIR 不可写: $SEED_DIR（用 sudo 运行，或 SEED_DIR=<可写路径> 覆盖）"
        else
            [ -w "$(dirname "$SEED_DIR")" ] || die "SEED_DIR 不存在且父目录不可写: $SEED_DIR（用 sudo 运行，或 SEED_DIR=<可写路径> 覆盖）"
        fi
    fi
    # --with-seed / --with-mcp 依赖 docker 与基础设施容器
    if [ $WITH_SEED -eq 1 ] || [ $WITH_MCP -eq 1 ]; then
        command -v docker >/dev/null 2>&1 || die "--with-seed/--with-mcp 需要 Docker"
    fi
}

# ── main ──────────────────────────────────────────────────────────────────
main() {
    mkdir -p "$DEPLOY_DIR"
    log "========== FRC 源码部署开始 =========="
    step_check_prereqs
    [ $DO_BUILD -eq 1 ] && { step_build_lead_jar; step_build_frontends; }
    if [ $DO_DEPLOY -eq 1 ]; then
        step_deploy_static
        step_deploy_scripts
        step_deploy_seed
        step_deploy_external_config
        [ $WITH_MCP -eq 1 ] && step_mcp
        step_deploy_jar
        # 灌种子必须在 lead 启动建表之后（skill / sys_user 表由 JPA 自动建表）
        if [ $WITH_SEED -eq 1 ]; then
            _load_seed_env
            step_seed_db
            step_seed_minio
        fi
    fi
    log "========== 部署完成（管理面 http://<本机>:${LEAD_PORT}/）=========="
}

main "$@"
