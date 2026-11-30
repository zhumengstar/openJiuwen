#!/usr/bin/env bash
#
# Local end-to-end runbook for the travel-assistant multi-agent demo
# (agentcore-ext-studio-dsl-multiagent-demo).
#
# One Spring Boot process (port 18190, DEMO_PORT override) serves the
# HierarchicalAgentGroup over /a2a (openjiuwen A2A 变体 SendMessage /
# SendStreamingMessage). The group is a controller member (LLM intent
# recognition → workflows / child-agent handoff) plus two specialists:
#   travel-main (ControllerMemberAgent)
#     ├─ greeting → wf-assist (通用咨询)
#     ├─ 分类4   → wf-hotel-booking (questioner 参数追问 → interrupt/resume)
#     ├─ 分类5   → flight-query (机票查询子 Agent)
#     └─ 分类6   → trip-change (退改签子 Agent)
#
# Two modes:
#   real     — LLM_API_KEY set (sourced from demo/.env when present): GLM /
#              OpenAI-compatible calls, loose assertions (frame/log level).
#   scripted — no key: keyword intent router + fixed phrases, strong assertions
#              on the 【离线降级·脚本话术】 marker.
#
# Usage:
#   ./scripts/local-e2e.sh               # build if needed, run all scenarios
#   SKIP_BUILD=1 ./scripts/local-e2e.sh  # reuse existing jar
#
# Prerequisites: Java 17, agent-service-app:0.1.2 + agent-service-adapters-
# agentcore:0.1.2 + agent-core-java:0.1.15 in the local Maven repository,
# agent-core-ext-studio-dsl:0.1.1 installed from this repo.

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

PORT="${DEMO_PORT:-18190}"
HEALTH_TIMEOUT_SECONDS="${HEALTH_TIMEOUT_SECONDS:-90}"
# 单次 A2A 请求上限（real 模式 LLM 链路 + 300s 帧超时，网络半开时也要能失败而不是挂死）
REQUEST_TIMEOUT_SECONDS="${REQUEST_TIMEOUT_SECONDS:-300}"
JAR_FILE="$MODULE_DIR/target/agentcore-ext-studio-dsl-multiagent-demo-0.1.2.jar"
# agent-core-java 的 logback.xml 把运行日志写到 ${LOG_HOME}/run/run.log（LOG_HOME 默认 logs，
# 相对进程工作目录），不是 target/demo.log —— 脚本在 demo 目录下启动 java，故固定此路径。
LOG_FILE="$MODULE_DIR/logs/run/run.log"
A2A_URL="http://127.0.0.1:${PORT}/a2a"

if [ -n "${LLM_API_KEY:-}" ]; then
  MODE=real
else
  MODE=scripted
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
  # 固定进程工作目录（logback 的 LOG_HOME 相对 cwd 解析 → logs/run/run.log），
  # 并清空旧运行日志，保证本次断言的日志都是本轮的
  cd "$MODULE_DIR" || exit 1
  : >"$LOG_FILE" 2>/dev/null || true
  java -jar "$JAR_FILE" --server.port="$PORT" >/dev/null 2>&1 &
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
  if echo "$body" | grep -q "$pattern"; then
    echo "    PASS: $label contains '$pattern'"
    return 0
  fi
  echo "    FAIL: $label expected to contain '$pattern'" >&2
  echo "    body: $(echo "$body" | head -c 800)" >&2
  return 1
}

assert_not_contains() {
  local label="$1" body="$2" pattern="$3"
  if echo "$body" | grep -q "$pattern"; then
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

# 从非流式 A2A 响应提取 task id（36 位 UUID）
extract_task_id() {
  echo "$1" | grep -o '"task":{"id":"[^"]*"' | head -1 | grep -o '"[0-9a-f-]\{36\}"' | tr -d '"' || true
}

# 从流式 SSE 响应提取任务 id（statusUpdate 事件的 taskId）
extract_task_id_sse() {
  echo "$1" | grep -o '"statusUpdate":{"taskId":"[^"]*"' | head -1 | grep -o '"[0-9a-f-]\{36\}"' | tr -d '"' || true
}

main() {
  echo "==> 差旅助手多 Agent demo 端到端验收 (mode=$MODE)"
  build_if_needed
  start_process
  wait_for_health

  echo
  echo "==================== 场景1: 本地工作流（问候 → wf-assist） ===================="
  r1=$(send_a2a_sse "conv-greet" "你好，介绍一下你能做什么")
  assert_contains "s1-completed" "$r1" "TASK_STATE_COMPLETED"
  assert_not_contains "s1-no-error" "$r1" "TASK_STATE_FAILED"
  assert_log_contains "s1-controller-started" "Selected main agent: travel-main"
  if [ "$MODE" = "scripted" ]; then
    # 断言渲染答案而非查询回显：'我是差旅助手' 只出现在 wf-assist 的脚本化话术中，
    # 不会出现在 workflow_end 回显的原始 query 里（C3）。
    assert_contains "s1-scripted-answer" "$r1" "我是差旅助手"
  fi

  echo
  echo "==================== 场景2: 转交子 Agent（机票查询） ===================="
  r2=$(send_a2a_sse "conv-flight" "帮我查一下北京到上海的机票")
  assert_contains "s2-completed" "$r2" "TASK_STATE_COMPLETED"
  assert_not_contains "s2-no-error" "$r2" "TASK_STATE_FAILED"
  if [ "$MODE" = "scripted" ]; then
    # scripted 确定性：关键词路由必转交 flight-query
    assert_log_contains "s2-handoff-log" "Handoff from travel-main to flight-query"
    assert_contains "s2-scripted-child-answer" "$r2" "机票查询"
  else
    # real 模式 LLM 分类不稳定：只要求任务完成且无 error（分类到本地工作流也算合法）
    echo "    INFO: s2 real-mode — handoff 日志不断言（LLM 可能直接本地回答）"
  fi

  echo
  echo "==================== 场景3: 参数追问 + 中断恢复（两轮） ===================="
  # 第一轮：酒店预订工作流被 Questioner 挂起 → 中断，保存状态（无 error 终态）
  r3a=$(send_a2a "conv-hotel" "帮我订一间北京的酒店")
  assert_not_contains "s3-r1-no-failed" "$r3a" "TASK_STATE_FAILED"
  task_id=$(extract_task_id "$r3a")
  if [ -n "$task_id" ]; then
    echo "    INFO: s3 taskId=$task_id (r1, 中断挂起)"
  else
    echo "    INFO: s3 no taskId extracted from non-streaming r1 (interrupt path may differ)"
  fi
  # 第二轮：同 contextId（GroupStateStore 恢复中断状态）→ 工作流完成预订确认
  r3b=$(send_a2a_sse "conv-hotel" "下周三入住，住两晚")
  assert_contains "s3-r2-completed" "$r3b" "TASK_STATE_COMPLETED"
  assert_not_contains "s3-r2-no-error" "$r3b" "TASK_STATE_FAILED"
  if [ "$MODE" = "scripted" ]; then
    assert_log_contains "s3-resume" "Resuming interrupted agent"
    # 断言渲染答案而非查询回显：'已受理您的酒店预订' 只出现在酒店预订的脚本化话术中，
    # 原 '下周三' 是假阳性（命中 workflow_end 回显的 query"下周三入住，住两晚"）（C3）。
    assert_contains "s3-scripted-booking-answer" "$r3b" "已受理您的酒店预订"
  else
    # real 模式：恢复日志可能带不同措辞，只要求第二轮完成
    echo "    INFO: s3 real-mode — resume 日志不断言（LLM 分类路径可能不同）"
  fi

  echo
  echo "==================== 场景4: 子 Agent 退回重路由 ===================="
  # flight-query 黑名单命中（退订）→ 14000 退回 travel-main → 重新识别
  r4=$(send_a2a_sse "conv-bounce" "帮我查一下北京到上海的机票，退订的话怎么办")
  if [ "$MODE" = "scripted" ]; then
    # scripted 确定性：flight-query 弹回 → 循环 → 控制循环超限 error 帧收敛
    assert_log_contains "s4-bounce-back" "Handoff from flight-query to travel-main"
    assert_contains "s4-finished" "$r4" "maximum agent calls"
  else
    # real 模式：允许 LLM 直接分类到退改签或防环兜底，只需无 error 终态
    assert_not_contains "s4-no-failed" "$r4" "TASK_STATE_FAILED"
  fi

  echo
  echo "==================== 场景5: 流式 + 非流式双入口 ===================="
  r5a=$(send_a2a "conv-dual" "帮我查一下北京到上海的机票")
  assert_contains "s5-nonstream-completed" "$r5a" "TASK_STATE_COMPLETED"
  r5b=$(send_a2a_sse "conv-dual" "帮我查一下北京到上海的机票")
  assert_contains "s5-stream-completed" "$r5b" "TASK_STATE_COMPLETED"

  if [ "$MODE" = "scripted" ]; then
    echo
    echo "==================== 场景6: 无密钥降级模式（仅 scripted 执行） ===================="
    r6a=$(send_a2a_sse "conv-degraded" "帮我查北京到上海的机票")
    assert_contains "s6-degraded-marker" "$r6a" "离线降级"
    assert_log_contains "s6-degraded-mode-log" "LLM mode: scripted/degraded"
  else
    echo
    echo "==================== 场景6: SKIP（real 模式不执行降级断言） ===================="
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
