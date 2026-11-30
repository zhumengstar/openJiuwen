#!/usr/bin/env bash
# =============================================================================
# 镜像构建链看门狗（建议 cron 每 30 分钟；跑在镜像仓所在服务器）
#
# 病根（2026-09-21 实锤）：build-push-images.sh 的 mvn 段因旧 jar 遮蔽失败，
# `-q` 下全链静默断整整一天无人发现——本看门狗把「静默断链」变成「日志+告警文件留痕」。
#
# 判据（三条同时满足才告警，防误报）：
#   1) finance tip ≠ 基线 .last-push-commit（有 push 未被成功消化：事件丢失或构建连死）
#   2) 构建锁空闲（flock -n 拿得到；正在重试/构建中不判卡死）
#   3) 该 tip 未曾告警过（状态文件防每 30 分钟刷屏；基线追平后自动清状态）
#
# 告警落点：$WORK_DIR/watchdog.log + /var/log/fin-image-build-alert.log（不可写则仅前者）。
# 处置指引：tail /var/log/fin-image-build.log 找 FATAL → 修复后重跑
#           /path/to/project/build-push-images.sh（基线只在全成功时推进，天然幂等重试）。
#
# 本文件在仓库中是源头；服务器生效副本 $WORK_DIR/image-build-watchdog.sh
# （约定同 build-push-images.sh——见 .claude/rules/auto-deploy.md；合并后同步+挂 cron）。
# git 1.8 兼容：fetch 走全 refspec（`git fetch origin`）刷新 origin/* 追踪引用，
# 不用 `git fetch origin finance`（1.8 只写 FETCH_HEAD 不更新 origin/finance）。
# =============================================================================
set -uo pipefail

WORK_DIR="${WORK_DIR:-/path/to/image-build}"
REPO_DIR="$WORK_DIR/agent-store"
BASELINE="$WORK_DIR/.last-push-commit"
LOG="$WORK_DIR/watchdog.log"
STUCK_STATE="$WORK_DIR/.watchdog-last-alert"
ALERT_FILE="${IMG_BUILD_ALERT_FILE:-/path/to/fin-image-build-alert.log}"

log(){ echo "$(date '+%F %T') [img-watchdog] $*" | tee -a "$LOG"; }

cd "$REPO_DIR" 2>/dev/null || { log "FATAL 缺 $REPO_DIR（镜像链 clone 都没了？）"; exit 0; }
git fetch origin >/dev/null 2>&1 || { log "git fetch 失败（网络？本轮跳过，下轮再判）"; exit 0; }
TIP=$(git rev-parse origin/finance 2>/dev/null) || { log "rev-parse origin/finance 失败，本轮跳过"; exit 0; }
BASE=$(cat "$BASELINE" 2>/dev/null || echo "")

# 追平=健康：清告警状态静默退出
if [ "$TIP" = "$BASE" ]; then
  rm -f "$STUCK_STATE" 2>/dev/null || true
  exit 0
fi

# 构建进行中不判卡死（与 build-push-images.sh 同一把 flock 文件锁）
exec 8>"$WORK_DIR/.lock"
if ! flock -n 8; then
  log "tip=${TIP:0:7} ≠ baseline=${BASE:0:7}，但构建正持锁，本轮跳过"
  exit 0
fi

# 同一滞留 tip 只告一次
if [ "$(cat "$STUCK_STATE" 2>/dev/null || echo "")" = "$TIP" ]; then
  exit 0
fi
echo "$TIP" > "$STUCK_STATE"

log "FATAL 镜像构建链滞留: finance tip ${TIP:0:7} 未被成功构建（基线 ${BASE:0:7}，锁空闲）"
echo "$(date '+%F %T') ALERT image-build stuck: tip=$TIP baseline=${BASE:-none}; tail /var/log/fin-image-build.log 查 FATAL，修复后重跑 $WORK_DIR/build-push-images.sh" \
  >> "$ALERT_FILE" 2>/dev/null || log "（$ALERT_FILE 不可写，告警仅落 $LOG）"
exit 0
