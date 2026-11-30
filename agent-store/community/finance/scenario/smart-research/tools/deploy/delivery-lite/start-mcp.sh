#!/bin/sh
# =============================================================================
# fin-mcp-server 启动脚本（检索能力聚合进程）
#
# ⚠️ 参考示例 —— 可替换为 systemd / 自研 supervisor / 容器编排。
#    本脚本只做三件事：载入 .env、定位 jar、启动。不含任何环境特定的路径/地址。
# =============================================================================
set -e
cd "$(dirname "$0")"

if [ ! -f .env ]; then
    echo "❌ 缺少 .env —— 先执行: cp .env.example .env 并填真值" >&2
    exit 1
fi
set -a; . ./.env; set +a

JAR=$(ls lib/fin-mcp-server-*.jar 2>/dev/null | head -1)
if [ -z "$JAR" ]; then
    echo "❌ lib/ 下找不到 fin-mcp-server-*.jar" >&2
    exit 1
fi

PORT=${MCP_PORT:-8085}
echo "[start-mcp] jar=$JAR port=$PORT"
# 按机器规格调堆（默认值适合 4C8G 起）。日志建议同时落文件便于排障。
exec java ${JAVA_OPTS:-} -jar "$JAR" --server.port="$PORT"
