#!/usr/bin/env bash
# =============================================================================
# finance 分支镜像自动构建（webhook 触发，跑在镜像仓所在服务器）
#
# 链路: GitCode push finance → <镜像构建服务器>:9000/hooks/build-images → hook-entry.sh → 本脚本
#       → $WORK_DIR/agent-store 独立 clone（不碰 /path/to/project 灰度仓，
#         避免与灰度 deploy.sh 的 git reset --hard 互踩）→ 增量构建 → push 私有仓
#
# tag 规则: <img>:latest（滚动最新）+ <img>:<版本号>（**自动打**，唯一真值源=根 pom <revision>）。
#           版本号语义=系列 tag：同一 revision 内每次成功构建刷新 latest 与版本号指向同一
#           manifest；bump 后旧版本号自然定格留档。不再为每次 push 打 <shortsha> 历史 tag，
#           构建成功后自动清理本机旧镜像 + 私有仓旧 tag + GC 回收 blob，避免磁盘打爆。
#
# 幂等/安全:
#   - 基线 SHA 在 WORK_DIR/.last-push-commit，仅全部成功才更新（失败下次 push 自动重试）
#   - flock 排队：并发 push 不会同时跑两个构建；等待者 fetch 到最新再增量重算
#   - 仅文档/无关路径变更 → 零构建零推送，只更新基线
#   - 不做碎片生成 / 不做 compose up：镜像仓是环境无关产物，章节结构由用户面
#     运行时探测兜底（MainView runtime fallback）；环境自己的碎片由各环境部署时生成
#
# 前置（一次性）: git ≥1.8 / mvn($MVN) / docker / ~/.m2 含 com.openjiuwen 上游制品
#   / 私有仓凭证经环境变量注入（REGISTRY_USER / REGISTRY_PASSWORD / __YOUR_TOKEN__）
#   / 私有仓删除能力由环境侧配置决定，本脚本不假设其已开启
#
# 本文件在仓库中是源头；服务器生效副本 $WORK_DIR/build-push-images.sh（改脚本后需同步，
# 同 start-lead.sh 约定——见 .claude/rules/auto-deploy.md）。
# =============================================================================
set -uo pipefail

REF="${1:-origin/finance}"
WORK_DIR="${WORK_DIR:-/path/to/image-build}"
REGISTRY="${PUSH_REGISTRY:-localhost:5000}"
REPO_DIR="$WORK_DIR/agent-store"
SUB="community/finance/scenario/smart-research"
BASELINE="$WORK_DIR/.last-push-commit"
MVN="${MVN:-/path/to/maven/bin/mvn}"
NODE_IMAGE="${NODE_IMAGE:-node:18-alpine}"
NPM_CACHE_VOLUME="image-build-npm-cache"
MIRROR="${DOCKER_MIRROR:-docker.m.daocloud.io}"
CRED_FILE="${REGISTRY_CRED_FILE:-/path/to/registry-auth.env}"
# 破坏性写操作（私有仓 DELETE/GC、本机 rmi/prune）门禁：默认 dry-run，仅显式 PRUNE_ENABLE=yes 才执行。
PRUNE_ENABLE="${PRUNE_ENABLE:-no}"
# 构建期从灰度库提取模板：默认关闭（模板改由受控发布流程注入），仅显式 TEMPLATE_FROM_DB=yes 才 docker exec 直连。
TEMPLATE_FROM_DB="${TEMPLATE_FROM_DB:-no}"

log(){ echo "$(date '+%F %T') [img-build] $*"; }
die(){ log "FATAL: $*"; exit 1; }

# ---- 锁：并发 push 排队（等待者会 fetch 到最新 commit，增量重算） ----
mkdir -p "$WORK_DIR"
exec 9>"$WORK_DIR/.lock"
flock 9 || die "无法获取构建锁"
log "=== 开始（已获锁） ==="

# ---- git 同步到目标 ref ----
cd "$REPO_DIR" || die "缺 $REPO_DIR（初始化见 auto-deploy.md）"
git fetch origin || die "git fetch 失败（网络？下次 push 重试）"
SHA=$(git rev-parse "$REF" 2>/dev/null) || die "git rev-parse $REF 失败"
SHORT="${SHA:0:7}"
SRC="$REPO_DIR/$SUB"
git checkout -f "$SHA" >/dev/null 2>&1 || die "git checkout $SHA 失败"
log "目标: $REF = ${SHORT}"
# 版本 tag 真值源=项目根 pom（$SRC/pom.xml）的 <revision>（与 bump 操作文档同一条字面量链）。
# 解析失败只降级 WARN 推 latest，不阻断构建链。
VER=$(sed -n 's:.*<revision>\(.*\)</revision>.*:\1:p' "$SRC/pom.xml" 2>/dev/null | head -1 | tr -d ' \t')
if [ -n "$VER" ]; then log "版本 tag: :$VER 将随 latest 同推"; else log "WARN 根 pom revision 解析为空，本次仅推 latest"; fi

# ---- 增量判定（基线 → 影响的镜像；与 deploy-docker.sh 同一张规则表） ----
FIRST=1; CHANGED=""
if [ -f "$BASELINE" ]; then
  BASE=$(cat "$BASELINE")
  if CHANGED=$(git diff --name-only "$BASE" "$SHA" -- "$SUB" 2>/dev/null | sed "s|^$SUB/||"); then
    [ -n "$CHANGED" ] && FIRST=0
  else
    log "基线 ${BASE:0:7} diff 失败 → 全量构建"
  fi
fi
HAVE_XINDAI=0
[ -d "$SRC/agents/xindai-credit" ] && HAVE_XINDAI=1
[ "$HAVE_XINDAI" -eq 0 ] && log "agents/xindai-credit 不在树内 → 跳过该镜像（命令行不再列不存在的模块）"
NEED_LEAD=1; NEED_XINDAI=$HAVE_XINDAI
NEED_MCP=1; NEED_MVN=1; NEED_FRONT=1
if [ "$FIRST" -eq 0 ]; then
  NEED_LEAD=0; NEED_XINDAI=0
  NEED_MCP=0; NEED_MVN=0; NEED_FRONT=0
  # 命中判定禁 `| grep -q` 直连（同 deploy.sh chg_grep 范式，!648 同族）：
  # grep -q 命中首行即退出，上游 echo 在途输出收 SIGPIPE(141)，set -o pipefail 下整条管道
  # 判负 = 有命中判否 → 基线照进 → 镜像重建被永久跳过；小 diff 测不出（pipe buffer 吸收）。
  # 捕获全量命中再判空（grep 无 -q 读尽 EOF），任意 CHANGED 规模免疫。
  hit(){ [ -n "$(echo "${CHANGED:-}" | grep -E "$1" || true)" ]; }
  # agents/framework/ = 六域直依时代模式（旧 framework-sdk 空 jar 桥已退役；旧模式只匹配桥目录
  # = 六域变更不触发镜像重建的存量盲区，随拆桥同批收口）；search-sdk→framework-citation：公共层变更须连带重建 fin-mcp-server
  hit '^(pom\.xml|agents/framework/|agents/model-gateway/)' && { NEED_LEAD=1; NEED_XINDAI=$HAVE_XINDAI; NEED_MCP=1; NEED_MVN=1; }
  hit '^dryrun/(admin|user)/'      && NEED_FRONT=1
  hit '^agents/lead-agent/'        && { NEED_LEAD=1; NEED_MVN=1; }
  hit '^agents/standalone-mvp/'    && { NEED_LEAD=1; NEED_MVN=1; }
  hit '^agents/xindai-credit/'     && { NEED_XINDAI=$HAVE_XINDAI; NEED_MVN=1; }
  hit '^tools/(search-sdk|fin-mcp-server)/' && { NEED_MCP=1; NEED_MVN=1; }
  [ "$NEED_FRONT" -eq 1 ] && NEED_LEAD=1    # 前端烤进 lead 镜像
  [ "$NEED_LEAD" -eq 1 ] && NEED_FRONT=1    # lead 镜像重建必重建前端（否则 git checkout 后落回提交的旧 static）
  NEED_ANY=$((NEED_LEAD+NEED_XINDAI+NEED_MCP))
  if [ "$NEED_ANY" -eq 0 ]; then
    log "无镜像相关变更（docs/scripts 等）→ 零构建，仅更新基线"
    echo "$SHA" > "$BASELINE"
    exit 0
  fi
  log "增量判定: mvn=$NEED_MVN front=$NEED_FRONT lead=$NEED_LEAD xindai=$NEED_XINDAI mcp=$NEED_MCP"
else
  log "首次运行（无基线）→ 全量构建"
fi

# ---- 基础镜像保障（dockerhub 直连不稳，缺则经镜像加速拉取） ----
ensure_base(){  # $1=dockerhub 官方镜像
  docker image inspect "$1" >/dev/null 2>&1 && return 0
  log "拉取基础镜像 $1（经 $MIRROR）"
  docker pull "$MIRROR/library/$1" || die "拉取 $1 失败"
  docker tag "$MIRROR/library/$1" "$1"
}
NEED_JAVA=$((NEED_MVN+NEED_LEAD+NEED_XINDAI+NEED_MCP))
[ "$NEED_JAVA" -ge 1 ] && ensure_base "eclipse-temurin:17-jre"
[ "$NEED_FRONT" -eq 1 ] && ensure_base "$NODE_IMAGE"

# ---- step_build_jars（native mvn；灰度机 ~/.m2 已含上游制品） ----
if [ "$NEED_MVN" -eq 1 ]; then
  log "mvn 构建 Java agent（约 3-8 分钟）"
  # clean 不可省（对齐灰度 deploy.sh 的 clean package；2026-09-21 实锤坑）：裸 package 下
  # git checkout -f 刷新源码 mtime → 编译器重编出含新符号的 target/classes，但 jar 插件
  # 时间戳比对被骗过、不重生成 target/*.jar → 依赖模块（standalone-mvp→framework-quality）
  # compile classpath 取到旧 jar → cannot find symbol 连环挂；-q 下无 re-jar 痕迹，全链静默断一天。
  MVN_MODULES="agents/lead-agent,tools/fin-mcp-server"
  [ "$HAVE_XINDAI" -eq 1 ] && MVN_MODULES="agents/lead-agent,agents/xindai-credit,tools/fin-mcp-server"
  (cd "$SRC" && "$MVN" -q -B \
      -pl "$MVN_MODULES" \
      -am clean package -DskipTests) || die "mvn 失败（基线不动，下次 push 重试）"
  log "mvn 完成"
fi

# ---- step_build_frontend（node 容器；user 需挂 dryrun/ 父目录供 vite @fragments 别名） ----
build_front(){  # $1=admin|user
  log "前端构建: $1"
  local mount_src workdir
  if [ "$1" = "user" ]; then mount_src="$SRC/dryrun"; workdir="/app/user"
  else mount_src="$SRC/dryrun/admin"; workdir="/app"; fi
  docker run --rm \
    -v "$mount_src":/app -w "$workdir" \
    -v "$NPM_CACHE_VOLUME":/root/.npm \
    -e NODE_OPTIONS="--max-old-space-size=2048" \
    "$NODE_IMAGE" \
    sh -c "npm install --no-audit --no-fund && npm run build" || die "$1 前端构建失败"
  [ -f "$SRC/dryrun/$1/dist/index.html" ] || die "$1 dist 缺 index.html"
}
if [ "$NEED_FRONT" -eq 1 ]; then
  docker volume inspect "$NPM_CACHE_VOLUME" >/dev/null 2>&1 || docker volume create "$NPM_CACHE_VOLUME" >/dev/null
  build_front admin
  build_front user
  # 铺 lead 镜像 context 的 static（admin→根, user→user/ 子目录）
  rm -rf "$SRC/agents/lead-agent/static"
  mkdir -p "$SRC/agents/lead-agent/static/user"
  cp -r "$SRC/dryrun/admin/dist/." "$SRC/agents/lead-agent/static/"
  cp -r "$SRC/dryrun/user/dist/." "$SRC/agents/lead-agent/static/user/"
  log "static 铺设完成"
fi

# ---- step_export_agent_templates：从 DB 提取已发布子智能体模版，烤进 lead 镜像 ----
# 默认关闭（TEMPLATE_FROM_DB=no）：模板由受控发布流程注入 seed 文件，构建期不直连任何库。
# 仅当显式 TEMPLATE_FROM_DB=yes 时才直连提取（真值源在库），lead 启动 @PostConstruct 导入补充缺失。
# 凭证一律经环境变量注入、不落盘、不进命令行明文（口令走 MYSQL_PWD，连接串/账号亦为占位）。
extract_agent_templates(){
  if [ "$TEMPLATE_FROM_DB" != "yes" ]; then
    log "[dry-run] 跳过从 DB 提取模板（TEMPLATE_FROM_DB=no，seed 由受控发布流程注入）"
    return 0
  fi
  local db_host="${DB_HOST:-__YOUR_DB_HOST__}"
  local db_name="${DB_NAME:-__YOUR_DB_NAME__}"
  local db_user="${DB_USER:-__YOUR_DB_USER__}"
  local db_pass="${DB_PASSWORD:-__YOUR_DB_PASSWORD__}"
  [ "$db_pass" = "__YOUR_DB_PASSWORD__" ] && { log "模板提取：未注入 DB_PASSWORD，跳过"; return 0; }
  local out="$SRC/agents/lead-agent/seed/agent-templates.json"
  mkdir -p "$(dirname "$out")"
  MYSQL_PWD="$db_pass" docker exec -e MYSQL_PWD mysql mysql -h"$db_host" -u"$db_user" "$db_name" \
      -N --raw --default-character-set=utf8mb4 \
      -e "SELECT JSON_ARRAYAGG(JSON_OBJECT('templateName', template_name, 'version', version, 'definition', CAST(definition_json AS JSON))) FROM agent_templates" \
      > "$out" 2>/dev/null \
    || { log "模板提取失败（seed 文件不更新），继续构建"; return 0; }
  log "提取 agent_templates 完成 → $out（$(wc -c < "$out" 2>/dev/null || echo 0) bytes）"
}
[ "$NEED_LEAD" -eq 1 ] && extract_agent_templates

# ---- docker build + push（latest + 版本号同 manifest；不再打 <shortsha> 历史 tag） ----
build_one(){  # $1=镜像名 $2=构建目录(相对 SRC) $3=need 标志 $4=jar 校验(可空)
  [ "$3" -eq 1 ] || return 0
  if [ -n "$4" ] && [ ! -f "$SRC/$4" ]; then die "缺 $4（mvn 未产出？）"; fi
  log "docker build $1:latest（源 $SHORT）"
  docker build --label "git-sha=$SHORT" -t "$REGISTRY/$1:latest" "$SRC/$2" || die "$1 构建失败"
  BUILT="$BUILT $1"
}
BUILT=""
build_one fin-lead-agent        agents/lead-agent        "$NEED_LEAD"    agents/lead-agent/target/lead-agent-0.2.0.jar
[ "$HAVE_XINDAI" -eq 1 ] && \
  build_one fin-xindai-credit   agents/xindai-credit     "$NEED_XINDAI"  agents/xindai-credit/target/xindai-credit-agent-0.2.0.jar
# fin-report-rating 已随 !671 整模块退役删除（2026-09-21）：构建目录不复存在，
# 若保留其引用，基线跨越删除 diff 时 NEED_RR 必置 1 → build_one 死于不存在目录（push 前 die）。
build_one fin-mcp-server        tools/fin-mcp-server      "$NEED_MCP"     tools/fin-mcp-server/target/fin-mcp-server-0.2.0.jar

# ---- push（本机私有仓，凭证文件 root-only） ----
[ -f "$CRED_FILE" ] || die "缺 $CRED_FILE"
# shellcheck disable=SC1090
. "$CRED_FILE"
echo "$REGISTRY_PASSWORD" | docker login "$REGISTRY" -u "$REGISTRY_USER" --password-stdin >/dev/null 2>&1 || die "docker login $REGISTRY 失败"
for img in $BUILT; do
  log "push $img:latest${VER:+ + $img:$VER}"
  docker push "$REGISTRY/$img:latest" >/dev/null || die "push $img:latest 失败"
  # 版本号 tag=当次 latest 的同 manifest 别名；keep_tag 的 semver 规则保证 prune 不碰它。
  if [ -n "$VER" ]; then
    docker tag "$REGISTRY/$img:latest" "$REGISTRY/$img:$VER"
    docker push "$REGISTRY/$img:$VER" >/dev/null || die "push $img:$VER 失败"
  fi
done

# ---- 只保留 latest（+手动版本号）：清理本机旧 tag + 私有仓旧 tag + GC ----
keep_tag(){  # $1=tag；latest / semver(0.1.0) 保留，其余（shortsha 等）删除
  [ "$1" = "latest" ] && return 0
  # 不能写 echo "$1" | grep -qE ...：grep -q 命中即退，上游 echo 吃 SIGPIPE(141)，
  # pipefail 下整条管道判负 ⇒ semver tag 被当成可删 ⇒ prune_registry 按 digest DELETE 掉版本号。
  [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+ ]] && return 0
  return 1
}
prune_local(){
  local img tag
  if [ "$PRUNE_ENABLE" != "yes" ]; then
    log "[dry-run] 跳过本机旧镜像清理（PRUNE_ENABLE=no）；将清理以下 tag："
    for img in $BUILT; do
      while read -r tag; do
        [ -n "$tag" ] || continue
        keep_tag "$tag" && continue
        log "  [dry-run] docker rmi $REGISTRY/$img:$tag"
      done < <(docker images --format '{{.Tag}}' "$REGISTRY/$img" 2>/dev/null)
    done
    log "  [dry-run] docker image prune -f / docker builder prune -f"
    return 0
  fi
  for img in $BUILT; do
    while read -r tag; do
      [ -n "$tag" ] || continue
      keep_tag "$tag" && continue
      docker rmi "$REGISTRY/$img:$tag" >/dev/null 2>&1 || true
    done < <(docker images --format '{{.Tag}}' "$REGISTRY/$img" 2>/dev/null)
  done
  docker image prune -f >/dev/null 2>&1 || true
  docker builder prune -f >/dev/null 2>&1 || true
  log "本机旧镜像 + build cache 清理完成"
}
prune_registry(){
  local img tags tag digest code protected dry
  dry=0
  [ "$PRUNE_ENABLE" = "yes" ] || dry=1
  [ "$dry" -eq 1 ] && log "[dry-run] 私有仓旧 tag 清理（PRUNE_ENABLE=no，仅列出将删除项，不执行 DELETE/GC）"
  for img in $BUILT; do
    # 受保护 manifest digest：latest + 手动版本号(semver) 指向的 digest。
    # 与它们同 manifest 的 shortsha tag 必须跳过——按 digest 删除会连 latest/版本号一起误删。
    protected=""
    for keep in $(curl -s -u "$REGISTRY_USER:$REGISTRY_PASSWORD" "http://$REGISTRY/v2/$img/tags/list" \
      | sed -E 's/.*"tags":\[([^]]*)\].*/\1/' | tr -d '"' | tr ',' ' '); do
      keep_tag "$keep" || continue
      protected="$protected $(curl -sI -H "Accept: application/vnd.docker.distribution.manifest.v2+json" \
        -u "$REGISTRY_USER:$REGISTRY_PASSWORD" "http://$REGISTRY/v2/$img/manifests/$keep" \
        | tr -d '\r' | awk -F': ' 'tolower($1)=="docker-content-digest"{print $2}')"
    done
    tags=$(curl -s -u "$REGISTRY_USER:$REGISTRY_PASSWORD" "http://$REGISTRY/v2/$img/tags/list" \
      | sed -E 's/.*"tags":\[([^]]*)\].*/\1/' | tr -d '"' | tr ',' ' ')
    for tag in $tags; do
      [ -n "$tag" ] || continue
      keep_tag "$tag" && continue
      digest=$(curl -sI -H "Accept: application/vnd.docker.distribution.manifest.v2+json" \
        -u "$REGISTRY_USER:$REGISTRY_PASSWORD" "http://$REGISTRY/v2/$img/manifests/$tag" \
        | tr -d '\r' | awk -F': ' 'tolower($1)=="docker-content-digest"{print $2}')
      [ -n "$digest" ] || continue
      case " $protected " in *" $digest "*) log "跳过 $img:$tag（与 latest/版本号同 manifest）"; continue;; esac
      if [ "$dry" -eq 1 ]; then
        log "  [dry-run] DELETE $REGISTRY/$img@$digest（tag=$tag）"
        continue
      fi
      code=$(curl -s -o /dev/null -w '%{http_code}' -X DELETE \
        -u "$REGISTRY_USER:$REGISTRY_PASSWORD" "http://$REGISTRY/v2/$img/manifests/$digest")
      if [ "$code" = "202" ]; then
        log "私有仓删旧 tag $img:$tag"
      elif [ "$code" = "405" ]; then
        log "私有仓未开 delete（REGISTRY_STORAGE_DELETE_ENABLED=true），跳过 $img:$tag"
      fi
    done
  done
  if [ "$dry" -eq 1 ]; then
    log "  [dry-run] docker exec docker-registry /bin/registry garbage-collect -m /etc/docker/registry/config.yml"
    return 0
  fi
  # 每次 push 都会让旧 latest 变成 untagged manifest；GC -m 一并回收这些 + 已删 tag 的 blob。
  # （此处只在有构建推送后到达，flock 串行化推送、无并发读，运行 GC 安全。）
  log "私有仓 GC 回收 untagged / 已删 tag 的 blob"
  docker exec docker-registry /bin/registry garbage-collect -m /etc/docker/registry/config.yml >/dev/null 2>&1 \
    || log "GC 失败（可手动：docker exec docker-registry /bin/registry garbage-collect -m /etc/docker/registry/config.yml）"
}
prune_local
prune_registry

echo "$SHA" > "$BASELINE"
log "=== 完成: pushed[$BUILT] latest（旧 tag 已清理）==="
