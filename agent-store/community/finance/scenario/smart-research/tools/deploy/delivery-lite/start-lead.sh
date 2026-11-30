#!/bin/sh
# =============================================================================
# lead-agent 启动脚本（主进程：受理 + 编排 + 写作引擎 + 模型网关 + 检索注入）
#
# ⚠️ 参考示例 —— 可替换为 systemd / 自研 supervisor / 容器编排。
#    本脚本只做三件事：载入 .env、定位 jar、启动。不含任何环境特定的路径/地址。
#
# ⚠️ 启动顺序：先 start-mcp.sh（fin-mcp-server），再本脚本。
#    虽然 lead 启动不阻塞于检索进程，但先起检索进程可让首启种子化的
#    web-search-petal / web-search-smartnet 立即可用。
# =============================================================================
set -e
cd "$(dirname "$0")"

if [ ! -f .env ]; then
    echo "❌ 缺少 .env —— 先执行: cp .env.example .env 并填真值" >&2
    exit 1
fi
set -a; . ./.env; set +a

JAR=$(ls lib/lead-agent-*.jar 2>/dev/null | head -1)
if [ -z "$JAR" ]; then
    echo "❌ lib/ 下找不到 lead-agent-*.jar" >&2
    exit 1
fi

# 建表：应用启动时会自动执客户置 schema.sql（CREATE TABLE IF NOT EXISTS，幂等）。
# 若要改走 DBA 流程，先手工执行：  mysql ... < schema.sql
PORT=${LEAD_PORT:-8080}
echo "[start-lead] jar=$JAR port=$PORT"
exec java ${JAVA_OPTS:-} -jar "$JAR" --server.port="$PORT"
