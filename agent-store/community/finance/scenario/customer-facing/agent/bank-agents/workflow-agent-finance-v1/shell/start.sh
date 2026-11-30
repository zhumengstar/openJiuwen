#!/usr/bin/env bash
# workflow-agent-finance-v1 启动脚本（Git Bash / Linux / macOS）
# 用法:
#   ./start.sh                 # 先构建再启动
#   SKIP_BUILD=true ./start.sh # 跳过构建，直接启动已有 jar
#   PORT=18205 ./start.sh      # 指定端口
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
AGENT_DIR="$(cd "$PROJECT_DIR/.." && pwd)"
JAR="$PROJECT_DIR/target/intent-bank-workflow-agent-runtime-0.1.1.jar"

# ---------------- 可按需覆盖的配置 ----------------
MAVEN_HOME="${MAVEN_HOME:-}"
MAVEN_SETTINGS="${MAVEN_SETTINGS:-${MAVEN_HOME:+$MAVEN_HOME/conf/settings.xml}}"

export LLM_PROVIDER="${LLM_PROVIDER:-__YOUR_LLM_PROVIDER__}"
# API Key 已脱敏，请通过环境变量 LLM_API_KEY 传入
: "${LLM_API_KEY:?请先设置环境变量 LLM_API_KEY}"
export LLM_API_KEY
export LLM_API_BASE="${LLM_API_BASE:-__YOUR_BASE_URL__}"
export LLM_MODEL="${LLM_MODEL:-__YOUR_MODEL_ID__}"
export LLM_SSL_VERIFY="${LLM_SSL_VERIFY:-true}"
export WORKFLOW_AGENT_PORT="${WORKFLOW_AGENT_PORT:-${PORT:-18205}}"

SKIP_BUILD="${SKIP_BUILD:-false}"

# ---------------- 构建 ----------------
if [ "$SKIP_BUILD" != "true" ] || [ ! -f "$JAR" ]; then
    if [ -x "$MAVEN_HOME/bin/mvn" ]; then
        MVN="$MAVEN_HOME/bin/mvn"
    elif command -v mvn >/dev/null 2>&1; then
        MVN="mvn"
    else
        echo "未找到 mvn，请设置 MAVEN_HOME 或把 mvn 加入 PATH" >&2
        exit 1
    fi
    MVN_ARGS=()
    if [ -n "$MAVEN_SETTINGS" ]; then MVN_ARGS+=("-s" "$MAVEN_SETTINGS"); fi
    echo "[build] $MVN -f $AGENT_DIR/pom.xml clean package -DskipTests"
    "$MVN" "${MVN_ARGS[@]}" -f "$AGENT_DIR/pom.xml" clean package -DskipTests
fi

# ---------------- 启动 ----------------
if [ ! -f "$JAR" ]; then
    echo "未找到可执行 jar: $JAR" >&2
    exit 1
fi

JAVA_BIN="java"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA_BIN="$JAVA_HOME/bin/java"
elif ! command -v java >/dev/null 2>&1; then
    echo "未找到 java，请设置 JAVA_HOME 或把 java 加入 PATH" >&2
    exit 1
fi

if netstat -an 2>/dev/null | grep -qiE "[:.]${WORKFLOW_AGENT_PORT}[[:space:]].*listen"; then
    echo "端口 $WORKFLOW_AGENT_PORT 已被占用，请先停止旧实例，或用 PORT=其他端口 启动" >&2
    exit 1
fi

echo "[run] port=$WORKFLOW_AGENT_PORT model=$LLM_MODEL api-base=$LLM_API_BASE"
cd "$PROJECT_DIR"
exec "$JAVA_BIN" -jar "$JAR"
