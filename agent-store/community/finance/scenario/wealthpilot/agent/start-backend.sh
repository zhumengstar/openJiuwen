#!/bin/bash
# WealthPilot-java 本地启动脚本（独立发布版：凭证/技能/前端全部来自本仓库）。
# 安全约定：本文件不得出现任何明文 token —— 凭证统一从仓库根 .env 读取，
# 模板见 .env.example（内含逐项注释）。
set -euo pipefail

# 仓库根自定位（发布包里脚本与 skills/、mcp/、frontend/ 同级）
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# JDK/Maven：不硬编码机器特定安装路径。Dry-run 只做变量装配、不启动构建，无需 JDK/Maven；
# 正常启动要求 JAVA_HOME 已指向 JDK 17 且 mvn 在 PATH 中，缺失时明确报错指引。
if [[ "${WEALTHPILOT_START_DRY_RUN:-0}" != "1" ]]; then
  if [[ -z "${JAVA_HOME:-}" ]]; then
    echo "未设置 JAVA_HOME：请先 export JAVA_HOME 指向 JDK 17 安装目录（如 /path/to/jdk-17）" >&2
    exit 1
  fi
  export PATH="$JAVA_HOME/bin:$PATH"
  command -v mvn >/dev/null 2>&1 || {
    echo "未找到 mvn：请安装 Maven 并将其 bin 目录加入 PATH" >&2
    exit 1
  }
fi

ENV_FILE="${WEALTHPILOT_ENV_FILE:-$ROOT/.env}"
if [[ ! -f "$ENV_FILE" ]]; then
  echo "缺少凭证文件: $ENV_FILE（可 cp .env.example .env 后填写，或用 WEALTHPILOT_ENV_FILE 指定其它路径）" >&2
  exit 1
fi

# 从 .env 读取（仅导出，不回显值）；变量缺失视为空而非错误（|| true 兜住 grep 无匹配 + pipefail）
load_env() { grep -E "^$1=" "$ENV_FILE" | head -1 | cut -d= -f2- || true; }

export WEALTHPILOT_LLM_BASE_URL="${WEALTHPILOT_LLM_BASE_URL:-$(load_env WEALTHPILOT_LLM_BASE_URL)}"
export WEALTHPILOT_LLM_TOKEN="${WEALTHPILOT_LLM_TOKEN:-$(load_env WEALTHPILOT_LLM_TOKEN)}"
# WEALTHPILOT_API_TOKEN 是前端鉴权 token：.env 未提供时回落 change-me-in-env
# —— 与前端 api.ts 的默认值一致。
# 警告：.env 里的 WEALTH_API_TOKEN 是 Bank CRM 数据面凭证（仅 wealth-mcp rest 数据源消费），
# 严禁挪用为前端鉴权 token：否则前端默认 token 全站 401，且会诱使把 CRM 生产凭证打进前端 bundle 泄漏。
export WEALTHPILOT_API_TOKEN="${WEALTHPILOT_API_TOKEN:-$(load_env WEALTHPILOT_API_TOKEN)}"
export WEALTHPILOT_API_TOKEN="${WEALTHPILOT_API_TOKEN:-change-me-in-env}"
# 模型名走 application.yml 默认（主模型 / 初印象模型），如需覆盖在外部 export：
#   WEALTHPILOT_LLM_MODEL / WEALTHPILOT_LLM_IMPRESSION_MODEL

if [[ -z "$WEALTHPILOT_LLM_TOKEN" ]]; then
  echo "凭证不完整：请检查 $ENV_FILE 中的 WEALTHPILOT_LLM_TOKEN（WEALTHPILOT_API_TOKEN 缺失时自动回落默认值，与前端一致）" >&2
  exit 1
fi

# Dry-run（供 StartBackendScriptTest 回归测试）：只做变量装配并输出 yes/no 判定后退出，
# 不启动 mvn，且绝不回显任何 token 值。
if [[ "${WEALTHPILOT_START_DRY_RUN:-0}" == "1" ]]; then
  if [[ -n "$(load_env WEALTH_API_TOKEN)" && "$WEALTHPILOT_API_TOKEN" == "$(load_env WEALTH_API_TOKEN)" ]]; then
    echo "DRYRUN api-token-equals-crm-token=yes"
  else
    echo "DRYRUN api-token-equals-crm-token=no"
  fi
  if [[ "$WEALTHPILOT_API_TOKEN" == "change-me-in-env" ]]; then
    echo "DRYRUN api-token-is-default=yes"
  else
    echo "DRYRUN api-token-is-default=no"
  fi
  if [[ -n "$WEALTHPILOT_LLM_TOKEN" && "$WEALTHPILOT_LLM_TOKEN" == "$(load_env WEALTHPILOT_LLM_TOKEN)" ]]; then
    echo "DRYRUN llm-token-from-env-file=yes"
  else
    echo "DRYRUN llm-token-from-env-file=no"
  fi
  exit 0
fi

# 技能/前端目录注入绝对路径（免疫 spring-boot:run 与 java -jar 的 CWD 分歧）
# 技能真源在 workshop 组合包（场景侧 skills/*.ref.yaml 仅引用声明）：
# 发布包优先用内嵌 skills/（make-release.sh 从 workshop 拷贝），开发仓直接加载 workshop 真源
if [[ -z "${WEALTHPILOT_SKILLS_DIR:-}" ]]; then
  if [[ -d "$ROOT/skills" ]]; then
    export WEALTHPILOT_SKILLS_DIR="$ROOT/skills"
  else
    export WEALTHPILOT_SKILLS_DIR="$ROOT/../../../workshop/skills/wealthpilot"
  fi
fi
if [[ -d "$ROOT/frontend/dist" ]]; then
  export WEALTHPILOT_FRONTEND_DIST="${WEALTHPILOT_FRONTEND_DIST:-$ROOT/frontend/dist}"
fi

cd "$ROOT"
if [[ "${WEALTHPILOT_RUN_MODE:-dev}" == "jar" ]]; then
  # jar 模式（发布包用）：直接跑已构建的 fat jar，不依赖 Maven
  JAR="$(ls "$ROOT"/wealthpilot-boot*.jar "$ROOT"/wealthpilot-boot/target/wealthpilot-boot*.jar 2>/dev/null | head -1 || true)"
  if [[ -z "$JAR" ]]; then
    echo "未找到 jar：先在仓库根执行 mvn -q package -DskipTests" >&2
    exit 1
  fi
  mkdir -p "$ROOT/data" "$ROOT/logs" # SQLite 不自建父目录
  exec java -jar "$JAR"
fi
mvn install -DskipTests -q
exec mvn -pl wealthpilot-boot spring-boot:run -DskipTests
