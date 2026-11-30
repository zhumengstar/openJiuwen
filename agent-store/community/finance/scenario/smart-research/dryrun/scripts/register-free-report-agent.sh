#!/bin/bash
# 自由写作 agent 注册到 DB（自动从 start-lead.sh 提取 DB 配置，凭据不回显）
# 用法：bash dryrun/scripts/register-free-report-agent.sh
#
# ✅ 2026-10-12 起镜像已内置启动种子化（agents/lead-agent/seed/ + FreeWritingPresetSeeder，只补缺不覆盖）：
#    新装/镜像更新环境启动即自动注册（含依赖技能 consulting-analysis），无需再跑本脚本。
#    本脚本保留给「手工重置 / 镜像未含种子」场景。
#
# ⚠ 本脚本只写 agent_definitions。注册表（agents 表）不会因此有行——要让 agent 可被路由，
#   还须再发布一次（发布入口见内部管理控制台）。
#   脚本末尾会查 agents 表并提示是否还需补发布。
set -e
cd "$(dirname "$0")/../.."  # 到 scenario/smart-research 根

# 生产写操作门禁 + 审计（FCC 第八类）：ALLOW_PROD_WRITE 默认 0（默认 dry-run）；
# 仅显式置 1 才向生产库写入。
ALLOW_PROD_WRITE="${ALLOW_PROD_WRITE:-0}"
prod_write_guard() {
  if [ "$ALLOW_PROD_WRITE" != "1" ]; then
    echo "[audit][dry-run] 跳过生产写操作：$1（ALLOW_PROD_WRITE=$ALLOW_PROD_WRITE）"
    return 1
  fi
  echo "[audit] $(date '+%Y-%m-%d %H:%M:%S') 生产写操作：$1"
  return 0
}

DEF_FILE="tools/deploy/delivery-lite/seed/free-report-agent-def.json"
if [ ! -f "$DEF_FILE" ]; then echo "❌ 找不到 $DEF_FILE"; exit 1; fi

# 从 start-lead.sh 提取 DB 配置（不打印）
START_LEAD_SH="${START_LEAD_SH:-/path/to/framework/scripts/start-lead.sh}"
source <(grep -E '^export DB_URL|^export DB_USERNAME|^export DB_PASSWORD' "$START_LEAD_SH")
if [ -z "$DB_URL" ]; then echo "❌ 未能从 start-lead.sh 提取 DB_URL"; exit 1; fi

# ⚠ 解析必须**锚定在开头**：非锚定的 `.*/([^/?]+).*` 是贪婪的，会匹配到查询串里
#   `serverTimezone=Asia/Shanghai` 的最后一个 `/`，把库名解析成 `Shanghai`。
HOST=$(echo "$DB_URL" | sed -E 's|^jdbc:mysql://([^:/]+).*|\1|')
DB=$(echo "$DB_URL" | sed -E 's|^jdbc:mysql://[^/]*/([^?]*).*|\1|')

# ⚠ MySQL 容器名**不要写死**：写死容器名会误连到其它业务库的容器（该容器不发布 3306，
#   实跑报 `ERROR 1045 Access denied for user '__YOUR_DB_USER__'@'__YOUR_DB_HOST__'`）。
#   改为自动探测「发布 3306 的那个容器」，仍可用 `MYSQL_CONTAINER=<名字>` 覆盖。
#   （末尾 `|| true` 必需：`set -e` 下管道失败会让赋值命令非零退出，抢在下面的友好报错之前。）
MYSQL_CONTAINER="${MYSQL_CONTAINER:-$(docker ps --format '{{.Names}} {{.Ports}}' 2>/dev/null \
  | grep -E '0\.0\.0\.0:3306->' | head -1 | awk '{print $1}' || true)}"
if [ -z "$MYSQL_CONTAINER" ]; then
  echo "❌ 探测不到发布 3306 的容器——用 MYSQL_CONTAINER=<容器名> 显式指定"; exit 1
fi
echo "→ MySQL 容器：$MYSQL_CONTAINER"

# 读 agent-def JSON 并转义单引号（SQL 字符串安全）
DEF_JSON=$(python3 -c "import json; print(json.dumps(json.load(open('$DEF_FILE',encoding='utf-8')),ensure_ascii=False).replace('\\\\','\\\\\\\\').replace(\"'\",\"''\"))")

echo "→ 注册自由写作 agent 到 $DB@$HOST (agent_id=free_report_v1)"

# INSERT IGNORE（已存在则跳过）
if prod_write_guard "INSERT INTO agent_definitions (agent_id=free_report_v1) @ $DB@$HOST"; then
docker exec -i -e MYSQL_PWD="$DB_PASSWORD" "$MYSQL_CONTAINER" mysql -h"$HOST" -u"$DB_USERNAME" "$DB" -e "
INSERT IGNORE INTO agent_definitions (id, agent_id, agent_name, report_type, definition_json, status, version, created_by, created_at, updated_at)
VALUES ('free-report-v1', 'free_report_v1', '自由写作', 'free-report', '$DEF_JSON', 'published', 1, 'admin', NOW(), NOW());
" 2>&1 | grep -v "Using a password" || true
fi

# 核对：def 落库
echo "→ 核对 agent_definitions:"
docker exec -i -e MYSQL_PWD="$DB_PASSWORD" "$MYSQL_CONTAINER" mysql -h"$HOST" -u"$DB_USERNAME" "$DB" -e "
SELECT agent_id, status, report_type, LENGTH(definition_json) AS json_len FROM agent_definitions WHERE agent_id='free_report_v1';
" 2>&1 | grep -v "Using a password"

# 核对：注册表。空 = 还须补发布，否则路由选不到该 agent
echo "→ 核对 agents 注册表（空则须补 publish）:"
REG=$(docker exec -i -e MYSQL_PWD="$DB_PASSWORD" "$MYSQL_CONTAINER" mysql -h"$HOST" -u"$DB_USERNAME" "$DB" -N -e "
SELECT COUNT(*) FROM agents WHERE agent_id='free_report_v1';
" 2>&1 | grep -v "Using a password" | tr -d '[:space:]')
if [ "$REG" = "0" ]; then
  echo "⚠ agents 表无 free_report_v1 —— 还须发布一次，路由才选得到："
  echo "   发布操作请通过内部管理控制台执行（需管理员权限）。"
else
  echo "✅ agents 表已有 free_report_v1（$REG 行），路由可达"
fi
