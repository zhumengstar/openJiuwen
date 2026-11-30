#!/usr/bin/env bash
# 封装 示例环境 现行手工拉取镜像更新流程：pull → retag → up → health → 自动 E2E
# 用法:
#   bash update-from-registry.sh              # 默认 dry-run：仅打印将执行的 docker 命令
#   bash update-from-registry.sh --apply      # 真正执行写操作（pull/retag/up），需二次确认
#   bash update-from-registry.sh [服务名...]   # 默认 fin-lead-agent
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# ---- 可配置 ----
REGISTRY="${REGISTRY:?export REGISTRY=__YOUR_IP_ADDRESS__:__YOUR_PORT__（IP 不入仓）}"
DEPLOY_DIR="${DEPLOY_DIR:-/path/to/project}"
COMPOSE_PROJECT="${COMPOSE_PROJECT:-fin-framework-test}"
COMPOSE_FILE="${COMPOSE_FILE:-docker-compose.test.yml}"
E2E_RUNNER="${E2E_RUNNER:-$SCRIPT_DIR/run_e2e.sh}"
E2E_SUITE="${E2E_SUITE:-lite}"
SKIP_E2E="${SKIP_E2E:-0}"

log(){ echo "[$(date '+%F %T')] $*"; }
warn(){ log "WARN: $*"; }
die(){ log "FATAL: $*"; exit 1; }

# ---- 0. 参数解析：默认 dry-run，仅 --apply 才执行写操作 ----
APPLY=0
SERVICES=()
for a in "$@"; do
  case "$a" in
    --apply) APPLY=1 ;;
    *) SERVICES+=("$a") ;;
  esac
done

# ---- 1. 默认服务 ----
if [ ${#SERVICES[@]} -eq 0 ]; then
  SERVICES=("fin-lead-agent")  # report-rating 已随批2退役删除，不再默认拉取
fi

# ---- 目标环境白名单/存在性校验（防误指向真实环境）----
case "$DEPLOY_DIR" in
  ""|"/"|".") die "DEPLOY_DIR 非法（=$DEPLOY_DIR），拒绝在根/当前目录执行" ;;
esac
case "$COMPOSE_PROJECT" in
  *test*|*dev*|*staging*) : ;;
  *) die "COMPOSE_PROJECT 非测试/预发环境（=$COMPOSE_PROJECT），白名单需含 test/dev/staging" ;;
esac
command -v docker >/dev/null || die "docker 不可用"

# ---- 写操作门禁：默认 dry-run，显式 --apply 才真正执行 ----
if [ "$APPLY" -eq 1 ]; then
  log "⚠️  即将对 $DEPLOY_DIR（project=$COMPOSE_PROJECT）执行写操作（pull / retag / up -d --force-recreate）"
  if [ -t 0 ]; then
    read -r -p "确认执行？输入 yes 继续: " _ans
    [ "$_ans" = "yes" ] || die "已取消（未二次确认）"
  else
    [ "${UPDATE_CONFIRM:-}" = "yes" ] || die "非交互环境需显式 UPDATE_CONFIRM=yes 二次确认"
  fi
else
  log "默认 dry-run：仅打印将执行的 docker 命令，加 --apply 才执行"
fi

# 执行壳：dry-run 只打印，--apply 才真正执行
run_docker(){ if [ "$APPLY" -eq 1 ]; then docker "$@"; else log "  [dry-run] docker $*"; return 0; fi; }
run_compose(){ if [ "$APPLY" -eq 1 ]; then docker compose "$@"; else log "  [dry-run] docker compose $*"; return 0; fi; }

# ---- 2. 拉取 + retag ----
for svc in "${SERVICES[@]}"; do
  log "pull $REGISTRY/$svc:latest ..."
  run_docker pull "$REGISTRY/$svc:latest"
  run_docker tag "$REGISTRY/$svc:latest" "$svc:test"
  log "  ✓ $svc retag :test"
done

# ---- 3. up ----
COMPOSE_ARGS=(-p "$COMPOSE_PROJECT" -f "$DEPLOY_DIR/$COMPOSE_FILE")
if [ "$APPLY" -eq 1 ]; then
  [ -d "$DEPLOY_DIR" ] || die "DEPLOY_DIR 不存在: $DEPLOY_DIR"
  cd "$DEPLOY_DIR"
else
  log "  [dry-run] cd $DEPLOY_DIR"
fi
log "docker compose up -d --force-recreate ${SERVICES[*]} ..."
run_compose "${COMPOSE_ARGS[@]}" up -d --force-recreate "${SERVICES[@]}"

# dry-run：到此为止，不触碰健康检查与 E2E
if [ "$APPLY" -eq 0 ]; then
  log "=== dry-run 结束：以上为将执行的计划，加 --apply 才真正执行 ==="
  exit 0
fi

# ---- 4. 健康检查（复用 deploy-docker.sh 的逻辑）----
log "健康检查（lead-agent 8080 HTTP 200，最多 ~120s）..."
i=0; code="000"
while [ "$i" -lt 24 ]; do
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 http://127.0.0.1:8080/ || true)
  [ "$code" = "200" ] && break
  sleep 5; i=$((i+1))
done
log "lead HTTP 状态: $code"
[ "$code" = "200" ] || { warn "lead HTTP 120s 内未就绪，不跑 E2E"; exit 1; }

# ---- 5. 自动触发 E2E ----
if [ "$SKIP_E2E" != "1" ] && [ -n "$E2E_RUNNER" ] && [ -f "$E2E_RUNNER" ]; then
  log "step_e2e: E2E 冒烟开始（suite=$E2E_SUITE）"
  bash "$E2E_RUNNER" "$E2E_SUITE"
else
  log "跳过 E2E（SKIP_E2E=$SKIP_E2E 或 run_e2e.sh 不可用）"
fi
