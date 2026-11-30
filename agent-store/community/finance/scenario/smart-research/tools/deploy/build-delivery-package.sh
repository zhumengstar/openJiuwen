#!/usr/bin/env bash
# =============================================================================
# build-delivery-package.sh —— 组装容器化交付包（形态 A 的构建产物）
#
# 背景：deploy-compose.sh 要求 tools/deploy/delivery/images/ 下已有
#       lead-agent/app.jar + static/ + mvp-config.yaml + seed/、fin-mcp-server/app.jar。
#       这些是构建输出（.gitignore 已排除），仓库与 release 导出只带 Dockerfile。
#       没有本脚本时，公开树按文档跑 deploy-compose.sh 必然停在
#       「交付包不完整：缺构建产物 images/lead-agent/app.jar」。
#
# 本脚本在「能构建的机器」上执行（研发机 / CI），产出可直接拷到客户机的交付目录。
# 客户机仍只需要 Docker，不需要 JDK / Maven / Node。
#
# SDK 装配：E1 后两棵树同构——lead 只依赖 frc-sdk 坐标（framework 六域 + standalone-mvp
# 已 shade 进单 jar；SDK 源码 reactor 在 pom-sdk.xml，归 tools/sdk-pipeline，应用 reactor
# 不构建它们）。m2 已有则跳过，否则 install-sdk-jars.sh 取件装配（交付树 conf 自带本次
# TAG；源码仓 conf 的 TAG 留空 → fail-closed，需 SDK_RELEASE_TAG 环境变量或先跑 SDK 流水线）。
#
# 用法：
#   ./tools/deploy/build-delivery-package.sh              # 全量：jar + 前端 + 组装
#   ./tools/deploy/build-delivery-package.sh --skip-build # 复用已有 target/ 与 dist/，只组装
#   ./tools/deploy/build-delivery-package.sh --no-frontend
#
# 产物：
#   tools/deploy/delivery/images/lead-agent/{app.jar,static/,mvp-config.yaml,seed/}
#   tools/deploy/delivery/images/fin-mcp-server/app.jar
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="${PROJECT_DIR:-$(cd "$SCRIPT_DIR/../.." && pwd)}"
DELIVERY_DIR="$PROJECT_DIR/tools/deploy/delivery"
IMAGES_DIR="$DELIVERY_DIR/images"
VERSION="$(sed -n 's:.*<revision>\(.*\)</revision>.*:\1:p' "$PROJECT_DIR/pom.xml" | head -1 | tr -d ' \t')"
VERSION="${VERSION:-0.2.0}"
LEAD_JAR="$PROJECT_DIR/agents/lead-agent/target/lead-agent-$VERSION.jar"
MCP_JAR="$PROJECT_DIR/tools/fin-mcp-server/target/fin-mcp-server-$VERSION.jar"

SKIP_BUILD=0
BUILD_FRONTEND=1
for a in "$@"; do
    case "$a" in
        --skip-build)  SKIP_BUILD=1 ;;
        --no-frontend) BUILD_FRONTEND=0 ;;
        *) echo "未知参数: $a"; exit 2 ;;
    esac
done

log() { echo "[$(date '+%F %T')] $*"; }
die() { echo "[$(date '+%F %T')] ERROR: $*" >&2; exit 1; }

[ -d "$DELIVERY_DIR" ] || die "交付目录不存在: $DELIVERY_DIR"

# ── 1. SDK 单 jar 装配（lead 的唯一框架依赖坐标）────────────────────────────
build_upstream() {
    local sdk_ver
    sdk_ver="$(sed -n 's:.*<sdk.version>\(.*\)</sdk.version>.*:\1:p' "$PROJECT_DIR/pom.xml" | head -1 | tr -d ' \t')"
    [ -n "$sdk_ver" ] || die "根 pom <sdk.version> 解析为空"
    if [ -f "$HOME/.m2/repository/com/openjiuwen/frc-sdk/$sdk_ver/frc-sdk-$sdk_ver.jar" ]; then
        log "m2 已有 frc-sdk $sdk_ver，跳过取件装配"
    else
        log "装配 frc-sdk $sdk_ver（install-sdk-jars 取件 → m2）"
        sh "$SCRIPT_DIR/install-sdk-jars.sh" --d2 \
            || die "SDK 装配失败（sh tools/deploy/install-sdk-jars.sh --print-config 检查取件源与 TAG）"
    fi
}

# ── 2. Java 产物 ──────────────────────────────────────────────────────────
build_jars() {
    log "构建 lead-agent + fin-mcp-server fat jar"
    ( cd "$PROJECT_DIR" && mvn -Dmaven.clean.failOnError=false \
        -pl agents/lead-agent,tools/fin-mcp-server -am clean package -DskipTests )
}

# ── 3. 前端（Docker 优先，daemon 不可达时用本机 npm）──────────────────────
build_frontends() {
    local node_image="${NODE_IMAGE:-node:18-alpine}"
    if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
        docker image inspect "$node_image" >/dev/null 2>&1 || docker pull "$node_image"
        log "用 $node_image 构建前端"
        docker run --rm -v "$PROJECT_DIR/dryrun/admin":/app -w /app "$node_image" \
            sh -c "npm install --no-audit && npm run build"
        # 挂载 dryrun/ 而非 user/：vite 的 @fragments 别名指向 ../ 需访问兄弟碎片目录
        docker run --rm -v "$PROJECT_DIR/dryrun":/app -w /app/user "$node_image" \
            sh -c "npm install --no-audit && npm run build"
    elif command -v npm >/dev/null 2>&1; then
        log "Docker 不可用，改用本机 npm 构建前端"
        ( cd "$PROJECT_DIR/dryrun/admin" && npm install --no-audit --no-fund && npm run build )
        ( cd "$PROJECT_DIR/dryrun/user"  && npm install --no-audit --no-fund && npm run build )
    else
        die "前端构建需要 Docker（daemon 可达）或 Node/npm，二者都没有"
    fi
    [ -f "$PROJECT_DIR/dryrun/admin/dist/index.html" ] || die "admin 前端产物缺失"
    [ -f "$PROJECT_DIR/dryrun/user/dist/index.html" ]  || die "user 前端产物缺失"
}

# ── 4. 组装镜像构建上下文 ─────────────────────────────────────────────────
assemble() {
    log "组装交付包 images/"
    local lead_ctx="$IMAGES_DIR/lead-agent"
    local mcp_ctx="$IMAGES_DIR/fin-mcp-server"
    mkdir -p "$lead_ctx/static/user" "$lead_ctx/seed" "$mcp_ctx"

    [ -f "$LEAD_JAR" ] || die "缺 lead jar: $LEAD_JAR（先去掉 --skip-build）"
    [ -f "$MCP_JAR" ]  || die "缺 fin-mcp-server jar: $MCP_JAR（先去掉 --skip-build）"
    cp -f "$LEAD_JAR" "$lead_ctx/app.jar"
    cp -f "$MCP_JAR"  "$mcp_ctx/app.jar"

    if [ "$BUILD_FRONTEND" -eq 1 ] || [ -f "$PROJECT_DIR/dryrun/admin/dist/index.html" ]; then
        [ -f "$PROJECT_DIR/dryrun/admin/dist/index.html" ] || die "admin 前端产物缺失"
        [ -f "$PROJECT_DIR/dryrun/user/dist/index.html" ]  || die "user 前端产物缺失"
        # 先清空，避免上一版 hash 资源残留进镜像
        find "$lead_ctx/static" -mindepth 1 -maxdepth 1 ! -name user -exec rm -rf {} + 2>/dev/null || true
        find "$lead_ctx/static/user" -mindepth 1 -delete 2>/dev/null || true
        cp -a "$PROJECT_DIR/dryrun/admin/dist/." "$lead_ctx/static/"
        cp -a "$PROJECT_DIR/dryrun/user/dist/."  "$lead_ctx/static/user/"
    else
        die "缺前端产物且指定了 --no-frontend——static/ 不能为空"
    fi

    # mvp-config：Dockerfile 要求构建上下文内有；与 delivery/config 单一真值对齐
    cp -f "$DELIVERY_DIR/config/mvp-config.yaml" "$lead_ctx/mvp-config.yaml"
    # 种子：FreeWritingPresetSeeder / AgentTemplateService 读 /app/seed
    rm -rf "$lead_ctx/seed"; mkdir -p "$lead_ctx/seed"
    cp -a "$PROJECT_DIR/agents/lead-agent/seed/." "$lead_ctx/seed/"

    # 体积闸：thin jar / 空 static 都会让客户机「build 成功但起不来」
    local lead_mb=$(( $(stat -c%s "$lead_ctx/app.jar") / 1024 / 1024 ))
    local mcp_mb=$(( $(stat -c%s "$mcp_ctx/app.jar") / 1024 / 1024 ))
    [ "$lead_mb" -gt 50 ] || die "lead app.jar 仅 ${lead_mb}MB，疑似非 fat jar"
    [ "$mcp_mb" -gt 10 ]  || die "fin-mcp-server app.jar 仅 ${mcp_mb}MB，疑似非 fat jar"
    [ -f "$lead_ctx/static/index.html" ] || die "static/index.html 缺失"
    [ -f "$lead_ctx/static/user/index.html" ] || die "static/user/index.html 缺失"
    [ -f "$lead_ctx/mvp-config.yaml" ] || die "mvp-config.yaml 缺失"
    [ -d "$lead_ctx/seed" ] || die "seed/ 缺失"

    log "交付包就绪："
    log "  $lead_ctx/app.jar (${lead_mb}MB) + static/ + mvp-config.yaml + seed/"
    log "  $mcp_ctx/app.jar (${mcp_mb}MB)"
    log "下一步：WORKDIR=<客户目录> ./tools/deploy/deploy-compose.sh --dry-run"
}

main() {
    cd "$PROJECT_DIR"
    log "========== 组装容器化交付包（版本 $VERSION）=========="
    if [ "$SKIP_BUILD" -eq 0 ]; then
        build_upstream
        build_jars
    else
        log "--skip-build：复用 target/ 现有产物"
    fi
    if [ "$BUILD_FRONTEND" -eq 1 ] && [ "$SKIP_BUILD" -eq 0 ]; then
        build_frontends
    fi
    assemble
    log "========== 完成 =========="
}

main "$@"
