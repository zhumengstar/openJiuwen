#!/usr/bin/env bash
# =============================================================================
# 示例环境A ← 示例环境B 功能同步脚本（ssh 推到 __YOUR_IP_ADDRESS__）
#
# 链路: 示例环境B build-push-images.sh 产出 latest 镜像后 → 本脚本
#       → ssh 示例环境A pull+retag :test → 配置文件从 示例环境B 直传 示例环境A → force-recreate
#       → 加 mcp_service smartnet 行 → 十项验证
#
# 口径（用户拍板 2026-09-22）:
#   - 只同步功能（镜像+配置），数据库不迁移——def/skill/业务数据一律不动、以 示例环境A 现有为准
#   - RATING_JUDGE_MODEL_ID 不配（示例环境A 缺对应 def + 模型引用，配了指空）
#   - EDD_REAL_TABLES 不配（示例环境A 主库无 edd_ticket 工单表，配了工单链查空表）
#
# 镜像不打包的配置文件（必须外置挂载，jar 内无兜底或兜底会漂移）:
#   - mvp-config.yaml          (MvpConfig 写作引擎开关/工具白名单/web_search)
#   - prompt-config.yaml       (ReActChapterWriter system prompt 片段；jar 无内置，缺了用 fallback=与灰度漂移)
#   - config/edd-bank-mapping.yaml (EDD bank 码值归一字典；jar 无内置)
#   - config/edd-bank-mapping.yaml 源头=仓内 db/edd-bank/，灰度 /path/to/project/config/ 为真值源
#
# 前置（一次性）: 示例环境B→示例环境A ssh 免密已配（~/.ssh/id_example → 示例环境A authorized_keys）
#
# 用法:
#   export REGISTRY=镜像仓host:port REMOTE=user@目标host   # 必填，不入库
#   export ALLOWED_REMOTE_HOSTS="demo-test.internal demo-staging.internal"  # 可选：REMOTE 精确主机白名单（未设则需主机名含 test/dev/staging/example）
#   ./sync-to-example.sh             # 默认 dry-run：仅打印将执行的 ssh/scp/docker 命令
#   ./sync-to-example.sh --apply      # 真正执行写操作（retag/覆盖配置/force-recreate/写注册表），需二次确认
#   ./sync-to-example.sh --verify     # 只验证不改动
#   ./sync-to-example.sh --no-pull    # 跳过镜像 pull（仅同步配置）
# =============================================================================
set -uo pipefail

# 镜像仓地址（必填，环境变量传入，不入库）：export REGISTRY=host:port
REGISTRY="${REGISTRY:?请设置镜像仓地址，例 export REGISTRY=__YOUR_IP_ADDRESS__:__YOUR_PORT__}"
# 目标机（必填，环境变量传入，不入库）：export REMOTE=user@host
REMOTE="${REMOTE:?请设置目标机，例 export REMOTE=root@__YOUR_IP_ADDRESS__}"
# admin 登录密码（验证用，必填，环境变量传入，不入库）：export ADMIN_PASSWORD=__YOUR_PASSWORD__
ADMIN_PASSWORD="${ADMIN_PASSWORD:?请设置 admin 登录密码，例 export ADMIN_PASSWORD=__YOUR_PASSWORD__}"
COMPOSE_DIR="${COMPOSE_DIR:-/path/to/project}"
COMPOSE_FILE="$COMPOSE_DIR/docker-compose.ivr2.yml"
PROJECT="fin-framework-test"

# 示例环境B 灰度配置源头路径
GREY_DIR="${GREY_DIR:-/path/to/project}"
GREY_MVP="$GREY_DIR/mvp-config.yaml"
GREY_PROMPT="$GREY_DIR/prompt-config.yaml"
GREY_EDD_MAP="$GREY_DIR/config/edd-bank-mapping.yaml"

# 同步的镜像列表
IMAGES=(fin-lead-agent fin-mcp-server)

log(){ echo "$(date '+%F %T') [sync-example] $*"; }
die(){ log "FATAL: $*"; exit 1; }

VERIFY_ONLY=0
SKIP_PULL=0
APPLY=0
for a in "$@"; do
  case "$a" in
    --verify) VERIFY_ONLY=1 ;;
    --no-pull) SKIP_PULL=1 ;;
    --apply) APPLY=1 ;;
  esac
done

# ---- 目标机 / 镜像仓格式与白名单校验（防误指向真实环境）----
case "$REMOTE" in
  *@*) : ;;
  *) die "REMOTE 格式应为 user@host，当前=$REMOTE" ;;
esac
[ "${REMOTE%%@*}" = "root" ] && log "⚠️ 检测到 root 直连（$REMOTE），建议改用受限运维账号"
case "$REGISTRY" in
  *[!A-Za-z0-9.:_-]*) die "REGISTRY 含非法字符，应为 host[:port]，当前=$REGISTRY" ;;
esac

# ---- 目标环境白名单（防误指向真实/生产环境；与 update-from-registry.sh 同口径）----
# COMPOSE_PROJECT 必须命中测试/预发环境，否则拒绝任何写操作。
case "$PROJECT" in
  *test*|*dev*|*staging*) : ;;
  *) die "PROJECT 非测试/预发环境（=$PROJECT），白名单需含 test/dev/staging" ;;
esac
# REMOTE 主机白名单：优先用显式 ALLOWED_REMOTE_HOSTS（空格分隔的精确主机名清单）；
# 未配置时要求主机名命中 test/dev/staging/example 白名单。未命中一律 die，禁止写任意 host。
REMOTE_HOST="${REMOTE#*@}"
if [ -n "${ALLOWED_REMOTE_HOSTS:-}" ]; then
  case " $ALLOWED_REMOTE_HOSTS " in
    *" $REMOTE_HOST "*) : ;;
    *) die "REMOTE 主机不在 ALLOWED_REMOTE_HOSTS 白名单内（=$REMOTE_HOST）" ;;
  esac
else
  case "$REMOTE_HOST" in
    *test*|*dev*|*staging*|*example*) : ;;
    *) die "REMOTE 主机未命中测试/预发白名单（=$REMOTE_HOST）；请用含 test/dev/staging/example 的测试机，或显式设 ALLOWED_REMOTE_HOSTS" ;;
  esac
fi

# ---- 写操作门禁：默认 dry-run，仅打印将执行的命令；显式 --apply 才真正执行 ----
if [ "$APPLY" -eq 1 ] && [ "$VERIFY_ONLY" -eq 0 ]; then
  log "⚠️  即将对 $REMOTE 执行写操作（retag 镜像 / 覆盖配置 / force-recreate / 写 mcp_service 注册表）"
  if [ -t 0 ]; then
    read -r -p "确认执行？输入 yes 继续: " _ans
    [ "$_ans" = "yes" ] || die "已取消（未二次确认）"
  else
    [ "${SYNC_CONFIRM:-}" = "yes" ] || die "非交互环境需显式 SYNC_CONFIRM=yes 二次确认"
  fi
fi
# 执行壳：dry-run 只打印，--apply 才真正执行
run_remote(){ if [ "$APPLY" -eq 1 ]; then ssh "$REMOTE" "$@"; else log "  [dry-run] ssh $REMOTE $*"; return 0; fi; }
run_scp(){ if [ "$APPLY" -eq 1 ]; then scp "$@"; else log "  [dry-run] scp $*"; return 0; fi; }
[ "$APPLY" -eq 1 ] && log "写操作已开启（--apply）" || log "默认 dry-run：仅打印命令，加 --apply 才执行"

# ---- 前置检查 ----
ssh -o BatchMode=yes -o ConnectTimeout=8 "$REMOTE" true 2>/dev/null || die "示例环境B→示例环境A ssh 免密不通（配 ~/.ssh/id_example → 示例环境A authorized_keys）"
for f in "$GREY_MVP" "$GREY_PROMPT" "$GREY_EDD_MAP"; do
  [ -f "$f" ] || die "灰度配置缺失: $f"
done
log "前置检查通过"

if [ "$VERIFY_ONLY" -eq 1 ]; then
  log "=== 仅验证模式 ==="
else
  # ---- 1. 示例环境A 打 bak 标签 + 备份 compose/.env ----
  log "1/7 备份 示例环境A 现态"
  TS=$(date +%m%d-%H%M)
  run_remote "cd $COMPOSE_DIR && \
    docker tag fin-lead-agent:test fin-lead-agent:bak-$TS && \
    docker tag fin-mcp-server:test fin-mcp-server:bak-$TS && \
    cp docker-compose.ivr2.yml docker-compose.ivr2.yml.bak-$TS && \
    cp .env .env.bak-$TS && echo '备份完成 bak-$TS'"

  # ---- 2. pull + retag :test ----
  if [ "$SKIP_PULL" -eq 0 ]; then
    log "2/7 pull 镜像 + retag :test"
    for img in "${IMAGES[@]}"; do
      run_remote "docker pull $REGISTRY/$img:latest && docker tag $REGISTRY/$img:latest $img:test" \
        || die "pull/retag 失败: $img"
    done
    log "  lead=$(run_remote 'docker images --format {{.ID}} fin-lead-agent:test | head -1')  mcp=$(run_remote 'docker images --format {{.ID}} fin-mcp-server:test | head -1')"
  else
    log "2/7 跳过 pull（--no-pull）"
  fi

  # ---- 3. 同步配置文件（示例环境B 直传 示例环境A）----
  log "3/7 同步配置文件 mvp-config / prompt-config / edd-bank-mapping"
  run_remote "mkdir -p $COMPOSE_DIR/config"
  run_scp -q "$GREY_MVP"    "$REMOTE:$COMPOSE_DIR/mvp-config.yaml"          || die "传 mvp-config 失败"
  run_scp -q "$GREY_PROMPT" "$REMOTE:$COMPOSE_DIR/prompt-config.yaml"       || die "传 prompt-config 失败"
  run_scp -q "$GREY_EDD_MAP" "$REMOTE:$COMPOSE_DIR/config/edd-bank-mapping.yaml" || die "传 edd-bank-mapping 失败"

  # md5 对账（仅 --apply 实传后有意义）
  if [ "$APPLY" -eq 1 ]; then
  log "  md5 对账:"
  for pair in "$GREY_MVP:$COMPOSE_DIR/mvp-config.yaml" "$GREY_PROMPT:$COMPOSE_DIR/prompt-config.yaml" "$GREY_EDD_MAP:$COMPOSE_DIR/config/edd-bank-mapping.yaml"; do
    src="${pair%%:*}"; dst="${pair##*:}"
    s=$(md5sum "$src" | awk '{print $1}')
    d=$(ssh "$REMOTE" "md5sum $dst" | awk '{print $1}')
    [ "$s" = "$d" ] && log "    ✓ $(basename "$src")  $s" || die "    ✗ md5 不一致 $(basename "$src"): $s vs $d"
  done
  fi

  # ---- 4. compose 必须含三挂载 + SMARTNET env（缺失则提示，不自动改 compose——compose 改动走 MR）----
  log "4/7 检查 compose 挂载/env 完整性"
  if [ "$APPLY" -eq 1 ]; then
  ssh "$REMOTE" "cd $COMPOSE_DIR && \
    grep -q 'prompt-config.yaml:/app/prompt-config.yaml' docker-compose.ivr2.yml || echo '⚠️ compose 缺 prompt-config 挂载' && \
    grep -q 'mvp-config.yaml:/app/mvp-config.yaml' docker-compose.ivr2.yml || echo '⚠️ compose 缺 mvp-config 挂载' && \
    grep -q 'edd-bank-mapping.yaml:/app/edd-bank-mapping.yaml' docker-compose.ivr2.yml || echo '⚠️ compose 缺 edd-bank-mapping 挂载' && \
    grep -q 'SMARTNET_BASE_URL' docker-compose.ivr2.yml || echo '⚠️ compose 缺 SMARTNET env' && \
    grep -q './static:/app/static' docker-compose.ivr2.yml && echo '⚠️ compose 仍有过时 static 挂载（应删）' || true"
  else
    log "  [dry-run] 跳过远端 compose 挂载/env 检查（--apply 才执行）"
  fi

  # ---- 5. force-recreate lead + mcp ----
  log "5/7 force-recreate lead-agent + fin-mcp-server"
  run_remote "cd $COMPOSE_DIR && docker compose -p $PROJECT -f docker-compose.ivr2.yml up -d --force-recreate lead-agent fin-mcp-server 2>&1 | tail -4"
  if [ "$APPLY" -eq 1 ]; then
    log "  等待 lead 启动..."
    sleep 14
  fi

  # ---- 6. 补 mcp_service smartnet 行（幂等：不存在才加）----
  log "6/7 确保 mcp_service smartnet 行（幂等）"
  if [ "$APPLY" -eq 1 ]; then
  ssh "$REMOTE" python3 - "$ADMIN_PASSWORD" <<'PYEOF'
import sys, urllib.request, json
pw = sys.argv[1]
tok=json.loads(urllib.request.urlopen(urllib.request.Request("http://localhost:8080/api/user/login",
  data=json.dumps({"username":"admin","password":pw}).encode(),
  headers={"Content-Type":"application/json"})).read())["token"]
H={"Authorization":"Bearer "+tok,"Content-Type":"application/json"}
existing=json.loads(urllib.request.urlopen(urllib.request.Request("http://localhost:8080/registry/mcp-services",headers=H)).read())
names={m["name"] for m in existing}
if "web-search-smartnet" not in names:
    body=json.dumps({"name":"web-search-smartnet","transport":"streamable-http",
      "url":"http://mcp-server.example.internal:__YOUR_PORT__/mcp/example","shared":True,"enabled":True,
      "description":"智能联网搜索(appId待平台分配,当前mock联调)"},ensure_ascii=False).encode("utf-8")
    r=urllib.request.urlopen(urllib.request.Request("http://localhost:8080/registry/mcp-services",data=body,headers=H,method="POST"))
    print("  已加 smartnet 行:", r.status)
else:
    print("  smartnet 行已存在，跳过")
PYEOF
  else
    log "  [dry-run] 跳过 mcp_service 注册表写操作（--apply 才执行）"
  fi

  log "7/7 十二项验证"
fi

# ---- 十二项验证（仅 --apply 或 --verify 时执行；纯 dry-run 不触达远端）----
if [ "$APPLY" -eq 1 ] || [ "$VERIFY_ONLY" -eq 1 ]; then
# lead 日志 ERROR 匹配：只认日志级别字段（行首时间戳后第 4 段 = 级别），不匹配日志正文里的 "error"/"Exception" 字样
ssh "$REMOTE" bash -s -- "$ADMIN_PASSWORD" "$COMPOSE_DIR" <<'REMOTE_VERIFY'
set -uo pipefail
set +o pipefail   # grep -q 管道会 SIGPIPE docker logs（141），验证判断不用 pipefail
PW="${1:-}"
cd "${2:-/path/to/project}"
echo "--- 容器状态 ---"
docker compose -p fin-framework-test -f docker-compose.ivr2.yml ps --format "{{.Name}} {{.Status}}" 2>/dev/null
echo "--- lead ERROR (应空) ---"
docker logs fin-framework-test-lead-agent-1 2>&1 | grep -E "^[0-9]{4}-[0-9]{2}-[0-9]{2}.*\] (ERROR|WARN) " | head -3
echo "--- lead 启动完成 ---"
docker logs fin-framework-test-lead-agent-1 2>&1 | grep "Started LeadAgentApplication" | tail -1
echo "--- 配置文件挂载 ---"
docker exec fin-framework-test-lead-agent-1 sh -c "ls -la /app/prompt-config.yaml /app/mvp-config.yaml /app/edd-bank-mapping.yaml" 2>/dev/null | awk '{print $5,$9}'
echo "--- mcp_service 三源 ---"
python3 -c "import urllib.request,json; tok=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/api/user/login',data=json.dumps({'username':'admin','password':'$PW'}).encode(),headers={'Content-Type':'application/json'})).read())['token']; r=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/registry/mcp-services',headers={'Authorization':'Bearer '+tok})).read()); print([m['name']+'='+str(m['enabled']) for m in r])"
echo "--- agents 注册 ---"
python3 -c "import urllib.request,json; tok=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/api/user/login',data=json.dumps({'username':'admin','password':'$PW'}).encode(),headers={'Content-Type':'application/json'})).read())['token']; r=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/registry/agents',headers={'Authorization':'Bearer '+tok})).read()); print('agents:',len(r),[a['agentId']+':'+a['status'] for a in r])"
ok=0; fail=0
pass(){ echo "  ✓ $1"; ok=$((ok+1)); }
nopass(){ echo "  ✗ $1"; fail=$((fail+1)); }

# lead 启动 ERROR：只看 Started 行之前（启动期）的 ERROR，运行时（写作会话）的 ERROR 不算同步问题
docker logs fin-framework-test-lead-agent-1 2>&1 | awk '/Started LeadAgentApplication/{exit} /^\[0-9]{4}.*\] ERROR /{print}' | head -1 | grep -q . \
  && nopass "lead 启动期 ERROR" || pass "lead 启动期零 ERROR"
docker logs fin-framework-test-lead-agent-1 2>&1 | grep -q "Started LeadAgentApplication" \
  && pass "lead 启动完成" || nopass "lead 启动完成"
curl -s -X POST http://localhost:8080/api/user/login -H "Content-Type: application/json" -d "{\"username\":\"admin\",\"password\":\"$PW\"}" | grep -q token \
  && pass "admin 登录" || nopass "admin 登录"
docker exec fin-framework-test-lead-agent-1 sh -c "test -f /app/prompt-config.yaml" && pass "prompt-config 挂载" || nopass "prompt-config 挂载"
docker exec fin-framework-test-lead-agent-1 sh -c "test -f /app/mvp-config.yaml" && pass "mvp-config 挂载" || nopass "mvp-config 挂载"
docker exec fin-framework-test-lead-agent-1 sh -c "test -f /app/edd-bank-mapping.yaml" && pass "edd-bank-mapping 挂载" || nopass "edd-bank-mapping 挂载"
docker exec fin-framework-test-fin-mcp-server-1 printenv SMARTNET_BASE_URL | grep -q . && pass "mcp SMARTNET env" || nopass "mcp SMARTNET env"
python3 -c "import urllib.request,json; tok=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/api/user/login',data=json.dumps({'username':'admin','password':'$PW'}).encode(),headers={'Content-Type':'application/json'})).read())['token']; r=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/registry/mcp-services',headers={'Authorization':'Bearer '+tok})).read()); exit(0 if any(m['name']=='web-search-smartnet' for m in r) else 1)" \
  && pass "mcp_service 含 smartnet" || nopass "mcp_service 含 smartnet"
python3 -c "import urllib.request,json; tok=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/api/user/login',data=json.dumps({'username':'admin','password':'$PW'}).encode(),headers={'Content-Type':'application/json'})).read())['token']; r=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/registry/agents',headers={'Authorization':'Bearer '+tok})).read()); exit(0 if len(r)>=3 and all(a['status']=='online' for a in r) else 1)" \
  && pass "agents 全 online" || nopass "agents 全 online"
# 流式开关护栏（2026-10-13）：原检查 writing.aplus.enabled=true 是**死开关** —— 全仓源码 + 配置文件 +
# 部署 jar 常量池三查，零读取点；A++ 的启用判据早已改为**写作模式**（ReActChapterWriter: if(!blockMode)），
# 该配置项无从生效 → 验证它属于**假验收**，故替换。
# 换验证**活的**那个：invoke-wrapping=true 会让 stream 被包成单 chunk、**对话框失去 token 级流式**，
# 故必须不出现 true（未设 / false 均正常 —— 代码默认已为 false，见 TokenRecordingConfig）。
docker exec fin-framework-test-lead-agent-1 printenv JAVA_TOOL_OPTIONS | grep -q "writing.invoke-wrapping.enabled=true" && nopass "流式开关未误开(invoke-wrapping≠true)" || pass "流式开关未误开(invoke-wrapping≠true)"
# skill-workbench 嵌入地址配置化（MR!734）：env SKILL_WORKBENCH_BASE_URL 注入 + 接口下发
grep -q "^SKILL_WORKBENCH_BASE_URL=" .env && pass ".env 含 SKILL_WORKBENCH_BASE_URL" || nopass ".env 含 SKILL_WORKBENCH_BASE_URL"
python3 -c "import urllib.request,json; tok=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/api/user/login',data=json.dumps({'username':'admin','password':'$PW'}).encode(),headers={'Content-Type':'application/json'})).read())['token']; r=json.loads(urllib.request.urlopen(urllib.request.Request('http://localhost:8080/api/skills/workbench-config',headers={'Authorization':'Bearer '+tok})).read()); exit(0 if r.get('baseUrl') else 1)" \
  && pass "workbench-config 接口下发" || nopass "workbench-config 接口下发"

echo "=== 验证结果: $ok 通过 / $fail 失败 ==="
[ $fail -eq 0 ] && echo "✅ 全部通过" || echo "❌ 有失败项，检查上方"
exit $fail
REMOTE_VERIFY
RC=$?

if [ "$VERIFY_ONLY" -eq 1 ]; then
  exit $RC
fi

log "=== 同步完成（验证 $([ $RC -eq 0 ] && echo 全通过 || echo 有失败)）==="
exit $RC
fi

# 纯 dry-run（未 --apply 且未 --verify）：仅执行前置连通性检查，不执行任何写操作
log "=== dry-run 结束：以上为将执行的计划，加 --apply 才真正执行 ==="
exit 0
