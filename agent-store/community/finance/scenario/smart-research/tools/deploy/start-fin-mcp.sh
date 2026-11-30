#!/usr/bin/env bash
# =============================================================================
# start-fin-mcp.sh —— 构建（镜像缺失时）并启动 fin-mcp-server 检索容器（形态 B）
#
# 定位：源码构建形态下 lead 为宿主裸进程，MCP 检索服务单独容器化
#   （编排：tools/fin-mcp-server/docker-compose.mcp.yml，宿主端口 8085）。
#   检索凭证经部署目录 .env 注入（SEARCH_PROVIDER / PETAL_SEARCH_* / BOCHA_* /
#   SMARTNET_*），不入镜像。不配凭证自动降级：联网检索不可用，写作不断链。
#
# 用法：
#   tools/deploy/start-fin-mcp.sh                     # 默认部署目录 /opt/fin-framework
#   DEPLOY_DIR=/data/frc tools/deploy/start-fin-mcp.sh
#
# 镜像构建需 JDK 17 + Maven（mvn package 出 target jar 后 docker build）；
# 镜像已存在时直接 up -d，不重复构建。强制重建：先 docker rmi fin-mcp-server:<tag>。
# deploy.sh --with-mcp 即调用本脚本。
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SR_HOME="$(cd "$SCRIPT_DIR/../.." && pwd)"   # tools/deploy 上两级 = smart-research

DEPLOY_DIR="${DEPLOY_DIR:-/opt/fin-framework}"
ENV_FILE="${ENV_FILE:-$DEPLOY_DIR/.env}"
FIN_IMAGE_TAG="${FIN_IMAGE_TAG:-0.2.0}"
MCP_DIR="$SR_HOME/tools/fin-mcp-server"
COMPOSE_FILE="$MCP_DIR/docker-compose.mcp.yml"

[ -f "$ENV_FILE" ] || { echo "ERROR: .env 不存在: $ENV_FILE（先准备部署目录环境变量）"; exit 1; }
[ -f "$COMPOSE_FILE" ] || { echo "ERROR: 编排不存在: $COMPOSE_FILE"; exit 1; }
command -v docker >/dev/null 2>&1 || { echo "ERROR: Docker 未安装"; exit 1; }

# 镜像缺失才构建（构建期还需拉基础镜像 eclipse-temurin:17-jre；离线环境先 docker load）
if ! docker image inspect "fin-mcp-server:$FIN_IMAGE_TAG" >/dev/null 2>&1; then
    echo ">>> 镜像 fin-mcp-server:$FIN_IMAGE_TAG 不存在，从源码构建"
    command -v mvn >/dev/null 2>&1 || { echo "ERROR: Maven 未安装（构建镜像必需）"; exit 1; }
    ( cd "$SR_HOME" && mvn -pl tools/fin-mcp-server package -DskipTests ) \
        || { echo "ERROR: fin-mcp-server jar 构建失败"; exit 1; }
    docker build -t "fin-mcp-server:$FIN_IMAGE_TAG" "$MCP_DIR" \
        || { echo "ERROR: fin-mcp-server 镜像构建失败"; exit 1; }
fi

docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" up -d
echo "fin-mcp-server 已启动（宿主 8085；日志：docker logs -f fin-mcp-server）"
