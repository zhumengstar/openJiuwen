#!/usr/bin/env bash
# DFX-002 并发限流验收：一键构建 SUT + 跑验收测试。
# 用法：bash run-acceptance.sh [groups] [excludedGroups]
#   groups 默认 smoke（基础链路）；DFX-002 合入后改用 feat-dfx002 跑准入/限流用例。
set -euo pipefail
cd "$(dirname "$0")"

GROUPS="${1:-smoke}"
EXCLUDED_GROUPS="${2:-pending}"

echo "==> 1/2 构建 SUT fat jar（concurrency-agent-runtime）"
mvn -q -pl concurrency-agent-runtime -am package -DskipTests

echo "==> 2/2 跑验收测试（groups=${GROUPS}, excludedGroups=${EXCLUDED_GROUPS}）"
mvn -Pexample-acceptance -pl acceptance-tests -am test \
  -Dgroups="${GROUPS}" \
  -DexcludedGroups="${EXCLUDED_GROUPS}"

echo "==> 完成。"
