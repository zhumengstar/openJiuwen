#!/usr/bin/env bash
# gen-fragment-run.sh —— writing 碎片自动生成统一运行脚本（fragment-autogen C5）
#
# 用法：
#   gen-fragment-run.sh --agent <agentId> [--def-hash <h>]   # 即时单生成（webhook 触发，async）
#   gen-fragment-run.sh [--skip-lock-wait]                   # cron 全量扫（无参，15 分钟兜底）
#
# 流程：等锁（stale 清理复用 webhook-handler 逻辑）→ mysql 拉 published 定义（TO_BASE64 防 JSON 换行破坏 TSV，
#       凭据提取仿 register-edd-agent.sh）→ docker node 跑 gen-fragment.mjs（生成器内置 tsc 校验 + quarantine）
#       → 有生成则 FORCE_USER=1 bash deploy.sh（统一构建源）→ user dist 未更新则自愈回滚本次生成目录并重试一次。
#
# 幂等：生成器按 defHash+tplHash 跳过未变；失败按 defHash 写 .gen-state/<agentId>.failed 退避标记
#      （同 defHash 不再重试，定义变更即新哈希自动解除——吸收方案"10 分钟退避"且杜绝坏定义 15 分钟死循环）。
# 退出码：0 = 成功/无动作/跳过；1 = 致命错误（DB 不可达等）。
# 日志：/path/to/project/logs/smart-research-deploy.log（与 deploy.sh 同一文件）。
set -euo pipefail

# ========== 配置（与 deploy.sh / webhook-handler.sh 对齐） ==========
REPO_ROOT="${REPO_ROOT:-/path/to/project}"
DRYRUN_DIR="${REPO_ROOT}/community/finance/scenario/smart-research/dryrun"
DEPLOY_SCRIPT="${DRYRUN_DIR}/scripts/deploy.sh"
STATIC_DIR="${STATIC_DIR:-/path/to/framework/static}"           # deploy.sh: LEAD_DEPLOY_DIR/static，user dist 在 $STATIC_DIR/user
START_LEAD="${START_LEAD:-/path/to/framework/scripts/start-lead.sh}"
MYSQL_CONTAINER="mysql"                     # agent_definitions 所在库=发布宿主机 3306 的 mysql 容器（lead 连的库）
                                          # 注意不是其它业务库容器（那些库无 smart_research 用户）
NODE_IMAGE="node:18-alpine"
LOG_FILE="/path/to/project/logs/smart-research-deploy.log"
LOCK_FILE="/tmp/smart-research-deploy.lock"
LOCK_STALE_AGE=600     # 与 webhook-handler.sh 一致：锁 ≥600s 视为崩溃残留
LOCK_WAIT_MAX=900      # 即时模式等锁上限 15 分钟
LOCK_WAIT_INTERVAL=10
STATE_DIR="${DRYRUN_DIR}/.gen-state"             # 失败退避标记（untracked）
TMP_WORK="${DRYRUN_DIR}/.gen-tmp"                # 生成器同款临时目录（挂进容器传 config）
SLUG_RE='^[a-z][a-z0-9-]{1,38}$'

log() {
    local msg="[$(date '+%Y-%m-%d %H:%M:%S')] [gen-fragment] $*"
    echo "$msg"
    echo "$msg" >> "$LOG_FILE" 2>/dev/null || true
}

die() { log "ERROR: $*"; exit 1; }

# ========== 参数解析 ==========
AGENT_ID=""
DEF_HASH_ARG=""
SKIP_LOCK_WAIT=0
while [ $# -gt 0 ]; do
    case "$1" in
        --agent)          AGENT_ID="${2:?--agent 需要参数}"; shift 2 ;;
        --def-hash)       DEF_HASH_ARG="${2:?--def-hash 需要参数}"; shift 2 ;;
        --skip-lock-wait) SKIP_LOCK_WAIT=1; shift ;;
        *) die "未知参数: $1" ;;
    esac
done
# agentId 来自 webhook payload → 白名单校验防 SQL/路径注入
if [ -n "$AGENT_ID" ] && [[ ! "$AGENT_ID" =~ ^[A-Za-z0-9_-]+$ ]]; then
    die "agentId 非法（须匹配 ^[A-Za-z0-9_-]+\$）: $AGENT_ID"
fi

# ========== 锁（等锁 + stale 清理，逻辑复用 webhook-handler.sh :33-43） ==========
# 与方案条文的一处有意偏差：方案写"释放锁 → FORCE_USER=1 bash deploy.sh"，
# 但直接调 deploy.sh 时 webhook-handler 不在调用链上、无人持锁，release-then-deploy
# 会与并发 webhook 部署竞争。故本脚本持锁贯穿 生成+部署 全程（trap 释放）。
# 对外行为与现状一致：锁占用期间新 webhook 触发按既有语义跳过/等锁。
LOCK_HELD=0
release_lock() {
    [ "$LOCK_HELD" = "1" ] && { rmdir "$LOCK_FILE" 2>/dev/null || rm -rf "$LOCK_FILE"; LOCK_HELD=0; }
}
trap release_lock EXIT

acquire_lock() {
    local waited=0 age
    while true; do
        if [ -d "$LOCK_FILE" ]; then
            age=$(( $(date +%s) - $(stat -c %Y "$LOCK_FILE" 2>/dev/null || echo 0) ))
            if [ "$age" -ge "$LOCK_STALE_AGE" ]; then
                log "发现过期锁（已 ${age}s），清理后继续"
                rmdir "$LOCK_FILE" 2>/dev/null || rm -rf "$LOCK_FILE"
                continue
            fi
            if [ "$SKIP_LOCK_WAIT" = "1" ]; then
                log "锁被占用且 --skip-lock-wait → 退出（下轮 cron 再来）"
                exit 0
            fi
            if [ "$waited" -ge "$LOCK_WAIT_MAX" ]; then
                log "等锁超时（$((LOCK_WAIT_MAX/60)) 分钟），放弃本次触发（cron 兜底）"
                exit 0
            fi
            sleep "$LOCK_WAIT_INTERVAL"; waited=$((waited + LOCK_WAIT_INTERVAL))
            continue
        fi
        if mkdir "$LOCK_FILE" 2>/dev/null; then
            LOCK_HELD=1
            log "锁已获取$([ "$waited" -gt 0 ] && echo "（等待 ${waited}s）")"
            break
        fi
        sleep 1  # mkdir 竞争失败，立刻重查
    done
}

# ========== DB 凭据（仿 register-edd-agent.sh：从 start-lead.sh 提取，不回显） ==========
DB_URL=""; DB_USERNAME=""; DB_PASSWORD=""
load_db_credentials() {
    [ -f "$START_LEAD" ] || die "找不到 $START_LEAD"
    source <(grep -E '^export DB_URL|^export DB_USERNAME|^export DB_PASSWORD' "$START_LEAD")
    [ -n "$DB_URL" ] || die "未能从 start-lead.sh 提取 DB_URL"
    # 先截掉 query string（serverTimezone=Asia/Shanghai 含 /，贪婪匹配会截错库名）
    local db_base=${DB_URL%%\?*}
    DB_HOST=$(echo "$db_base" | sed -E 's|.*//([^:/]+).*|\1|')
    DB_NAME=$(echo "$db_base" | sed -E 's|.*/([^/]+)$|\1|')
}

# -N -B：无表头 TSV；definition_json 经 TO_BASE64 保证无制表符。
# 注意 MySQL/MariaDB TO_BASE64 按 MIME 每 76 字符折行 → SQL 端 REPLACE 去换行，
# 否则 -B 模式把换行转义为字面 \n 两字符，bash 端 base64 -d 报 invalid input。
B64_COL="REPLACE(REPLACE(TO_BASE64(definition_json), CHAR(10), ''), CHAR(13), '')"
mysql_q() {
    # --default-character-set=utf8mb4:客户端输出按 utf8mb4 透传(缺省随容器/客户端版本
    # 可能为 latin1,中文不可映射被替换成 '?' 字节——agent_name 曾因此生成 "????test111";
    # definition_json 不受影响是因 TO_BASE64 已是纯 ASCII)
    docker exec -i "$MYSQL_CONTAINER" mysql \
        --default-character-set=utf8mb4 \
        -h"$DB_HOST" -u"$DB_USERNAME" -p"$DB_PASSWORD" "$DB_NAME" -N -B -e "$1" 2>/dev/null
}

# ========== 失败退避标记（按 defHash：同哈希不重试，定义变更自动解除） ==========
marker_file() { echo "$STATE_DIR/$1.failed"; }

is_marked() { # $1=agentId $2=defHash → 0=退避中
    local f; f=$(marker_file "$1")
    [ -f "$f" ] || return 1
    local mh
    mh=$(python3 -c "import json,sys; print(json.load(open(sys.argv[1])).get('defHash',''))" "$f" 2>/dev/null || echo '')
    [ -n "$mh" ] && [ "$mh" = "$2" ]
}

write_marker() { # $1=agentId $2=defHash $3=reason
    mkdir -p "$STATE_DIR"
    python3 -c "import json,sys,datetime; json.dump({'agentId':sys.argv[1],'defHash':sys.argv[2],'reason':sys.argv[3],'at':datetime.datetime.now(datetime.timezone.utc).isoformat()}, open(sys.argv[4],'w'), ensure_ascii=False)" \
        "$1" "$2" "$3" "$(marker_file "$1")"
}

clear_marker() { rm -f "$(marker_file "$1")"; }

# ========== 单 agent 生成 ==========
GENERATED_SLUGS=()   # 本轮 GENERATED 的 slug（供部署决策 + 自愈回滚）

process_one() { # $1=agentId $2=agentName $3=definition_json(base64)
    local aid="$1" aname="$2" b64="$3"
    local def_json dh
    # 防御：剥掉任何残留空白字符（含 -B 转义残留/物理折行），再解码
    def_json=$(printf '%s' "$b64" | tr -d '[:space:]' | base64 -d) || { log "[$aid] base64 解码失败，跳过"; return 0; }

    # defHash 与 Java FragmentAutogenNotifier 对齐：sha1(UTF-8 bytes) 前 12 位小写
    dh=$(printf '%s' "$def_json" | sha1sum | awk '{print substr($1,1,12)}')

    # 即时模式：payload 哈希与库中不一致 = 过期触发（发布后又改过），跳过由 cron 兜底
    if [ -n "$DEF_HASH_ARG" ] && [ "$DEF_HASH_ARG" != "$dh" ]; then
        log "[$aid] defHash 不匹配（payload=$DEF_HASH_ARG, db=$dh）→ 过期触发，跳过"
        return 0
    fi

    mkdir -p "$TMP_WORK"
    local def_file="$TMP_WORK/def-$aid.json" cfg_file="$TMP_WORK/config-$aid.json"
    printf '%s' "$def_json" > "$def_file"

    # 非 writing 报告定义（无章节）不属本生成器管辖，静默跳过
    if ! python3 -c "import json,sys; sys.exit(0 if (json.load(open(sys.argv[1],encoding='utf-8')).get('template') or {}).get('sections') else 1)" "$def_file"; then
        log "[$aid] skip：template.sections 为空（非 writing 报告定义）"
        rm -f "$def_file"; return 0
    fi

    if is_marked "$aid" "$dh"; then
        log "[$aid] skip：同 defHash($dh) 上次生成失败，退避中（定义变更后自动重试）"
        rm -f "$def_file"; return 0
    fi

    # slug 预判（与生成器 derive 同规则：def.slug 优先；缺省 sanitize(agentId)——非法字符转 -、
    # 合并/去首尾 -、字母开头补 agent- 前缀、截 39，派生结果永远合法，不再因 agentId 含 _ 而断链）。
    # 显式 def.slug 非法 → 跳过不生成；生成器侧对存量手工目录另有哈希后缀避让，
    # 双保险确保 edd-report / ivr-investment-value 等存量碎片永不被覆盖。
    local slug
    slug=$(python3 -c "
import json,sys,re
d=json.load(open(sys.argv[1],encoding='utf-8'))
s=(d.get('slug') or '').strip().lower()
if not s:
    s=re.sub(r'-{2,}','-',re.sub(r'[^a-z0-9-]+','-',sys.argv[2].strip().lower())).strip('-')
    if not re.match(r'[a-z]',s): s='agent-'+s
    s=s[:39].rstrip('-')
    if len(s)<2: s='agent-x'
print(s)
" "$def_file" "$aid")
    if [[ ! "$slug" =~ $SLUG_RE ]]; then
        log "[$aid] skip：def.slug 非法（\"$slug\"）——请修正定义中的 slug 字段或移除该字段（缺省将按 agentId 自动派生）"
        rm -f "$def_file"; return 0
    fi

    # 组装生成器 config：definition_json 原样 + agentName 以库列为准 + 注入 defHash
    python3 -c "import json,sys; d=json.load(open(sys.argv[1],encoding='utf-8')); d['agentName']=sys.argv[2] or d.get('agentName') or ''; d['defHash']=sys.argv[3]; json.dump(d, open(sys.argv[4],'w',encoding='utf-8'), ensure_ascii=False)" \
        "$def_file" "$aname" "$dh" "$cfg_file"
    rm -f "$def_file"

    log "[$aid] 生成碎片（slug=$slug, defHash=$dh）..."
    local out rc
    out=$(docker run --rm -v "$DRYRUN_DIR":/app -w /app "$NODE_IMAGE" \
            node scripts/gen-fragment.mjs --file "/app/.gen-tmp/config-$aid.json" 2>&1) && rc=0 || rc=$?
    rm -f "$cfg_file"
    while IFS= read -r line; do log "  $line"; done <<< "$out"

    if [ "$rc" = "0" ]; then
        clear_marker "$aid"
        local gen_slug
        gen_slug=$(printf '%s\n' "$out" | grep -oE 'GENERATED: dryrun/[a-z0-9-]+/' | sed -E 's|GENERATED: dryrun/([a-z0-9-]+)/|\1|' | head -1 || true)
        if [ -n "$gen_slug" ]; then
            GENERATED_SLUGS+=("$gen_slug")
            log "[$aid] GENERATED → dryrun/$gen_slug/"
        else
            log "[$aid] 无变更（SKIPPED/UNCHANGED）"
        fi
    else
        # 生成失败（含 tsc 校验失败已隔离 _quarantine）：写退避标记，坏 manifest 永不进 dryrun/
        write_marker "$aid" "$dh" "gen-fragment exit=$rc"
        log "[$aid] WARN: 生成失败（exit=$rc），已记退避标记"
    fi
    return 0
}

# ========== 委托部署 + 自愈回滚（D16 防线②） ==========
user_dist_mtime() { stat -c %Y "$STATIC_DIR/user/index.html" 2>/dev/null || echo 0; }

rollback_generated() {
    local slug dst
    for slug in "${GENERATED_SLUGS[@]}"; do
        [ -d "$DRYRUN_DIR/$slug" ] || continue
        dst="$DRYRUN_DIR/_quarantine/rollback-${slug}-$(date +%s)"
        mkdir -p "$DRYRUN_DIR/_quarantine"
        mv "$DRYRUN_DIR/$slug" "$dst"
        log "自愈回滚：dryrun/$slug → $dst"
    done
}

deploy_with_selfheal() {
    local before after
    before=$(user_dist_mtime)
    log "触发部署：FORCE_USER=1 bash deploy.sh（生成碎片=${GENERATED_SLUGS[*]}）"
    # deploy.sh 内部失败以 warn 降级、die 才非零；此处不因非零中断（set -e 防护），结果以 user dist mtime 判定
    FORCE_USER=1 bash "$DEPLOY_SCRIPT" || log "WARN: deploy.sh 非零退出（$?），以 user dist 结果为准"
    after=$(user_dist_mtime)
    if [ "$after" -gt "$before" ]; then
        log "user dist 已更新（$STATIC_DIR/user），生成碎片上线完成"
        return 0
    fi

    # user 构建/部署失败 → 把本轮新生成目录移出 dryrun/ → 重试一次（确保生成失败可自愈、不阻塞正常部署）
    log "WARN: user dist 未更新 → 自愈回滚本轮生成目录后重试"
    rollback_generated
    GENERATED_SLUGS=()
    FORCE_USER=1 bash "$DEPLOY_SCRIPT" || log "WARN: 重试 deploy.sh 非零退出（$?）"
    after=$(user_dist_mtime)
    if [ "$after" -gt "$before" ]; then
        log "自愈成功：回滚后 user dist 恢复更新（旧 dist 语义保留）"
    else
        log "ERROR: 回滚重试后 user dist 仍未更新——失败原因与本次生成无关（请查 deploy 日志），不再重试"
        return 1
    fi
}

# ========== 主流程 ==========
main() {
    log "========== gen-fragment 开始（mode=$([ -n "$AGENT_ID" ] && echo "agent:$AGENT_ID" || echo cron-full-scan)）=========="
    command -v python3 >/dev/null || die "python3 不可用"
    command -v docker  >/dev/null || die "docker 不可用"
    [ -f "$DEPLOY_SCRIPT" ] || die "找不到 $DEPLOY_SCRIPT"

    acquire_lock
    load_db_credentials
    # 清理历史崩溃残留的 config 临时文件
    rm -f "$TMP_WORK"/config-*.json "$TMP_WORK"/def-*.json 2>/dev/null || true

    # mysql 查询失败（docker/db 不可达）→ 空结果优雅降级为"零动作退出"，不由 set -e 裸退
    local local_rows
    if [ -n "$AGENT_ID" ]; then
        # 即时模式：单 agent（仅 published 可见——Notifier afterCommit 语义保证）
        local_rows=$(mysql_q "SELECT agent_id, agent_name, $B64_COL FROM agent_definitions WHERE agent_id='$AGENT_ID' AND status='published'" || true)
        if [ -z "$local_rows" ]; then
            log "[$AGENT_ID] 未找到 published 定义（未发布/已删除/查询失败），跳过"
            exit 0
        fi
        while IFS=$'\t' read -r aid aname ab64; do
            [ -n "$aid" ] && process_one "$aid" "$aname" "$ab64"
        done <<< "$local_rows"
    else
        # cron 模式：全量扫 published，逐 agent 走生成器幂等（SKIPPED 零动作）
        local_rows=$(mysql_q "SELECT agent_id, agent_name, $B64_COL FROM agent_definitions WHERE status='published'" || true)
        if [ -z "$local_rows" ]; then
            log "无 published agent（或查询失败），零动作退出"
            exit 0
        fi
        while IFS=$'\t' read -r aid aname ab64; do
            [ -n "$aid" ] && process_one "$aid" "$aname" "$ab64"
        done <<< "$local_rows"
    fi

    if [ "${#GENERATED_SLUGS[@]}" -gt 0 ]; then
        deploy_with_selfheal || true   # 自愈最终失败已记 ERROR 日志，不影响退出码语义（旧 dist 仍在线）
    else
        log "无新增碎片，跳过部署（幂等零动作）"
    fi
    log "========== gen-fragment 完成 =========="
}

main
