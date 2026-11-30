#!/bin/bash
# ============================================================
# DryRun 一键部署脚本
# 用法：
#   ./deploy.sh all       # 构建 + 启动（首次部署用）
#   ./deploy.sh build     # 仅构建镜像
#   ./deploy.sh start     # 仅启动容器（需先 build）
#   ./deploy.sh stop      # 停止并删除容器
#   ./deploy.sh restart   # 重启容器（不重新构建）
#   ./deploy.sh rebuild   # 重新构建镜像并启动
#   ./deploy.sh status    # 查看容器状态
#   ./deploy.sh logs [f|b]  # 查看日志（f=前端，b=后端，默认两者）
# ============================================================
set -euo pipefail

# ---------- 路径与脚本定位 ----------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DRYRUN_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ENV_FILE="$SCRIPT_DIR/.env"

# ---------- help 不依赖 .env ----------
ACTION="${1:-help}"
if [ "$ACTION" = "help" ] || [ "$ACTION" = "-h" ] || [ "$ACTION" = "--help" ]; then
    cat <<EOF
用法：$0 <action>

动作：
  all        构建 + 启动（首次部署用）
  build      仅构建镜像
  start      仅启动容器（需先 build）
  stop       停止并删除容器
  restart    重启容器（不重新构建）
  rebuild    重新构建镜像并启动
  status     查看容器状态
  logs [f|b] 查看日志（f=前端，b=后端，默认两者）

配置：编辑 $SCRIPT_DIR/.env（模板：.env.example）
EOF
    exit 0
fi

# ---------- 加载 .env ----------
if [ ! -f "$ENV_FILE" ]; then
    echo "[ERROR] 未找到 .env 文件：$ENV_FILE"
    echo "        请先执行：cp .env.example .env，并编辑填入实际值"
    exit 1
fi
set -a
# shellcheck disable=SC1090
source "$ENV_FILE"
set +a

# ---------- 校验必填变量 ----------
REQUIRED_VARS=(SERVER_IP FRONTEND_PORT FRONTEND_HTML_HOST_PATH FRONTEND_IMAGE_NAME \
               FRONTEND_IMAGE_TAG FRONTEND_CONTAINER_NAME BACKEND_PORT \
               BACKEND_CONTAINER_NAME BACKEND_IMAGE_NAME BACKEND_IMAGE_TAG \
               AGENT_BASE_URL AGENT_TOKEN)
for v in "${REQUIRED_VARS[@]}"; do
    if [ -z "${!v:-}" ]; then
        echo "[ERROR] .env 中缺少必填变量：$v"
        exit 1
    fi
done

# ---------- BACKEND_HOST：留空则自动探测 docker0 网桥网关 ----------
# 默认 docker bridge 网络下，容器内回访宿主机公网 IP 不通（hairpin NAT 未配置），
# 应填 docker0 网桥网关 IP（默认 __YOUR_IP_ADDRESS__，但用户自定义 --bip 或自定义 bridge 网段时会变）。
# .env 里 BACKEND_HOST 留空 → 这里自动探测；如需指定（如 --network host 模式用 SERVER_IP）则在 .env 显式填入。
if [ -z "${BACKEND_HOST:-}" ]; then
    BACKEND_HOST="$(ip -4 addr show docker0 2>/dev/null | grep -oP 'inet \K[\d.]+' | head -1)"
    if [ -z "$BACKEND_HOST" ]; then
        echo "[ERROR] BACKEND_HOST 未配置，且自动探测 docker0 网桥网关失败"
        echo "        请在 .env 中手动设置 BACKEND_HOST（docker0 网桥网关 IP，默认 __YOUR_IP_ADDRESS__）"
        exit 1
    fi
    echo "[INFO] 自动探测 BACKEND_HOST=$BACKEND_HOST (docker0 网桥网关)"
fi

# ---------- 识别 CPU 架构（仅提示，不加到镜像名/容器名）----------
ARCH="$(uname -m)"
case "$ARCH" in
    x86_64)
        ARCH_SUFFIX="x86"
        ;;
    aarch64|arm64)
        ARCH_SUFFIX="arm64"
        ;;
    *)
        echo "[ERROR] 不支持的 CPU 架构：$ARCH（仅支持 x86_64 / aarch64）"
        exit 1
        ;;
esac
echo "[INFO] 检测到架构：$ARCH（镜像名不加架构后缀，按当前架构构建）"

# ---------- 派生变量 ----------
FRONTEND_IMAGE="${FRONTEND_IMAGE_NAME}:${FRONTEND_IMAGE_TAG}"
BACKEND_IMAGE="${BACKEND_IMAGE_NAME}:${BACKEND_IMAGE_TAG}"
FRONTEND_CONTAINER="${FRONTEND_CONTAINER_NAME}"
BACKEND_CONTAINER="${BACKEND_CONTAINER_NAME}"

FRONTEND_DOCKERFILE_DIR="$DRYRUN_DIR/frontend"
BACKEND_DOCKERFILE_DIR="$DRYRUN_DIR/backend"

# 运行时生成的 nginx 配置（替换占位符后）
NGINX_CONF_GENERATED="$SCRIPT_DIR/default.conf.generated"

# 运行时生成的 bank-frontend.js（替换示例语音识别占位符后，仅当 VOICE_* 已配置时生成）
BANK_FRONTEND_JS_GENERATED="$SCRIPT_DIR/bank-frontend.js.generated"

# ---------- 函数：渲染 nginx 配置 ----------
render_nginx_conf() {
    local template="$FRONTEND_DOCKERFILE_DIR/default.conf"
    if [ ! -f "$template" ]; then
        echo "[ERROR] nginx 配置模板不存在：$template"
        exit 1
    fi
    # 用 sed 替换占位符 ${VAR}
    sed \
        -e "s|\${SERVER_IP}|${SERVER_IP}|g" \
        -e "s|\${BACKEND_HOST}|${BACKEND_HOST}|g" \
        -e "s|\${BACKEND_PORT}|${BACKEND_PORT}|g" \
        "$template" > "$NGINX_CONF_GENERATED"
    echo "[INFO] nginx 配置已生成：$NGINX_CONF_GENERATED"
    echo "       server_name=${SERVER_IP}, proxy_pass=http://${BACKEND_HOST}:${BACKEND_PORT}/"
}

# ---------- 函数：渲染 bank-frontend.js（注入示例语音识别凭证）----------
render_bank_frontend_js() {
    local template="$FRONTEND_HTML_HOST_PATH/src/bank-frontend.js"
    if [ ! -f "$template" ]; then
        echo "[WARN] 前端 bank-frontend.js 不存在：$template，跳过示例语音识别凭证注入"
        return 0
    fi

    # 4 个示例语音识别变量全部非空才替换；任一为空则跳过（前端语音功能不可用，但其他功能正常）
    if [ -z "${VOICE_APP_ID:-}" ] || [ -z "${VOICE_ACCESS_KEY_ID:-}" ] \
       || [ -z "${VOICE_ACCESS_KEY_SECRET:-}" ] || [ -z "${VOICE_HOST:-}" ]; then
        echo "[WARN] VOICE_* 变量未全部配置，跳过示例语音识别凭证注入（前端语音功能不可用）"
        echo "       如需启用，请在 .env 中填 VOICE_APP_ID / VOICE_ACCESS_KEY_ID / VOICE_ACCESS_KEY_SECRET / VOICE_HOST"
        return 0
    fi

    # sed 替换 4 个占位符（用 | 作分隔符，避免值含 / 时冲突）
    sed \
        -e "s|__YOUR_APP_ID__|${VOICE_APP_ID}|g" \
        -e "s|__YOUR_ACCESS_KEY_ID__|${VOICE_ACCESS_KEY_ID}|g" \
        -e "s|__YOUR_SECRET_KEY__|${VOICE_ACCESS_KEY_SECRET}|g" \
        -e "s|__YOUR_IP_ADDRESS__|${VOICE_HOST}|g" \
        "$template" > "$BANK_FRONTEND_JS_GENERATED"
    echo "[INFO] bank-frontend.js 已生成（注入示例语音识别凭证）：$BANK_FRONTEND_JS_GENERATED"
}

# ---------- 函数：构建镜像 ----------
build_images() {
    echo "============================================================"
    echo "  构建前端镜像：$FRONTEND_IMAGE"
    echo "============================================================"
    docker build -t "$FRONTEND_IMAGE" -f "$FRONTEND_DOCKERFILE_DIR/Dockerfile" "$FRONTEND_DOCKERFILE_DIR"

    echo ""
    echo "============================================================"
    echo "  构建后端镜像：$BACKEND_IMAGE"
    echo "============================================================"
    docker build -t "$BACKEND_IMAGE" -f "$BACKEND_DOCKERFILE_DIR/Dockerfile" "$BACKEND_DOCKERFILE_DIR"

    echo ""
    echo "[OK] 镜像构建完成"
    docker images | grep -E "${FRONTEND_IMAGE_NAME}|${BACKEND_IMAGE_NAME}" || true
}

# ---------- 函数：启动前端容器 ----------
start_frontend() {
    echo "============================================================"
    echo "  启动前端容器：$FRONTEND_CONTAINER"
    echo "============================================================"
    render_nginx_conf
    render_bank_frontend_js

    # 校验 html 目录存在
    if [ ! -d "$FRONTEND_HTML_HOST_PATH" ]; then
        echo "[ERROR] 前端 html 目录不存在：$FRONTEND_HTML_HOST_PATH"
        echo "        请在 .env 中设置 FRONTEND_HTML_HOST_PATH 为实际路径"
        exit 1
    fi

    # 若容器已存在，先移除
    if docker ps -a --format '{{.Names}}' | grep -q "^${FRONTEND_CONTAINER}$"; then
        echo "[INFO] 容器 $FRONTEND_CONTAINER 已存在，先移除"
        docker rm -f "$FRONTEND_CONTAINER" >/dev/null
    fi

    # 基础挂载：html 目录 + nginx 配置
    local mount_args=(
        -v "$FRONTEND_HTML_HOST_PATH:/usr/share/nginx/html:ro"
        -v "$NGINX_CONF_GENERATED:/etc/nginx/conf.d/default.conf:ro"
    )

    # 若示例语音识别凭证已生成，单文件覆盖挂载 bank-frontend.js
    if [ -f "$BANK_FRONTEND_JS_GENERATED" ]; then
        mount_args+=(-v "$BANK_FRONTEND_JS_GENERATED:/usr/share/nginx/html/src/bank-frontend.js:ro")
    fi

    # 若配置了真实 mock 数据文件，单文件覆盖挂载 local-data.js
    if [ -n "${LOCAL_DATA_HOST_PATH:-}" ]; then
        if [ ! -f "$LOCAL_DATA_HOST_PATH" ]; then
            echo "[ERROR] LOCAL_DATA_HOST_PATH 指向的文件不存在：$LOCAL_DATA_HOST_PATH"
            exit 1
        fi
        mount_args+=(-v "$LOCAL_DATA_HOST_PATH:/usr/share/nginx/html/local-data.js:ro")
        echo "[INFO] 覆盖挂载真实 mock 数据：$LOCAL_DATA_HOST_PATH"
    fi

    docker run -d \
        "${mount_args[@]}" \
        -p "${FRONTEND_PORT}:80/tcp" \
        --name "$FRONTEND_CONTAINER" \
        "$FRONTEND_IMAGE"

    echo "[OK] 前端容器已启动"
    echo "     访问地址：http://${SERVER_IP}:${FRONTEND_PORT}"
    if [ -f "$BANK_FRONTEND_JS_GENERATED" ]; then
        echo "     示例语音：已注入凭证"
    else
        echo "     示例语音：未注入凭证（VOICE_* 未配置）"
    fi
    if [ -n "${LOCAL_DATA_HOST_PATH:-}" ]; then
        echo "     Mock 数据：已覆盖为真实数据"
    else
        echo "     Mock 数据：使用仓库示例值"
    fi
}

# ---------- 函数：启动后端容器 ----------
start_backend() {
    echo "============================================================"
    echo "  启动后端容器：$BACKEND_CONTAINER"
    echo "============================================================"

    # 若容器已存在，先移除
    if docker ps -a --format '{{.Names}}' | grep -q "^${BACKEND_CONTAINER}$"; then
        echo "[INFO] 容器 $BACKEND_CONTAINER 已存在，先移除"
        docker rm -f "$BACKEND_CONTAINER" >/dev/null
    fi

    docker run -d \
        -p "${BACKEND_PORT}:${BACKEND_PORT}/tcp" \
        -e "AGENT_BASE_URL=${AGENT_BASE_URL}" \
        -e "AGENT_TOKEN=${AGENT_TOKEN}" \
        -e "SERVICE_PORT=${BACKEND_PORT}" \
        -e "PYTHONUNBUFFERED=1" \
        --name "$BACKEND_CONTAINER" \
        "$BACKEND_IMAGE"

    echo "[OK] 后端容器已启动"
    echo "     健康检查：http://${SERVER_IP}:${BACKEND_PORT}/health"
}

# ---------- 函数：停止容器 ----------
stop_containers() {
    echo "============================================================"
    echo "  停止并删除容器"
    echo "============================================================"
    for c in "$FRONTEND_CONTAINER" "$BACKEND_CONTAINER"; do
        if docker ps -a --format '{{.Names}}' | grep -q "^${c}$"; then
            echo "[INFO] 停止并删除：$c"
            docker rm -f "$c" >/dev/null
        else
            echo "[SKIP] 容器不存在：$c"
        fi
    done
}

# ---------- 函数：查看状态 ----------
show_status() {
    echo "============================================================"
    echo "  容器状态"
    echo "============================================================"
    docker ps -a \
        --filter "name=^${FRONTEND_CONTAINER_NAME}$" \
        --filter "name=^${BACKEND_CONTAINER_NAME}$" \
        --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}\t{{.Image}}" 2>/dev/null || \
    docker ps -a | grep -E "${FRONTEND_CONTAINER_NAME}|${BACKEND_CONTAINER_NAME}" || \
    echo "[INFO] 无相关容器"
}

# ---------- 函数：查看日志 ----------
show_logs() {
    local target="${1:-all}"
    case "$target" in
        f|frontend)
            docker logs -f --tail 100 "$FRONTEND_CONTAINER"
            ;;
        b|backend)
            docker logs -f --tail 100 "$BACKEND_CONTAINER"
            ;;
        *)
            echo "===== 后端日志 ($BACKEND_CONTAINER) ====="
            docker logs --tail 50 "$BACKEND_CONTAINER" 2>&1 || echo "[WARN] 后端容器不存在"
            echo ""
            echo "===== 前端日志 ($FRONTEND_CONTAINER) ====="
            docker logs --tail 50 "$FRONTEND_CONTAINER" 2>&1 || echo "[WARN] 前端容器不存在"
            ;;
    esac
}

# ---------- 主入口 ----------
case "$ACTION" in
    all)
        build_images
        echo ""
        start_backend
        echo ""
        start_frontend
        echo ""
        show_status
        ;;
    build)
        build_images
        ;;
    start)
        start_backend
        echo ""
        start_frontend
        echo ""
        show_status
        ;;
    stop)
        stop_containers
        ;;
    restart)
        stop_containers
        echo ""
        start_backend
        echo ""
        start_frontend
        echo ""
        show_status
        ;;
    rebuild)
        stop_containers
        echo ""
        build_images
        echo ""
        start_backend
        echo ""
        start_frontend
        echo ""
        show_status
        ;;
    status)
        show_status
        ;;
    logs)
        show_logs "${2:-all}"
        ;;
    *)
        echo "[ERROR] 未知动作：$ACTION"
        echo "        执行 $0 help 查看用法"
        exit 1
        ;;
esac
