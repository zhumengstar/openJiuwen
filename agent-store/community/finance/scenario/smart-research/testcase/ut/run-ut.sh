#!/usr/bin/env bash
# run-ut.sh — smart-research 单元测试一键运行（Linux / macOS / Git Bash）
#
# 用法：
#   ./run-ut.sh                          # Java + 前端 全量
#   ./run-ut.sh java                     # 仅 Java（等价根目录 mvn test）
#   ./run-ut.sh java agents/lead-agent   # 仅单个 Java 模块
#   ./run-ut.sh frontend                 # 仅前端（admin + user 的全部 test:* 脚本）
set -euo pipefail

TARGET="${1:-all}"
MODULE="${2:-}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
echo "smart-research 根：$ROOT"

run_java() {
  local mvn_args
  if [ -n "$MODULE" ]; then mvn_args=(-pl "$MODULE" -am test); else mvn_args=(test); fi
  echo
  echo ">> mvn ${mvn_args[*]}"
  if command -v mvn >/dev/null 2>&1; then
    mvn "${mvn_args[@]}"
  else
    mvn.cmd "${mvn_args[@]}"
  fi
}

run_frontend() {
  if ! command -v node >/dev/null 2>&1; then
    echo "跳过前端：未找到 node"
    return 0
  fi
  for pkg in dryrun/admin dryrun/user; do
    [ -d "$pkg" ] || continue
    local names
    names="$(node -e "const s=require('./$pkg/package.json').scripts||{};process.stdout.write(Object.keys(s).filter(k=>k.startsWith('test:')).join(' '))")"
    [ -n "$names" ] || continue
    (
      cd "$pkg"
      if [ ! -d node_modules ]; then
        echo
        echo ">> ($pkg 缺少 node_modules) npm install"
        npm install
      fi
      for s in $names; do
        echo
        echo ">> $pkg :: npm run $s"
        npm run "$s"
      done
    )
  done
}

case "$TARGET" in
  all)      run_java; run_frontend ;;
  java)     run_java ;;
  frontend) run_frontend ;;
  *) echo "未知 Target: $TARGET（可选 all | java | frontend）"; exit 1 ;;
esac

echo
echo "完成。"
