#!/usr/bin/env bash
# 调用 workflow-agent-finance-v1 的 A2A 接口（SSE 流式），依次验证 转账/理财/余额 三个场景。
# 用法:
#   ./call-a2a.sh                       # 默认 http://127.0.0.1:18205
#   ./call-a2a.sh http://127.0.0.1:18205
set -uo pipefail

BASE="${1:-http://127.0.0.1:${WORKFLOW_AGENT_PORT:-18205}}"
export LANG=zh_CN.UTF-8 LC_ALL=zh_CN.UTF-8

send() { # $1=contextId  $2=taskId(可空)  $3=文本
    local ctx="$1" tid="$2" text="$3" task_part=""
    [ -n "$tid" ] && task_part="\"taskId\":\"$tid\","
    local body="{\"jsonrpc\":\"2.0\",\"id\":\"$RANDOM\",\"method\":\"SendStreamingMessage\",\"params\":{\"message\":{\"role\":\"ROLE_USER\",\"contextId\":\"$ctx\",$task_part\"parts\":[{\"text\":\"$text\"}]}}}"
    curl -s -N -X POST "$BASE/a2a/" \
        -H "Content-Type: application/json" \
        -H "Accept: text/event-stream" \
        --data-binary "$body" | tr -d '\r'
}

last_state() { echo "$1" | grep -o '"state":"TASK_STATE_[A-Z_]*"' | tail -1 | cut -d'"' -f4; }
task_id()    { echo "$1" | grep -o '"taskId":"[^"]*"' | head -1 | cut -d'"' -f4; }
all_text()   { echo "$1" | grep -o '"text":"[^"]*"' | cut -d'"' -f4 | tr '\n' ' '; }

assert_state() { # $1=响应  $2=期望状态  $3=标签
    local got
    got="$(last_state "$1")"
    if [ "$got" != "$2" ]; then
        echo "FAIL[$3]: got '$got' expect '$2'"
        echo "$1" | grep '^data:' || true
        exit 1
    fi
}

run_scenario() { # $1=标签  $2=首轮消息  $3=补充回复
    local ctx tid resp
    ctx="wf-$1-$(date +%s)-$RANDOM"
    echo "=== 场景: $1 ==="
    resp="$(send "$ctx" "" "$2")"
    assert_state "$resp" "TASK_STATE_INPUT_REQUIRED" "$1-提问"
    echo "  提问: $(all_text "$resp")"
    tid="$(task_id "$resp")"
    resp="$(send "$ctx" "$tid" "$3")"
    assert_state "$resp" "TASK_STATE_COMPLETED" "$1-完成"
    echo "  完成: $(all_text "$resp")"
    echo "  PASS"
}

echo "A2A endpoint: $BASE/a2a/"
run_scenario "transfer" "给客户1转账"   "100元"
run_scenario "invest"   "我想买理财产品" "理财产品1"
run_scenario "balance"  "帮我查一下账户余额" "账号1"

echo ""
echo "ALL PASS: 转账 / 理财 / 余额 三个场景全部调通"
