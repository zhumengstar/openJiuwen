#!/usr/bin/env bash
#
# Local end-to-end runbook for the controller-IR demo
# (agentcore-ext-studio-dsl-controller-ir-demo).
#
# One Spring Boot process (port 18191, DEMO_PORT override) assembles the
# HierarchicalAgentGroup from the offline IR bundle at startup (FEAT-031 §7:
# StudioIrSdk.loadAgentGroupResult + BundleControllerIrSource, env model overlay)
# and serves it over /a2a (openjiuwen A2A 变体 SendMessage / SendStreamingMessage).
#   controller-ir (ControllerMemberAgent)
#     ├─ 手机银行-闲聊工作流     (LLM 闲聊)
#     ├─ 手机银行-理财-功能完善提示工作流 (loop + QA)
#     └─ 手机银行-贷款-功能完善提示工作流 (loop + QA)
#
# Three modes:
#   real     — LLM_API_KEY set (sourced from demo/.env when present): GLM /
#              OpenAI-compatible calls, loose assertions (frame/log level).
#              Redis 必配（studio-dsl 统一 Redis 装配，EDPA 同源）：本脚本保证
#              REDIS_HOST:REDIS_PORT（默认 127.0.0.1:6379）可达——已可达则复用（远程/自备
#              实例，如 agent-studio deploy 的 infra redis），否则拉起本地 docker 容器。
#   nokey    — no key: the demo must FAIL FAST at startup with the LLM_API_KEY
#              guidance (demo contract: IR workflows are fixed LLM nodes, no
#              scripted fallback; assembly-time requireResolved would also fail).
#              Deterministic assertion on the startup log instead of a run.
#              不触碰 Redis（装配期 fail-fast 退出，运行期 Redis 未被使用）。
#   no-redis — REDIS_MODE=none 显式指定，或 real 期望下 Redis 探测+拉起均失败
#              （自动降级）：demo 启动/装配不受影响（Jedis 懒连接），但首个 A2A
#              请求必须以 Redis 连接错误快速失败——HTTP 500 空体 + 服务端日志稳定
#              特征（Redis get failed: Failed to connect to）。确定性契约，不发
#              LLM 流量；进程参数强制 middleware.redis 指向不可达端点，环境里有
#              无 Redis 均成立。
#
# Usage:
#   ./scripts/local-e2e.sh               # build if needed, run all scenarios
#   SKIP_BUILD=1 ./scripts/local-e2e.sh  # reuse existing jar
#
# Prerequisites: Java 17, agent-service-app:0.1.3 + agent-service-adapters-
# agentcore:0.1.3 + agent-core-java:0.1.16 in the local Maven repository,
# agent-core-ext-studio-dsl:0.1.2 installed from this repo (含 §7 控制器 IR 装配).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

# 从 demo 目录 .env 加载 LLM 参数（LLM_API_KEY / LLM_BASE_URL / LLM_MODEL）——
# .env 已被根 .gitignore 忽略，密钥只存在于本机。
if [ -f "$MODULE_DIR/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  source "$MODULE_DIR/.env"
  set +a
fi

PORT="${DEMO_PORT:-18191}"
HEALTH_TIMEOUT_SECONDS="${HEALTH_TIMEOUT_SECONDS:-90}"
# 单次 A2A 请求上限（real 模式 LLM 链路 + 300s 帧超时，网络半开时也要能失败而不是挂死）
REQUEST_TIMEOUT_SECONDS="${REQUEST_TIMEOUT_SECONDS:-300}"
# Redis（real 模式必配，studio-dsl 统一 Redis 装配）：默认本机 6379；REDIS_HOST 指向远程
# 实例（如 agent-studio deploy 的 infra redis）时只探测不自建。REDIS_IMAGE 仅在需要
# 新建本地容器时使用（默认复用本地已有的 redis:7-alpine，避免拉取网络）。
# REDIS_MODE=none 显式选择 no-redis 契约（不探测不拉起）；real 期望下探测+拉起失败
# 时自动降级 no-redis。
REDIS_MODE="${REDIS_MODE:-}"
if [ -n "$REDIS_MODE" ] && [ "$REDIS_MODE" != "none" ]; then
  echo "WARN: REDIS_MODE=${REDIS_MODE} 未识别（仅支持 none），按默认（real 期望）处理" >&2
fi
REDIS_HOST="${REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_CONTAINER="${REDIS_CONTAINER:-a2a-redis}"
REDIS_IMAGE="${REDIS_IMAGE:-redis:7-alpine}"
REDIS_STARTUP_TIMEOUT_SECONDS="${REDIS_STARTUP_TIMEOUT_SECONDS:-30}"
JAR_FILE="$MODULE_DIR/target/agentcore-ext-studio-dsl-controller-ir-demo-0.1.3.jar"
# agent-core-java 的 logback.xml 把运行日志写到 ${LOG_HOME}/run/run.log（LOG_HOME 默认 logs，
# 相对进程工作目录），不是 target/demo.log —— 脚本在 demo 目录下启动 java，故固定此路径。
LOG_FILE="$MODULE_DIR/logs/run/run.log"
A2A_URL="http://127.0.0.1:${PORT}/a2a"

# 代码节点执行环境（对应 DemoSandboxSupport）：local 默认；sandbox 时要求沙箱服务可达配置。
CODE_EXEC_ENV="${DEMO_CODE_EXEC_ENV:-local}"
case "$CODE_EXEC_ENV" in
  local) ;;
  sandbox)
    if [ -z "${SECURITY_SANDBOX_SERVER:-}" ]; then
      echo "ERROR: DEMO_CODE_EXEC_ENV=sandbox 需要设置 SECURITY_SANDBOX_SERVER" >&2
      exit 1
    fi
    ;;
  *)
    echo "ERROR: 不支持的 DEMO_CODE_EXEC_ENV=$CODE_EXEC_ENV（仅 local|sandbox）" >&2
    exit 1
    ;;
esac
export DEMO_CODE_EXEC_ENV="$CODE_EXEC_ENV"

# 模式判定（优先级）：无 LLM_API_KEY → nokey（fail-fast 契约）；REDIS_MODE=none →
# no-redis（显式）；否则 real 期望（main 里 ensure_redis 失败时降级 no-redis）。
if [ -z "${LLM_API_KEY:-}" ]; then
  MODE=nokey
elif [ "$REDIS_MODE" = "none" ]; then
  MODE=no-redis
else
  MODE=real
fi

PIDS=()

cleanup() {
  echo
  echo "==> Stopping processes: ${PIDS[*]:-<none>}"
  for pid in "${PIDS[@]:-}"; do
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
    fi
  done
  PIDS=()
  wait 2>/dev/null || true
}
trap cleanup EXIT

# TCP 可达性探测（bash 内建 /dev/tcp + timeout 兜底：远程不可路由主机不挂到
# 内核 SYN 重试；本机 Connection refused 即时返回不受影响。端口可达对 Redis 足够，
# PING 语义由首个业务请求覆盖）
probe_tcp() {
  local host="$1" port="$2"
  timeout "${PROBE_TIMEOUT_SECONDS:-3}" bash -c '(exec 3<>/dev/tcp/$1/$2)' _ "$host" "$port" 2>/dev/null
}

# Redis 保障（real 模式必配）：已可达则复用；本机默认端点不可达则拉起 docker 容器
# （已存在则 start，否则 run REDIS_IMAGE）；REDIS_HOST 指向远程实例时只探测不自建。
# 返回码：0 = Redis 就绪（复用/拉起）；1 = 不可用（原因已打印）——调用方（main）
# 据此决定跑 real 场景或降级 no-redis 契约，不在本函数内退出。
ensure_redis() {
  if probe_tcp "$REDIS_HOST" "$REDIS_PORT"; then
    echo "==> Redis ready: ${REDIS_HOST}:${REDIS_PORT} (reused)"
    return 0
  fi
  if [ "$REDIS_HOST" != "127.0.0.1" ] && [ "$REDIS_HOST" != "localhost" ]; then
    echo "==> Redis unavailable: ${REDIS_HOST}:${REDIS_PORT} 不可达（REDIS_HOST 指向远程实例，不自动拉起）"
    return 1
  fi
  if ! command -v docker >/dev/null 2>&1; then
    echo "==> Redis unavailable: 本机 ${REDIS_HOST}:${REDIS_PORT} 无监听且 docker 不可用"
    echo "    （可启动 Redis——如 agent-studio deploy/deploy.sh 的 infra redis——或经 REDIS_HOST/REDIS_PORT 指向已就绪实例）"
    return 1
  fi
  if docker ps -a --format '{{.Names}}' 2>/dev/null | grep -qx "$REDIS_CONTAINER"; then
    echo "==> Starting docker container: $REDIS_CONTAINER"
    docker start "$REDIS_CONTAINER" >/dev/null
  else
    echo "==> Creating docker container: $REDIS_CONTAINER (image=$REDIS_IMAGE, port=$REDIS_PORT)"
    docker run -d --name "$REDIS_CONTAINER" -p "${REDIS_PORT}:6379" "$REDIS_IMAGE" >/dev/null
  fi
  local deadline=$(( $(date +%s) + REDIS_STARTUP_TIMEOUT_SECONDS ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if probe_tcp "$REDIS_HOST" "$REDIS_PORT"; then
      echo "==> Redis ready: ${REDIS_HOST}:${REDIS_PORT} (docker container $REDIS_CONTAINER)"
      return 0
    fi
    sleep 1
  done
  echo "==> Redis unavailable: 容器已拉起但 ${REDIS_HOST}:${REDIS_PORT} 在 ${REDIS_STARTUP_TIMEOUT_SECONDS}s 内未就绪"
  docker logs "$REDIS_CONTAINER" 2>/dev/null | tail -10 || true
  return 1
}

build_if_needed() {
  if [ "${SKIP_BUILD:-0}" = "1" ]; then
    echo "==> SKIP_BUILD=1, using existing jar"
    return
  fi
  echo "==> Building jar: $JAR_FILE"
  (cd "$MODULE_DIR" && mvn -q clean package -DskipTests)
}

start_process() {
  echo "==> Starting demo (port=$PORT, mode=$MODE)"
  # 清理占用端口的旧进程：否则新实例绑定失败但健康探测打到旧实例，
  # 断言可能全跑在旧代码/旧模式上，且旧实例不在 cleanup 的 PIDS 里。
  local old_pids=""
  if command -v lsof >/dev/null 2>&1; then
    old_pids=$(lsof -t -i ":$PORT" 2>/dev/null || true)
  elif command -v fuser >/dev/null 2>&1; then
    old_pids=$(fuser "$PORT/tcp" 2>/dev/null || true)
  fi
  if [ -n "$old_pids" ]; then
    echo "    killing stale process(es) on port $PORT: $old_pids"
    # shellcheck disable=SC2086
    kill $old_pids 2>/dev/null || true
    sleep 1
  fi
  # no-redis 模式（含 DEGRADED 降级后的终值 MODE）强制 middleware.redis 指向不可达
  # 端点（127.0.0.1:1，Connection refused 即时失败）——契约断言不依赖环境 Redis 状态
  # （如 REDIS_HOST 指向远程实例但本机仍有可达 Redis），与 nokey 模式「.env 移开
  # 保证无 key」同款确定性来源。
  local java_args=()
  if [ "$MODE" = "no-redis" ]; then
    java_args+=(
      --openjiuwen.service.middleware.redis.default.host=127.0.0.1
      --openjiuwen.service.middleware.redis.default.port=1
    )
  fi
  # 固定进程工作目录（logback 的 LOG_HOME 相对 cwd 解析 → logs/run/run.log），
  # 并清空旧运行日志，保证本次断言的日志都是本轮的
  cd "$MODULE_DIR" || exit 1
  : >"$LOG_FILE" 2>/dev/null || true
  java -jar "$JAR_FILE" --server.port="$PORT" ${java_args[@]+"${java_args[@]}"} >/dev/null 2>&1 &
  local pid=$!
  PIDS+=("$pid")
  echo "    pid=$pid log=$LOG_FILE"
}

# 就绪探测：/v1/query 缺参数应返回 400，证明 servlet 与运行时链路已就绪
# （handoff demo 同款约定；不同版本可能 405，同样视为已就绪）。
wait_for_health() {
  local deadline=$(( $(date +%s) + HEALTH_TIMEOUT_SECONDS ))
  printf "    health:"
  while [ "$(date +%s)" -lt "$deadline" ]; do
    local status
    status=$(curl -s --max-time 5 -o /dev/null -w "%{http_code}" -X POST "http://127.0.0.1:${PORT}/v1/query" \
      -H "Content-Type: application/json" -d '{}' 2>/dev/null || echo 000)
    if [ "$status" = "400" ] || [ "$status" = "405" ] || [ "$status" = "200" ]; then
      echo " UP (port $PORT, /v1/query → $status)"
      return 0
    fi
    printf "."
    sleep 1
  done
  echo " TIMEOUT"
  echo "ERROR: demo did not become healthy on port $PORT" >&2
  tail -30 "$LOG_FILE" 2>/dev/null || true
  return 1
}

# A2A JSON-RPC（openjiuwen 变体：SendMessage、ROLE_USER、TextPart）。
# JSON-RPC id 用数值，避免干扰从响应里提取字符串形态的 task id。
a2a_body() {
  local context_id="$1" text="$2" method="${3:-SendMessage}"
  printf '{"jsonrpc":"2.0","id":%d,"method":"%s","params":{"message":{"role":"ROLE_USER","contextId":"%s","parts":[{"text":"%s"}]}}}' \
    "$((RANDOM % 900 + 100))" "$method" "$context_id" "$text"
}

send_a2a() {
  local context_id="$1" text="$2"
  curl -s --max-time "$REQUEST_TIMEOUT_SECONDS" -X POST "$A2A_URL" -H "Content-Type: application/json" \
    -d "$(a2a_body "$context_id" "$text")" || true
}

send_a2a_sse() {
  local context_id="$1" text="$2"
  curl -s -N --max-time "$REQUEST_TIMEOUT_SECONDS" -X POST "$A2A_URL" -H "Content-Type: application/json" \
    -H "Accept: text/event-stream" \
    -d "$(a2a_body "$context_id" "$text" SendStreamingMessage)" || true
}

assert_contains() {
  local label="$1" body="$2" pattern="$3"
  # 用 here-string 而非管道：管道 + grep -q 早退会让 echo 吃 SIGPIPE，
  # 在 set -o pipefail 下断言恒失败（大响应体实测，2026-09-22）
  if grep -q "$pattern" <<<"$body"; then
    echo "    PASS: $label contains '$pattern'"
    return 0
  fi
  echo "    FAIL: $label expected to contain '$pattern'" >&2
  echo "    body: $(echo "$body" | head -c 800)" >&2
  return 1
}

assert_not_contains() {
  local label="$1" body="$2" pattern="$3"
  if grep -q "$pattern" <<<"$body"; then
    echo "    FAIL: $label expected NOT to contain '$pattern'" >&2
    echo "    body: $(echo "$body" | head -c 800)" >&2
    return 1
  fi
  echo "    PASS: $label does not contain '$pattern'"
}

assert_log_contains() {
  local label="$1" pattern="$2"
  if grep -q "$pattern" "$LOG_FILE" 2>/dev/null; then
    echo "    PASS: $label log contains '$pattern'"
    return 0
  fi
  echo "    FAIL: $label log expected to contain '$pattern'" >&2
  return 1
}

assert_log_not_contains() {
  local label="$1" pattern="$2"
  if grep -q "$pattern" "$LOG_FILE" 2>/dev/null; then
    echo "    FAIL: $label log expected NOT to contain '$pattern'" >&2
    return 1
  fi
  echo "    PASS: $label log does not contain '$pattern'"
}

# nokey 模式：启动必须快速失败（装配期 requireLlm 抛错 → Spring 上下文失败退出），
# 日志携带 LLM_API_KEY 指引。进程退出码非 0 是期望行为，不需要健康探测。
wait_for_exit_with_guidance() {
  local pid="$1"
  local deadline=$(( $(date +%s) + HEALTH_TIMEOUT_SECONDS ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if ! kill -0 "$pid" 2>/dev/null; then
      break
    fi
    sleep 1
  done
  if kill -0 "$pid" 2>/dev/null; then
    echo "ERROR: nokey 模式下进程未在时限内退出（应装配期失败）" >&2
    return 1
  fi
  assert_log_contains "nokey-fail-fast" "LLM_API_KEY"
}

# no-redis 模式（与 nokey 对称的确定性契约）：Jedis 懒连接——demo 启动与 IR 装配
# 不受影响；但首个 A2A 请求必须以 Redis 连接错误快速失败（A2A task store /
# 工作流运行期统一实例不可达），不挂死、无 LLM 流量。实测形态（2026-10-07）：
# HTTP 500 空体，服务端日志 a2a-sdk InternalError「Redis get failed: Failed to
# connect to …」（host:port 随配置变化，断言子串不含）+ 任务 FAILED 排空。
run_no_redis_contract() {
  wait_for_health
  # 装配完成断言：Redis 不可达不影响 LLM 侧装配（懒连接），先证明这一点
  assert_log_contains "nr-assembly" "controller IR 装配完成: root=71abe847-30b8-4bd2-a150-b52c006e93f9"

  # 首个 A2A 请求：A2A task store 在编排入口即取 Redis → 快速失败
  local status
  status=$(curl -s -N --max-time "$REQUEST_TIMEOUT_SECONDS" -o /dev/null -w "%{http_code}" \
    -X POST "$A2A_URL" -H "Content-Type: application/json" -H "Accept: text/event-stream" \
    -d "$(a2a_body "irconv-noredis" "你好，介绍一下手机银行" SendStreamingMessage)" 2>/dev/null || echo 000)
  if [ "$status" = "500" ]; then
    echo "    PASS: nr-request-fail-fast http status 500"
  else
    echo "    FAIL: nr-request-fail-fast expected http 500, got $status" >&2
    return 1
  fi
  # 服务端日志稳定特征（dispatcherServlet 请求线程同步写，留 1s 刷盘余量）
  sleep 1
  assert_log_contains "nr-redis-error" "Redis get failed: Failed to connect to"
  assert_log_contains "nr-task-failed" "eventQueue drained after FAILED"
}

main() {
  echo "==> controller-IR demo 端到端验收 (mode=$MODE)"
  build_if_needed
  # Redis 是 real 模式硬依赖（IR 工作流运行期 ConversationVals/Questioner/KB 经
  # StudioDslRedisAccess 取统一实例）；nokey 装配期 fail-fast 不触碰 Redis，
  # no-redis 由 REDIS_MODE=none 显式指定或此处降级，均不探测不拉起。
  if [ "$MODE" = "real" ]; then
    if ! ensure_redis; then
      MODE=no-redis
      echo "==> DEGRADED: 期望 real 模式但 Redis 未就绪（原因见上），降级为 no-redis fail-fast 契约断言"
    fi
  fi
  start_process

  if [ "$MODE" = "nokey" ]; then
    echo
    echo "==================== 无密钥 fail-fast 契约（确定性） ===================="
    wait_for_exit_with_guidance "${PIDS[-1]}"
    echo
    echo "==> All scenarios passed (mode=$MODE). Log: $LOG_FILE"
    return 0
  fi

  if [ "$MODE" = "no-redis" ]; then
    echo
    echo "==================== 无 Redis fail-fast 契约（确定性） ===================="
    run_no_redis_contract
    echo
    echo "==> All scenarios passed (mode=$MODE). Log: $LOG_FILE"
    return 0
  fi

  wait_for_health
  assert_log_contains "s0-assembly" "controller IR 装配完成: root=71abe847-30b8-4bd2-a150-b52c006e93f9"
  if [ "$CODE_EXEC_ENV" = "sandbox" ]; then
    assert_log_contains "s0-sandbox-installed" "studio-dsl sandbox executor installed"
  fi

  # IR 语义：各业务工作流 action_after_completion=WaitUserInput —— 每轮工作流执行后
  # 控制器都会等待用户输入（TASK_STATE_INPUT_REQUIRED），不是一次请求即 COMPLETED。
  # 断言契约：工作流真实执行（workflow_name 帧）、闲聊工作流返回非空 LLM 答案、
  # 无内部执行错误（控制器流式执行失败 / loop 引擎报错）、最终 INPUT_REQUIRED。

  echo
  echo "==================== 场景1: 问候（闲聊工作流，LLM 答案非空） ===================="
  r1=$(send_a2a_sse "irconv-greet" "你好，介绍一下手机银行")
  assert_contains "s1-workflow-ran" "$r1" "shoujiyinhang-xianliaogongzuoliu"
  assert_contains "s1-answer-nonempty" "$r1" '"answer": *"[^" ]'
  assert_contains "s1-input-required" "$r1" "TASK_STATE_INPUT_REQUIRED"
  assert_not_contains "s1-no-error" "$r1" "TASK_STATE_FAILED"
  assert_not_contains "s1-no-internal-error" "$r1" "控制器流式执行失败"

  echo
  echo "==================== 场景2: 理财功能咨询（理财工作流，loop） ===================="
  r2=$(send_a2a_sse "irconv-licai" "手机银行理财功能怎么用")
  # real 模式 LLM 分类不保证命中具体工作流（分类到其它手机银行工作流也合法）——
  # 只断言任意业务工作流真实执行（workflow_name 帧，前缀 shoujiyinhang）
  assert_contains "s2-workflow-ran" "$r2" '"workflow_name":"shoujiyinhang'
  assert_contains "s2-input-required" "$r2" "TASK_STATE_INPUT_REQUIRED"
  assert_not_contains "s2-no-error" "$r2" "TASK_STATE_FAILED"
  assert_not_contains "s2-no-internal-error" "$r2" "控制器流式执行失败"

  echo
  echo "==================== 场景3: 贷款功能咨询（贷款工作流，loop） ===================="
  r3=$(send_a2a_sse "irconv-daikuan" "我想了解一下手机银行贷款")
  assert_contains "s3-workflow-ran" "$r3" '"workflow_name":"shoujiyinhang'
  assert_contains "s3-input-required" "$r3" "TASK_STATE_INPUT_REQUIRED"
  assert_not_contains "s3-no-error" "$r3" "TASK_STATE_FAILED"
  assert_not_contains "s3-no-internal-error" "$r3" "控制器流式执行失败"

  echo
  echo "==================== 场景4: 中断恢复（同 contextId 第二轮） ===================="
  r4a=$(send_a2a_sse "irconv-resume" "手机银行理财功能怎么用")
  assert_contains "s4-r1-input-required" "$r4a" "TASK_STATE_INPUT_REQUIRED"
  assert_not_contains "s4-r1-no-internal-error" "$r4a" "控制器流式执行失败"
  r4b=$(send_a2a_sse "irconv-resume" "我想了解定期存款")
  assert_contains "s4-r2-workflow-ran" "$r4b" '"workflow_name":"shoujiyinhang'
  assert_contains "s4-r2-input-required" "$r4b" "TASK_STATE_INPUT_REQUIRED"
  assert_not_contains "s4-r2-no-error" "$r4b" "TASK_STATE_FAILED"
  assert_not_contains "s4-r2-no-internal-error" "$r4b" "控制器流式执行失败"

  echo
  echo "==================== 场景5: 流式 + 非流式双入口 ===================="
  # 非流式（batch）：中断映射为终态 OutputSchema —— 任务态是 COMPLETED；
  # 流式：中断透传为 INPUT_REQUIRED。两者都不得带内部执行错误帧。
  r5a=$(send_a2a "irconv-dual" "你好")
  assert_contains "s5-nonstream-completed" "$r5a" "TASK_STATE_COMPLETED"
  assert_not_contains "s5-nonstream-internal-error" "$r5a" "控制器流式执行失败"
  r5b=$(send_a2a_sse "irconv-dual" "你好")
  assert_contains "s5-stream-input-required" "$r5b" "TASK_STATE_INPUT_REQUIRED"
  assert_not_contains "s5-stream-internal-error" "$r5b" "控制器流式执行失败"

  if [ "$CODE_EXEC_ENV" = "sandbox" ]; then
    assert_log_not_contains "sandbox-no-local-fallback" "falling back to local execution"
  fi

  echo
  echo "==> All scenarios passed (mode=$MODE). Log: $LOG_FILE"
}

FAILED=0
# 注意：main 不能在条件上下文（if ! main）中调用——那样 set -e 对整个函数体失效，
# 任何 assert_* 失败都会静默继续并恒退出 0。直接调用，失败即由 set -e 中止。
main
FAILED=$?
cleanup
trap - EXIT
if [ "$FAILED" = "1" ]; then
  echo "==> E2E FAILED (mode=$MODE)" >&2
  exit 1
fi
