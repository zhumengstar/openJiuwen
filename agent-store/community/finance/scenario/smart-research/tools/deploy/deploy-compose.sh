#!/usr/bin/env bash
# =============================================================================
# deploy-compose.sh —— FRC 容器化部署（交付包自建镜像形态）
#
# 适用：客户 / 交付环境。客户侧只需 Docker ≥20.10 + compose v2 插件，
#       无需 JDK、Maven、Node——交付包内含构建产物（仓内 tools/deploy/delivery/ 为模板，
#       产物由 tools/deploy/build-delivery-package.sh 组装注入），本机 docker compose build 即成镜像。
#       不依赖任何私有镜像仓。
#
# 做什么：
#   1) 前置检查（docker / compose v2 / 端口与磁盘）
#   2) 准备工作目录，从交付包拷入编排、构建上下文与配置
#   3) 校验 .env 必填项（缺项直接拒绝，不允许静默回落代码内默认密钥）
#   4) docker compose build 构建业务镜像 → compose up
#   5) 等 mysql healthy + lead 健康检查
#   6) 灌入种子 SQL（技能包元数据 + 种子账号，幂等）
#   7) 端到端验收探针
#
# 用法：
#   ./deploy-compose.sh                      # 用同目录 .env
#   WORKDIR=/opt/frc ENV_FILE=/opt/frc/.env ./deploy-compose.sh
#   ./deploy-compose.sh --dry-run            # 只做前置检查与配置校验
#
# 幂等：重复执行安全。compose up -d 只重建有变化的容器；种子 SQL 为
#       INSERT IGNORE / ON DUPLICATE KEY，重复灌入不会产生重复行。
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SR_HOME="$(cd "$SCRIPT_DIR/../.." && pwd)"   # tools/deploy 上两级 = smart-research

# ── 可覆盖参数（全部走环境变量，脚本内不硬编码任何环境地址）────────────────
WORKDIR="${WORKDIR:-/opt/frc-delivery}"          # 部署工作目录
DELIVERY_SRC="${DELIVERY_SRC:-$SR_HOME/tools/deploy/delivery}"  # 交付包来源
ENV_FILE="${ENV_FILE:-$WORKDIR/.env}"
COMPOSE_FILE="${COMPOSE_FILE:-docker-compose.yml}"
LEAD_PORT="${LEAD_PORT:-}"                       # 空 ⇒ 从 .env 解析，最后回落 8080
# 端口真值链：调用者环境变量 > .env > 8080。compose 的宿主端口映射读的是 .env，
# 脚本健康检查/验收必须用同一个值，否则 .env 改端口后永远探 8080 → 300s 后误报失败。
if [ -z "$LEAD_PORT" ] && [ -f "$ENV_FILE" ]; then
    # || true：.env 未写 LEAD_PORT 时 grep 返回 1，pipefail 会把它传播成赋值语句的
    # 退出码，set -e 直接退出——而此处日志函数尚未定义，现象是零输出 exit 1。
    LEAD_PORT="$(grep -E '^[[:space:]]*LEAD_PORT=' "$ENV_FILE" | tail -1 | cut -d= -f2- | tr -d "\"'[:space:]")" || true
fi
LEAD_PORT="${LEAD_PORT:-8080}"
LOG_FILE="${LOG_FILE:-$WORKDIR/deploy.log}"
DRY_RUN=0
[[ "${1:-}" == "--dry-run" ]] && DRY_RUN=1

# ── 日志 ──────────────────────────────────────────────────────────────────
mkdir -p "$WORKDIR" 2>/dev/null || true
log()  { local m="[$(date '+%F %T')] $*"; echo "$m"; echo "$m" >> "$LOG_FILE" 2>/dev/null || true; }
die()  { log "ERROR: $*"; exit 1; }
warn() { log "WARN: $*"; }

# ── 1. 前置检查 ───────────────────────────────────────────────────────────
step_preflight() {
    log ">>> 前置检查"
    command -v docker >/dev/null 2>&1 || die "Docker 未安装（需 ≥20.10）"
    docker compose version >/dev/null 2>&1 \
        || die "docker compose v2 插件未安装（注意是 'docker compose' 带空格，不是 'docker-compose'）"
    log "docker: $(docker --version)"
    log "compose: $(docker compose version --short 2>/dev/null || echo unknown)"

    # 端口占用检查：lead 唯一对外入口
    if ss -tlnp 2>/dev/null | grep -q ":${LEAD_PORT} "; then
        warn "端口 ${LEAD_PORT} 已被占用，compose up 会失败；请先释放或改 LEAD_PORT 映射"
    fi

    local avail_kb
    avail_kb=$(df -Pk "$WORKDIR" | awk 'NR==2{print $4}')
    if [ "${avail_kb:-0}" -lt 20971520 ]; then
        warn "工作目录可用空间 <20G（当前 $((avail_kb/1024/1024))G），建议留足镜像与数据卷空间"
    fi
}

# ── 2. 准备工作目录 ───────────────────────────────────────────────────────
step_prepare() {
    log ">>> 准备工作目录 $WORKDIR"
    [ -d "$DELIVERY_SRC" ] || die "交付包不存在: $DELIVERY_SRC（用 DELIVERY_SRC= 指定）"

    mkdir -p "$WORKDIR"
    # 编排 + 构建上下文（Dockerfile 与构建产物）+ 表结构 + 外置配置四件 + 种子（保持目录结构）
    cp -a "$DELIVERY_SRC/docker-compose.yml" "$WORKDIR/"
    cp -a "$DELIVERY_SRC/images"             "$WORKDIR/"
    cp -a "$DELIVERY_SRC/schema.sql"         "$WORKDIR/"
    cp -a "$DELIVERY_SRC/config"             "$WORKDIR/"
    cp -a "$DELIVERY_SRC/seed"               "$WORKDIR/"
    [ -f "$ENV_FILE" ] || { cp -a "$DELIVERY_SRC/.env.example" "$ENV_FILE"; }
    [ -f "$WORKDIR/images/lead-agent/app.jar" ] \
        || die "交付包不完整：缺构建产物 images/lead-agent/app.jar（在能构建的机器上先跑 tools/deploy/build-delivery-package.sh 组装，再整体拷到目标机）"
    log "已就位：docker-compose.yml / images/ / schema.sql / config/ / seed/ / .env"
}

# ── 3. 校验 .env ──────────────────────────────────────────────────────────
# 必填项缺一即拒（compose 内已设 :? 闸，此处提前给出人话提示）
step_validate_env() {
    log ">>> 校验 $ENV_FILE"
    [ -f "$ENV_FILE" ] || die ".env 不存在：$ENV_FILE"

    local missing=()
    local k
    # 模型三项（API_KEY / API_BASE / MODEL_NAME）全在闸内：占位放行会出现
    # 「部署报成功、模型不可用且无告警」的假绿（2026-10-30 金融仓冒烟实测 B1）。
    for k in TEST_DB_PASSWORD TEST_MINIO_USER TEST_MINIO_PASSWORD \
             API_KEY API_BASE MODEL_NAME \
             CRYPTO_AES_KEY JWT_SECRET REGISTRY_SERVICE_TOKEN; do
        local v
        v=$(grep -E "^[[:space:]]*${k}=" "$ENV_FILE" 2>/dev/null | tail -1 | cut -d= -f2- || true)
        # 空值、模板占位（含「填」字）或 __YOUR_* 历史占位都算未填
        if [ -z "${v//[[:space:]]/}" ] || [[ "$v" == *"填"* ]] || [[ "$v" == *__YOUR_* ]]; then
            missing+=("$k")
        fi
    done
    [ ${#missing[@]} -eq 0 ] || die "以下必填项未配置：${missing[*]}"

    # JWT_SECRET 长度闸（HMAC-SHA256 要求 ≥32 字节）
    # || true：键缺失时 grep 返回 1，pipefail 会让赋值直接触发 set -e，
    # 把下面这条明确的 die 提示吞掉变成静默 exit 1。
    # tr 去引号/空白：compose 读 .env 会剥掉引号，本地若按带引号的原文计长度，
    # 带引号的 30 字符口令会数到 32 而通过、容器内实际只有 30 字节；CRLF 的 \r 同样虚增 1。
    local jwts
    jwts=$(grep -E "^[[:space:]]*JWT_SECRET=" "$ENV_FILE" | tail -1 | cut -d= -f2- | tr -d "\"'[:space:]") || true
    if [ "${#jwts}" -lt 32 ]; then
        die "JWT_SECRET 长度 ${#jwts} < 32 字节，请更换为足够长的随机串"
    fi

    # 默认值告警（不阻断，但要看见）
    grep -qE '^[[:space:]]*JWT_DEFAULT_PASSWORD=.*Admin@123' "$ENV_FILE" \
        && warn "JWT_DEFAULT_PASSWORD 使用了示例值，生产环境请更换并在首登后立即改密"
    log "必填项齐全（JWT_SECRET ${#jwts} 字节）"
}

# ── 4. 构建业务镜像并拉起 ─────────────────────────────────────────────────
step_build_and_up() {
    log ">>> 构建业务镜像并启动（交付包内含构建产物，无需 JDK / Maven / Node）"
    cd "$WORKDIR"
    docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" build \
        || die "镜像构建失败，检查 images/ 下构建产物是否完整"
    docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" up -d
    log "compose 已拉起（core 档：mysql / redis / minio / lead-agent / fin-mcp-server）"
}

# ── 5. 健康检查 ───────────────────────────────────────────────────────────
step_wait_healthy() {
    log ">>> 等待服务就绪（mysql 首启含 schema 初始化，约 1~2 分钟）"
    local i=0
    while [ $i -lt 60 ]; do
        if docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" exec -T mysql \
             mysqladmin ping -h localhost --silent >/dev/null 2>&1; then
            log "mysql 已就绪"
            break
        fi
        sleep 5; i=$((i+1))
    done
    [ $i -lt 60 ] || die "mysql 未在 300s 内就绪，查 docker compose logs mysql"

    i=0
    while [ $i -lt 60 ]; do
        if curl -sf -o /dev/null "http://localhost:${LEAD_PORT}/"; then
            log "lead-agent 已就绪（http://localhost:${LEAD_PORT}/）"
            return 0
        fi
        sleep 5; i=$((i+1))
    done
    die "lead-agent 未在 300s 内响应，查 docker compose logs lead-agent"
}

# ── 6. 灌种子 ─────────────────────────────────────────────────────────────
step_seed() {
    log ">>> 灌入种子数据（技能包元数据 + 种子账号）"
    set -a; . "$ENV_FILE"; set +a
    local dc="docker compose -f $COMPOSE_FILE --env-file $ENV_FILE"

    # ① skill 表元数据（幂等；表非空则跳过）
    local cnt
    cnt=$($dc exec -T mysql mysql -uroot -p"$TEST_DB_PASSWORD" fin_framework -N -B \
          -e "SELECT COUNT(*) FROM skill" 2>/dev/null | tr -d '[:space:]' || echo "")
    if [ -z "$cnt" ]; then
        warn "skill 表尚不存在（等 lead 启动后 JPA 自动建表），本轮跳过元数据灌入"
    elif [ "$cnt" = "0" ]; then
        # ⚠ 必须带 --default-character-set=utf8mb4，否则中文存为乱码（不可逆）
        $dc exec -T mysql mysql -uroot -p"$TEST_DB_PASSWORD" \
            --default-character-set=utf8mb4 fin_framework < "$WORKDIR/seed/skills/skill-rows.sql"
        log "skill 元数据已灌入"
    else
        log "skill 表已有 $cnt 行，跳过元数据灌入"
    fi

    # ② 种子账号（幂等，ON DUPLICATE KEY 会把密码重置回预置值——首登后立即改密）
    $dc exec -T mysql mysql -uroot -p"$TEST_DB_PASSWORD" \
        --default-character-set=utf8mb4 fin_framework < "$WORKDIR/seed/user-rows.sql" \
        && log "种子账号已就绪（初始密码为 user-rows.sql 预置值，见 delivery/INIT.md §5；首登后立即改密）"

    # ③ 技能包 zip → MinIO skills 桶（由 skill-seed 一次性容器自动完成，此处只验结果）
    local n
    n=$($dc logs skill-seed 2>/dev/null | grep -c "已就绪" || true)
    [ "${n:-0}" -gt 0 ] && log "技能包已灌入 MinIO skills 桶" \
                        || warn "skill-seed 未见完成日志，查 docker compose logs skill-seed"
}

# ── 7. 验收 ───────────────────────────────────────────────────────────────
step_verify() {
    log ">>> 验收探针"
    set -a; . "$ENV_FILE"; set +a
    local dc="docker compose -f $COMPOSE_FILE --env-file $ENV_FILE"
    local ok=0

    curl -sf -o /dev/null "http://localhost:${LEAD_PORT}/"        && { log "✓ 管理面 200"; ok=$((ok+1)); } || warn "✗ 管理面不可达"
    curl -sf -o /dev/null "http://localhost:${LEAD_PORT}/user/"   && { log "✓ 用户面 200"; ok=$((ok+1)); } || warn "✗ 用户面不可达"

    local n
    n=$($dc exec -T mysql mysql -uroot -p"$TEST_DB_PASSWORD" fin_framework -N -B \
        -e "SELECT COUNT(*) FROM skill" 2>/dev/null | tr -d '[:space:]' || echo 0)
    [ "${n:-0}" -gt 0 ] && { log "✓ 技能资产 $n 条"; ok=$((ok+1)); } || warn "✗ 技能资产为空"

    # 登录冒烟（页面 200 ≠ 能用，2026-10-30 金融仓冒烟实测 B2）：种子账号预置密码见
    # delivery/INIT.md §5。首登改密后本探针转 WARN 属预期，不算部署失败（warn 不阻断）。
    local login_code
    login_code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -X POST \
        "http://localhost:${LEAD_PORT}/api/user/login" \
        -H 'Content-Type: application/json' \
        -d '{"username":"admin","password":"Admin@123"}' 2>/dev/null || echo 000)
    if [ "$login_code" = "200" ]; then
        log "✓ 种子账号登录冒烟 200"; ok=$((ok+1))
    else
        warn "✗ 登录冒烟 HTTP $login_code（种子账号已改密属预期；未改密则查 docker compose logs lead-agent）"
    fi

    log "验收 $ok/4 项通过。完整验收（跑一次真报告 / 导出 / 评分）见 deployment-guide.html 第五节"
    warn "验收探针不含写作链路：模型三项已过必填闸，连通性仍须按 INIT.md §5 跑一次真报告确认"
}

# ── main ──────────────────────────────────────────────────────────────────
main() {
    log "========== FRC 容器化部署开始 =========="
    step_preflight
    step_prepare
    step_validate_env
    if [ $DRY_RUN -eq 1 ]; then
        log "========== dry-run 结束（未启动任何容器）=========="
        exit 0
    fi
    step_build_and_up
    step_wait_healthy
    step_seed
    step_verify
    log "========== 部署完成 =========="
    log "管理面 http://<本机>:${LEAD_PORT}/   用户面 http://<本机>:${LEAD_PORT}/user/"
}

main "$@"
