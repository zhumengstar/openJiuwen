#!/usr/bin/env bash
# 启动 lead-agent（编排调度中心）。端口由 LEAD_PORT 控制，默认 8080。
# DB/MinIO/LLM 全由 .env 驱动（env 变量优先级最高）。
# 部署目录由脚本位置推导（脚本位于 <DEPLOY_DIR>/scripts/），不硬编码路径。
#
# 目录约定（deploy.sh 与之一致）：
#   <DEPLOY_DIR>/lead-agent-0.2.0.jar     fat jar（deploy.sh 放置）
#   <DEPLOY_DIR>/static/                  前端静态资源（admin 在根、user 在 user/ 子目录）
#   <DEPLOY_DIR>/.env                     环境变量（服务器本地版，含真实凭证，不入仓）
#   <DEPLOY_DIR>/mvp-config.yaml          \
#   <DEPLOY_DIR>/prompt-config.yaml        | 外置配置四件（按进程工作目录解析，故必须 cd 到 DEPLOY_DIR）
#   <DEPLOY_DIR>/deepagent-prompt.md       |
#   <DEPLOY_DIR>/edd-bank-mapping.yaml    /
#   <DEPLOY_DIR>/seed/                    内置资产种子（deploy.sh 同步：自由写作 def+技能、agent-templates.json）
#   <DEPLOY_DIR>/scripts/start-lead.sh    本脚本
#   <DEPLOY_DIR>/logs/lead-agent.log      运行日志
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DEPLOY_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
# 必须切到 DEPLOY_DIR：jar 相对路径、STATIC_DIR 默认值 ./static/、
# 以及 mvp-config.yaml / prompt-config.yaml / deepagent-prompt.md 的 CWD 解析都以此为准
cd "$DEPLOY_DIR"

# 加载 .env（LLM fallback + AES + DB_URL + MINIO_* + LEAD_PORT；本地无 .env 时用环境变量）
# ⚠ 不能用 source：.env 是 compose 的 env_file 格式，不是 shell 语法——
#   ① 值里的 $VAR / $(cmd) / 反引号会被 shell 求值（密钥含 $ 就被改掉）；
#   ② CRLF 会让值尾粘上 \r：LEAD_PORT="8080\r" ⇒ -Dserver.port 非法 → 启动即退，
#      而原来的 `source ... 2>/dev/null` 又把报错吞干净，现象只有「起了但没监听」；
#   ③ 未加引号的值含空格时被 shell 二次分词。
#   此处逐行取 KEY=VALUE 字面量：去 CR、剥包裹引号、跳过注释与行内注释。
# 覆盖语义与 source 一致（.env 是端口真值，deploy.sh 的健康检查也按它算）。
load_env_file() {
  local f="$1" line k v quoted
  [ -f "$f" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    line="${line#"${line%%[![:space:]]*}"}"
    case "$line" in ''|'#'*) continue ;; esac
    line="${line#export }"
    case "$line" in *=*) ;; *) continue ;; esac
    k="${line%%=*}"; v="${line#*=}"
    k="${k//[[:space:]]/}"
    case "$k" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
    quoted=0
    case "$v" in
      \"*\") v="${v#\"}"; v="${v%\"}"; quoted=1 ;;
      \'*\') v="${v#\'}"; v="${v%\'}"; quoted=1 ;;
    esac
    # 未加引号的值：「空白 + #」之后是行内注释（compose 同规则），注释前可能留多个空格
    if [ "$quoted" -eq 0 ]; then
      v="${v%%[[:space:]]#*}"
      v="${v%"${v##*[![:space:]]}"}"
    fi
    export "$k=$v"
  done < "$f"
}
load_env_file "$DEPLOY_DIR/.env"

LEAD_PORT="${LEAD_PORT:-8080}"
LEAD_JAR_NAME="${LEAD_JAR_NAME:-lead-agent-0.2.0.jar}"

# 外置配置锚点：显式导出，避免依赖 CWD 默认值（.env 已设则以 .env 为准）
export STATIC_DIR="${STATIC_DIR:-$DEPLOY_DIR/static}"
export FRAMEWORK_DIR="${FRAMEWORK_DIR:-$DEPLOY_DIR}"
export EDD_BANK_MAPPING_PATH="${EDD_BANK_MAPPING_PATH:-$DEPLOY_DIR/edd-bank-mapping.yaml}"

# 内置资产种子锚点：FreeWritingPresetSeeder/AgentTemplateService 的 seedDir() 解析顺序
# （env SR_SEED_DIR > -Dsr.seed.dir > /app/seed 容器路径）。裸进程形态由 deploy.sh 把
# 种子同步到部署目录；不导出则回落 /app/seed（宿主上不存在）→ seeder 静默跳过 →
# 自由写作入口缺失（只打一行 INFO，界面上看不出原因）。.env 显式设了则以 .env 为准。
export SR_SEED_DIR="${SR_SEED_DIR:-$DEPLOY_DIR/seed}"

# 环回代理地址：报告引擎（ProxyLlmClient）进程内回环调自身 /api/llm/chat。
# 默认端口 8080 是历史值，若 LEAD_PORT 改成别的端口而这里不一致会打到别的进程/nginx，
# 连接无响应 → LLM 调用挂满 300s → watchdog 判「写作超时（长时间无模型输出）」。
# 必须与 LEAD_PORT 对齐，故此处派生而非依赖代码默认值（.env 显式设了则以 .env 为准）。
export LLM_PROXY_BASE="${LLM_PROXY_BASE:-http://127.0.0.1:${LEAD_PORT}}"

PID_FILE="$DEPLOY_DIR/.lead-pid"
JAR_PATH="$DEPLOY_DIR/$LEAD_JAR_NAME"

# 前置校验必须在停旧进程之前：jar / java 缺失时旧版本仍在跑，中止即为无损。
# 缺了这两道闸，java 会立刻失败退出，而脚本末尾照样打印 "started" —— 运维以为起来了。
[ -f "$JAR_PATH" ] || { echo "ERROR: lead jar 不存在: $JAR_PATH" >&2; exit 1; }
command -v java >/dev/null 2>&1 || { echo "ERROR: java 不在 PATH（需 JDK 17）" >&2; exit 1; }

# 精确杀旧进程：读 pid 文件，只杀该 pid
if [ -f "$PID_FILE" ]; then
  OLD_PID=$(cat "$PID_FILE" 2>/dev/null)
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    echo "stop old pid=$OLD_PID"
    kill "$OLD_PID" 2>/dev/null
    sleep 4
    kill -9 "$OLD_PID" 2>/dev/null
  fi
  rm -f "$PID_FILE"
fi

# 兜底：pid 文件丢失或 pid 被系统复用时，按端口找残留——但**不能**直接 fuser -k。
# 同端口上跑的可能是无关服务（实测把 8080 上的 nginx 一枪打死，journal 记 status=9/KILL）。
# 逐个核对 /proc/<pid>/cmdline 里确实是本 lead jar 才停；非本进程一律不碰，只告警。
# （mac/无 /proc 时核对必然失败 ⇒ 退化为不清理，宁可起不来也不误杀。）
if command -v fuser >/dev/null 2>&1; then
  PORT_PIDS=""
  for p in $(fuser "${LEAD_PORT}/tcp" 2>/dev/null | tr -s ' ' '\n' | grep -E '^[0-9]+$' || true); do
    if tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null | grep -qF -- "$LEAD_JAR_NAME"; then
      PORT_PIDS="$PORT_PIDS $p"
    fi
  done
  if [ -n "$PORT_PIDS" ]; then
    echo "port ${LEAD_PORT} still held by lead jar (pid:$PORT_PIDS), kill by port"
    kill -9 $PORT_PIDS 2>/dev/null
    sleep 2
  elif ss -tlnp 2>/dev/null | grep -qE "[:.]${LEAD_PORT}[[:space:]]"; then
    echo "WARN: port ${LEAD_PORT} 被非 lead 进程占用（未强行杀掉），启动可能失败" >&2
  fi
fi

mkdir -p logs
sleep 1

# setsid 脱离会话，避免 ssh 断开时 SIGHUP 杀进程。
# Git Bash / macOS / 精简容器里没有 setsid ⇒ 退回 nohup（断开 ssh 时需自行用 systemd 托管）。
# -Dserver.port 覆盖 application.yml 里硬编码的 8080
if command -v setsid >/dev/null 2>&1; then
  setsid nohup java -Dfile.encoding=UTF-8 -Dserver.port="${LEAD_PORT}" \
    -jar "$JAR_PATH" > logs/lead-agent.log 2>&1 < /dev/null &
else
  nohup java -Dfile.encoding=UTF-8 -Dserver.port="${LEAD_PORT}" \
    -jar "$JAR_PATH" > logs/lead-agent.log 2>&1 < /dev/null &
fi
NEW_PID=$!
echo "$NEW_PID" > "$PID_FILE"

# 存活校验（防假绿）：端口被占 / 依赖配置错 / jar 损坏时 JVM 会秒退，
# 只回显 $! 就打印 started，运维会认为已上线。等 3s 确认进程仍在，否则回吐日志尾部并失败退出。
sleep 3
if ! kill -0 "$NEW_PID" 2>/dev/null; then
  echo "ERROR: lead-agent 启动即退出（pid=$NEW_PID, port=${LEAD_PORT}），日志尾部：" >&2
  tail -20 logs/lead-agent.log >&2
  rm -f "$PID_FILE"
  exit 1
fi
echo "lead-agent started, pid=$NEW_PID, port=${LEAD_PORT}"
