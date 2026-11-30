#!/usr/bin/env bash
# =============================================================================
# 测试环境容器化自动部署（服务器端源码构建镜像 + compose 部署）
# 对应方案: doc/plans/测试环境容器化部署流水线方案-2026-09-08.md
#
# 用法:
#   bash deploy-docker.sh                 # 部署 origin/finance 最新（core 服务集）
#   bash deploy-docker.sh <tag-or-sha>    # 部署指定版本（回测历史）
#   PROFILE=full bash deploy-docker.sh    # 全量服务集
#
# 环境无关：所有路径/镜像源均可被环境变量覆盖，换机器只需改 env 或传参。
# 默认值按"脚本在仓内原位 + 部署目录在 $HOME"推导。
#
# 用法:
#   bash deploy-docker.sh                 # 部署 origin/finance 最新（core 服务集）
#   bash deploy-docker.sh <tag-or-sha>    # 部署指定版本（回测历史）
#   PROFILE=full bash deploy-docker.sh    # 全量服务集
#
# 可配置环境变量（均有默认值）:
#   REPO_DIR      仓库根（默认: 从脚本位置自动推导 git toplevel）
#   REPO_SUB      项目在仓内相对路径（默认: 自动推导）
#   DEPLOY_DIR    部署目录（默认: $HOME/fin-framework-test，存放 compose/.env/基线）
#   PROFILE       core | full（默认 core）
#   RUN_A2A_AGENTS 0(默认) | 1——是否拉起 xindai-credit 子智能体；PROFILE=full 自动置 1
#   DEPLOY_REMOTE 部署远端名（默认 origin；clone 指向 fork 时可另加组仓 remote 指过来）
#   DOCKER_MIRROR dockerhub 加速前缀（默认 docker.m.daocloud.io；置空=直连官方）
#   NPM_REGISTRY  npm 源（默认 npmmirror；海外机器可置空换官方）
#   SDK_ASSETS_DIR 公开树 SDK jar 取件落点（默认 $DEPLOY_DIR/sdk-assets）；
#                  离线时先手工下好 frc-sdk-<ver>.jar + .sha256 放进该目录即可
#
# 前置(一次性):
#   1) 部署用户已加入 docker 组
#   2) ~/.m2 有 com/openjiuwen 上游制品（bootstrap tar，见方案五）——**本脚本不代装上游闭包**
#   3) 部署目录($DEPLOY_DIR)有: docker-compose.test.yml / .env(见 env.test.example)
#      / mvn-settings-test.xml（本脚本与后两者同目录分发）
#
# 注：公开树（🔴 SDK 源码已摘）另需 SDK jar —— 由 step_sdk_assets 自动取件并装配，
#     无需人工干预；开发树（agents/framework 在场）走六域源码构建，不经过该步。
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJ_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"                       # smart-research 根(含聚合 pom)
REPO_DIR="${REPO_DIR:-$(git -C "$PROJ_DIR" rev-parse --show-toplevel)}"
REPO_SUB="${REPO_SUB:-$(realpath --relative-to "$REPO_DIR" "$PROJ_DIR")}"
DEPLOY_DIR="${DEPLOY_DIR:-$HOME/fin-framework-test}"
PROFILE="${PROFILE:-core}"            # core | full
RUN_A2A_AGENTS="${RUN_A2A_AGENTS:-0}" # 1=拉起 xindai-credit 子智能体；124 资源紧张 xindai 默认不启
[ "$PROFILE" = "full" ] && RUN_A2A_AGENTS=1
DEPLOY_REMOTE="${DEPLOY_REMOTE:-origin}"   # 部署跟踪的远端名（clone 若指向 fork 可改指组仓）
REF="${1:-$DEPLOY_REMOTE/finance}"
DOCKER_MIRROR="${DOCKER_MIRROR:-docker.m.daocloud.io}"
NPM_REGISTRY="${NPM_REGISTRY:-https://registry.npmmirror.com}"
BASELINE_FILE="$DEPLOY_DIR/.last-deploy-commit"
LOCK_FILE="/tmp/smart-research-test-deploy.lock"
SDK_ASSETS_DIR="${SDK_ASSETS_DIR:-$DEPLOY_DIR/sdk-assets}"   # 公开树取件落点（离线时指到手工下好的目录）
MAVEN_IMAGE="maven:3.9-eclipse-temurin-17"
NODE_IMAGE="node:18-alpine"
#   SKIP_E2E     1=部署后跳过 E2E 冒烟（默认 0=自动触发）
#   E2E_SUITE    E2E 套件（默认 lite；可选 all/1/2/clean）
#   E2E_RUNNER   run_e2e.sh 绝对路径；默认与本脚本同目录
SKIP_E2E="${SKIP_E2E:-0}"
E2E_SUITE="${E2E_SUITE:-lite}"
E2E_RUNNER="${E2E_RUNNER:-$SCRIPT_DIR/run_e2e.sh}"

log(){ echo "[$(date '+%F %T')] $*"; }
warn(){ log "WARN: $*"; }
die(){ log "FATAL: $*"; exit 1; }

command -v docker >/dev/null || die "docker 不可用（确认部署用户已加入 docker 组并重登录）"
docker info >/dev/null 2>&1 || die "docker daemon 不可达"

# ---- 并发锁（10 分钟过期，仿灰度）----
if [ -f "$LOCK_FILE" ]; then
  age=$(( $(date +%s) - $(stat -c %Y "$LOCK_FILE" 2>/dev/null || echo 0) ))
  if [ "$age" -lt 600 ] && kill -0 "$(cat "$LOCK_FILE" 2>/dev/null)" 2>/dev/null; then
    die "已有部署进行中(pid $(cat "$LOCK_FILE"))"
  fi
  warn "清理过期锁"
fi
echo $$ > "$LOCK_FILE"

FAILED=0
trap 'rm -f "$LOCK_FILE"; [ "${FAILED:-1}" -eq 1 ] && warn "部署未成功，基线不更新（下次从同基线重试）"' EXIT

# ---- step_git: fetch + 检出到 test-deploy 分支 ----
log "step_git: fetch + 检出 $REF"
cd "$REPO_DIR"
git fetch "$DEPLOY_REMOTE"
# 还原上次构建铺的 static（tracked 但每次构建重生成），避免挡 checkout
git checkout -- "$REPO_SUB/agents/lead-agent/static" 2>/dev/null || true
DIRTY=$(git status --porcelain | grep -v '^??' | grep -v "$REPO_SUB/agents/lead-agent/static/" || true)
[ -n "$DIRTY" ] && die "工作区有未提交改动，拒绝覆盖:\n$DIRTY"
git checkout -B test-deploy "$REF" || die "检出 $REF 失败（常见原因：untracked 文件与目标分支冲突，按 git 提示清理后重试）"
SHA=$(git rev-parse --short=7 HEAD)
log "部署版本: $SHA"
SRC="$REPO_DIR/$REPO_SUB"

# ---- 模块存在性探测（必须在 checkout 之后）----
# 判定对象是本次要构建的工作树：放在 checkout 之前探到的是上一版检出结果，
# 分支切换后目录可能新增/消失，导致 -pl 列表与实际工作树不一致而 reactor 直接失败。
# xindai-credit 子智能体模块已不在仓内（finance 与公开树都没有 agents/xindai-credit）。
# 保留开关但按目录存在性降级，避免 -pl 列表命中不存在的模块导致 reactor 直接失败。
HAVE_XINDAI=0
[ -d "$SRC/agents/xindai-credit" ] && HAVE_XINDAI=1
if [ "$RUN_A2A_AGENTS" = "1" ] && [ "$HAVE_XINDAI" -eq 0 ]; then
  warn "RUN_A2A_AGENTS=1 但 agents/xindai-credit 不存在，本轮不拉子智能体"
  RUN_A2A_AGENTS=0
fi

# ---- 镜像清单 ----
# Java: "镜像名|agent目录|jar文件名"
JAVA_SERVICES=(
  "fin-lead-agent|agents/lead-agent|lead-agent-0.2.0.jar"
)
[ "$HAVE_XINDAI" -eq 1 ] && \
  JAVA_SERVICES+=("fin-xindai-credit|agents/xindai-credit|xindai-credit-agent-0.2.0.jar")
# Python 服务集：fin-report-rating 已随 !671 整模块退役、!679 摘净本脚本死接线（PY_SERVICES/
# NEED_RR/python 基座/健康检查/回滚）——保留因果注（!672 同族教训：模块删除必须连坐清理部署面，
# 否则 pipefail 下 docker build 死于不存在目录）。

# ---- step_check_m2: 上游制品检查 ----
[ -d "$HOME/.m2/repository/com/openjiuwen/agent-core-java" ] \
  || die "缺上游制品 ~/.m2/repository/com/openjiuwen（bootstrap tar 见方案五）"

# ---- step_gen_fragments: 已发布报告智能体 → writing 碎片生成（幂等）----
# 灰度链路 = 发布后 webhook 触发 gen-fragment-run.sh + cron 兜底（强绑定 /opt/smart-research 与 deploy.sh）。
# 测试环境简化为：每次部署前全量扫 published 定义 → node 容器跑 gen-fragment.mjs（defHash+tplHash 幂等，
# 无变更零动作）→ 有新增/变更碎片才强制重建前端（碎片是 untracked 产物，git diff 看不见，不能走增量判定）。
GEN_FRONT=0; GEN_SLUGS=""
GEN_TMP="$(mktemp -d)"
if [ ! -f "$DEPLOY_DIR/docker-compose.test.yml" ] || [ ! -f "$DEPLOY_DIR/.env" ]; then
  log "step_gen_fragments: skip（部署目录 compose/.env 未就绪，首次部署后生效）"
else
  # 注意：本脚本所有「VAR=$(grep ... .env)」都必须带 || true——键缺失时 grep 返回 1，
  # pipefail 会把它传播成赋值语句的退出码，set -e 直接终止整个部署。
  TEST_DB_PW=$(grep -E '^TEST_DB_PASSWORD=' "$DEPLOY_DIR/.env" | head -1 | cut -d= -f2- | sed 's/^"\(.*\)"$/\1/') || true
  GEN_ROWS=$(cd "$DEPLOY_DIR" && docker compose -f docker-compose.test.yml --env-file .env exec -T mysql \
    mysql -uroot -p"$TEST_DB_PW" fin_framework --default-character-set=utf8mb4 -N -B \
    -e "SELECT agent_id, agent_name, REPLACE(REPLACE(TO_BASE64(definition_json), CHAR(10), ''), CHAR(13), '') FROM agent_definitions WHERE status='published'" 2>/dev/null || true)
  if [ -z "$GEN_ROWS" ]; then
    log "step_gen_fragments: 无 published 定义（或 mysql 未就绪），跳过"
    rm -rf "$GEN_TMP"
  else
    # 碎片生成驱动：装配 config（agentName/defHash 注入 + 非 writing 定义跳过）→ 委托 gen-fragment.mjs
    cat > "$GEN_TMP/gen-driver.mjs" <<'DRV'
import fs from 'fs'; import cp from 'child_process';
const d = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
if (!(d.template && d.template.sections && d.template.sections.length)) {
  console.log('SKIP: no template.sections (non-writing)'); process.exit(0);
}
d.agentName = process.env.AN || d.agentName || '';
d.defHash = process.env.DH || '';
fs.mkdirSync('/app/.gen-tmp', { recursive: true });
const cfg = '/app/.gen-tmp/config.json';
fs.writeFileSync(cfg, JSON.stringify(d));
const r = cp.spawnSync('node', ['scripts/gen-fragment.mjs', '--file', cfg], { stdio: 'inherit' });
process.exit(r.status || 0);
DRV
    log "step_gen_fragments: 扫描 published 定义..."
    while IFS=$'\t' read -r aid aname ab64; do
      [ -n "$aid" ] || continue
      def_json=$(printf '%s' "$ab64" | tr -d '[:space:]' | base64 -d 2>/dev/null) || { warn "[$aid] definition base64 解码失败，跳过"; continue; }
      dh=$(printf '%s' "$def_json" | sha1sum | awk '{print substr($1,1,12)}')
      printf '%s' "$def_json" > "$GEN_TMP/def-$aid.json"
      out=$(docker run --rm -v "$SRC/dryrun":/app -w /app -v "$GEN_TMP":/w \
              -e AN="$aname" -e DH="$dh" "$NODE_IMAGE" \
              node /w/gen-driver.mjs "/w/def-$aid.json" 2>&1) \
        || warn "[$aid] 碎片生成异常（exit=$?），继续"
      rm -f "$GEN_TMP/def-$aid.json"
      printf '%s\n' "$out" | sed 's/^/  /'
      slug=$(printf '%s\n' "$out" | grep -oE 'GENERATED: dryrun/[a-z0-9-]+/' | sed -E 's|.*/([a-z0-9-]+)/|\1|' | head -1 || true)
      if [ -n "$slug" ]; then
        GEN_FRONT=1; GEN_SLUGS="$GEN_SLUGS $slug"
        log "[$aid] GENERATED → dryrun/$slug/"
      fi
    done <<< "$GEN_ROWS"
    rm -rf "$GEN_TMP"
  fi
fi

# ---- 增量判定（基线 SHA → 影响的镜像；路径已剥离 REPO_SUB 前缀）----
FIRST=1
CHANGED=""
if [ -f "$BASELINE_FILE" ]; then
  BASE=$(cat "$BASELINE_FILE")
  if CHANGED=$(git diff --name-only "$BASE" "$SHA" -- "$REPO_SUB" 2>/dev/null | sed "s|^$REPO_SUB/||"); then
    FIRST=0
  else
    warn "基线 $BASE 不可用（diff 失败）→ 全量构建"
  fi
fi
NEED_LEAD=1; NEED_XINDAI=$HAVE_XINDAI
NEED_MVN=1; NEED_FRONT=1
if [ "$FIRST" -eq 0 ]; then
  NEED_LEAD=0; NEED_XINDAI=0
  NEED_MVN=0; NEED_FRONT=0
  # 命中判定禁 `| grep -q` 直连（!648 同族坑，build-push-images.sh 已收口同款；!679 摘 rr 时
  # 未动本行=残留）：pipefail 下 grep -q 命中首行即退，上游 echo 在途输出收 SIGPIPE(141)
  # → 整条管道判负 = 有命中判否 → 增量重建被静默跳过；小 diff 测不出，大 diff 必踩。
  hit(){ [ -n "$(echo "${CHANGED:-}" | grep -E "$1" || true)" ]; }
  # agents/framework/ 覆盖六域（framework-sdk 空 jar 桥已退役；旧模式只匹配 framework-sdk
  # = 六域变更不触发重建的存量盲区，随拆桥同批收口）
  hit '^(pom\.xml|agents/framework/|agents/model-gateway/)' && {
    NEED_LEAD=1; NEED_XINDAI=$HAVE_XINDAI; NEED_MVN=1; }
  hit '^dryrun/(admin|user)/'      && { NEED_FRONT=1; }
  hit '^agents/lead-agent/'        && { NEED_LEAD=1; NEED_MVN=1; }   # lead 改动必须重编 jar（只重建镜像会打进旧 jar）
  hit '^agents/xindai-credit/'     && { NEED_XINDAI=$HAVE_XINDAI; NEED_MVN=1; }
  # 公开树取件/装配脚本或配置变了 ⇒ 必须重跑 step_sdk_assets（它挂在 NEED_MVN 上）
  hit '^tools/deploy/(install-sdk-jars\.sh|sdk-release\.conf)$' && { NEED_MVN=1; }
  [ "$NEED_FRONT" -eq 1 ] && NEED_LEAD=1    # 前端烤进 lead 镜像
  [ "$NEED_LEAD" -eq 1 ] && NEED_FRONT=1    # lead 镜像重建必重建前端（否则 git checkout 后落回提交的旧 static）
  log "增量判定: mvn=$NEED_MVN front=$NEED_FRONT lead=$NEED_LEAD xindai=$NEED_XINDAI"
else
  log "首次部署/无基线 → 全量构建"
fi
[ "$GEN_FRONT" -eq 1 ] && { NEED_FRONT=1; NEED_LEAD=1; log "新增/变更碎片:$GEN_SLUGS → 强制重建前端（烤进 lead 镜像）"; }

# ---- 基础镜像保障（dockerhub 直连不稳，缺则经 DOCKER_MIRROR 加速拉取）----
ensure_base_image(){  # $1=dockerhub 官方镜像名
  docker image inspect "$1" >/dev/null 2>&1 && return 0
  if [ -n "$DOCKER_MIRROR" ]; then
    log "拉取基础镜像 $1（经 $DOCKER_MIRROR 加速）"
    docker pull "$DOCKER_MIRROR/library/$1" || die "拉取 $1 失败（可尝试 DOCKER_MIRROR= 置空直连官方）"
    docker tag "$DOCKER_MIRROR/library/$1" "$1"
  else
    log "拉取基础镜像 $1（官方源）"
    docker pull "$1" || die "拉取 $1 失败"
  fi
}
if [ "$NEED_MVN" -eq 1 ] || [ "$NEED_LEAD" -eq 1 ] || [ "$NEED_XINDAI" -eq 1 ]; then
  ensure_base_image "eclipse-temurin:17-jre"
fi

# ---- step_sdk_assets（m2 缺 frc-sdk 单 jar 时：取件并装进 m2）----
# E1 后源码仓与公开树同构：lead 只依赖 frc-sdk 坐标。源码仓 agents/framework 目录虽在
# （SDK 流水线输入 pom-sdk.xml 用），应用 reactor 并不构建它——不能按目录存在性跳过本步，
# 否则 step_build_jars 会死于缺 com.openjiuwen:frc-sdk。
# 取件在**宿主**（宿主有 curl/wget），装配在 **maven 容器**（部署机无宿主 mvn，见 step_build_jars），
# 两者共用同一个 ~/.m2 bind mount ⇒ 随后 step_build_jars 解析得到。
# 版本配套由 install-sdk-jars.sh 把关：版本取自树根 pom 的 <sdk.version>，附件名精确匹配，缺则 fail-closed。
SDK_VER="$(sed -n 's:.*<sdk.version>\(.*\)</sdk.version>.*:\1:p' "$SRC/pom.xml" | head -1 | tr -d ' \t')"
if [ -f "$HOME/.m2/repository/com/openjiuwen/frc-sdk/$SDK_VER/frc-sdk-$SDK_VER.jar" ]; then
  log "step_sdk_assets: skip（m2 已有 frc-sdk $SDK_VER）"
elif [ "$NEED_MVN" -ne 1 ]; then
  log "step_sdk_assets: skip（Java 未变更，无需重装 jar）"
else
  log "step_sdk_assets: 取件 + 装配 frc-sdk 单 jar"
  mkdir -p "$SDK_ASSETS_DIR"
  sh "$SRC/tools/deploy/install-sdk-jars.sh" --fetch --assets "$SDK_ASSETS_DIR" \
    || die "SDK 取件失败（见上方 [FAIL]；离线可先手工下好附件再设 SDK_ASSETS_DIR 指向它）"
  docker run --rm \
    -v "$SRC":/src -w /src \
    -v "$HOME/.m2":/root/.m2 \
    -v "$SDK_ASSETS_DIR":/sdk-assets \
    -v "$SCRIPT_DIR/mvn-settings-test.xml":/opts/settings.xml:ro \
    -e MVN_EXTRA="-s /opts/settings.xml" \
    "$MAVEN_IMAGE" \
    sh tools/deploy/install-sdk-jars.sh --d2 --assets /sdk-assets \
    || die "SDK 装配失败（见上方 [FAIL]）"
  log "step_sdk_assets: 完成"
fi

# ---- step_build_jars（maven 容器，挂宿主 m2 + aliyun settings）----
if [ "$NEED_MVN" -eq 1 ]; then
  log "step_build_jars: maven 容器构建 Java agent（约 3-8 分钟）"
  modules="agents/lead-agent"
  [ "$HAVE_XINDAI" -eq 1 ] && modules="$modules,agents/xindai-credit"
  docker run --rm \
    -v "$SRC":/src -w /src \
    -v "$HOME/.m2":/root/.m2 \
    -v "$SCRIPT_DIR/mvn-settings-test.xml":/opts/settings.xml:ro \
    -e MAVEN_OPTS="-Xmx1024m" \
    "$MAVEN_IMAGE" \
    mvn -q -B -s /opts/settings.xml \
        -pl "$modules" \
        -am package -DskipTests
  log "step_build_jars: 完成"
else
  log "step_build_jars: skip（Java 未变更）"
fi

# ---- step_build_frontend（node 容器；user 需挂 dryrun/ 父目录供 vite @fragments 别名）----
build_front(){  # $1=admin|user
  log "step_build_frontend: $1"
  local mount_src workdir npm_pre=""
  if [ "$1" = "user" ]; then
    mount_src="$SRC/dryrun"; workdir="/app/user"    # 挂 dryrun/ 父目录（vite @fragments 别名指向 ../）
  else
    mount_src="$SRC/dryrun/admin"; workdir="/app"
  fi
  [ -n "$NPM_REGISTRY" ] && npm_pre="npm config set registry $NPM_REGISTRY && "
  docker run --rm \
    -v "$mount_src":/app -w "$workdir" \
    -v fin-test-npm-cache:/root/.npm \
    -e NODE_OPTIONS="--max-old-space-size=2048" \
    "$NODE_IMAGE" \
    sh -c "${npm_pre}npm install --no-audit --no-fund && npm run build"
  [ -f "$SRC/dryrun/$1/dist/index.html" ] || die "$1 dist 缺 index.html"
}
if [ "$NEED_FRONT" -eq 1 ]; then
  build_front admin
  build_front user
  # 铺 lead 镜像 context 的 static（admin→根, user→user/ 子目录）
  rm -rf "$SRC/agents/lead-agent/static"
  mkdir -p "$SRC/agents/lead-agent/static/user"
  cp -r "$SRC/dryrun/admin/dist/." "$SRC/agents/lead-agent/static/"
  cp -r "$SRC/dryrun/user/dist/." "$SRC/agents/lead-agent/static/user/"
  log "static 铺设完成: $(du -sh "$SRC/agents/lead-agent/static" | cut -f1)"
else
  log "step_build_frontend: skip（前端未变更）"
fi

# ---- step_build_images（先保回滚点 :test-prev，再构建 :test）----
retag_prev(){  # $1=镜像名
  if docker image inspect "$1:test" >/dev/null 2>&1; then
    docker tag "$1:test" "$1:test-prev"
  fi
}
NEED_ANY_IMG=0
for svc in "${JAVA_SERVICES[@]}"; do
  img="${svc%%|*}"; dir="${svc#*|}"; dir="${dir%%|*}"; jar="${svc##*|}"
  case "$img" in
    fin-lead-agent)        need=$NEED_LEAD ;;
    fin-xindai-credit)     need=$NEED_XINDAI ;;
  esac
  [ "$need" -eq 1 ] || continue
  NEED_ANY_IMG=1
  [ -f "$SRC/$dir/target/$jar" ] || die "缺 $dir/target/$jar（mvn 构建未产出？）"
  retag_prev "$img"
  log "docker build $img:test-$SHA"
  docker build -t "$img:test-$SHA" -t "$img:test" "$SRC/$dir"
done
[ "$NEED_ANY_IMG" -eq 0 ] && log "无镜像需要重建"

# ---- step_deploy（同步 compose/schema 到部署目录后 up）----
log "step_deploy: compose up（profile=$PROFILE）"
mkdir -p "$DEPLOY_DIR"
cp "$SRC/tools/deploy/docker-compose.test.yml" "$DEPLOY_DIR/docker-compose.test.yml"
cp "$SRC/tools/deploy/schema.sql" "$DEPLOY_DIR/schema.sql"
[ -f "$DEPLOY_DIR/.env" ] || die "缺 $DEPLOY_DIR/.env（参照 tools/deploy/env.test.example 配置）"
cd "$DEPLOY_DIR"
COMPOSE_ARGS=(-f docker-compose.test.yml --env-file .env)
[ "$PROFILE" = "full" ] && COMPOSE_ARGS+=(--profile full)
[ "$RUN_A2A_AGENTS" = "1" ] && COMPOSE_ARGS+=(--profile a2a)
docker compose "${COMPOSE_ARGS[@]}" up -d --remove-orphans

# ---- step_seed_skills（技能包预置：首次空库自动注入，幂等不覆盖环境内数据）----
# 种子来源：tools/deploy/seed/skills/（灰度 123 导出的 27 个技能 zip + skill 表行 INSERT IGNORE）。
# 仅当 skill 表为空时注入——测试环境后续手动上传/修改的技能不会被覆盖。
SEED_SRC="$SRC/tools/deploy/seed/skills"
if [ ! -f "$SEED_SRC/skill-rows.sql" ] || [ ! -d "$SEED_SRC/zips" ]; then
  log "step_seed_skills: skip（仓库无种子包）"
else
  log "step_seed_skills: 等待 mysql 就绪（首启含 schema 初始化，最长 120s）..."
  mysql_ready=0
  for i in $(seq 1 60); do
    if docker compose -f docker-compose.test.yml --env-file .env exec -T mysql \
       mysqladmin ping -h localhost --silent 2>/dev/null; then mysql_ready=1; break; fi
    sleep 2
  done
  [ "$mysql_ready" -eq 1 ] || die "mysql 120s 未就绪，种子步骤中止（保留空库，修复后重跑）"
  TEST_DB_PW=$(grep -E '^TEST_DB_PASSWORD=' "$DEPLOY_DIR/.env" | head -1 | cut -d= -f2- | sed 's/^"\(.*\)"$/\1/') || true
  # || true：首次部署时 skill 表尚未创建，docker compose exec 返回非 0，pipefail 会让
  # 赋值直接触发 set -e 静默退出；空值走下面「无数据 → 注入种子」分支才是正确行为。
  SKILL_CNT=$(docker compose -f docker-compose.test.yml --env-file .env exec -T mysql \
    mysql -uroot -p"$TEST_DB_PW" fin_framework -N -B -e "SELECT COUNT(*) FROM skill" 2>/dev/null | tr -d '[:space:]') || true
  if [ -n "$SKILL_CNT" ] && [ "$SKILL_CNT" -gt 0 ]; then
    log "step_seed_skills: skip（skill 表已有 $SKILL_CNT 条）"
  else
    docker compose -f docker-compose.test.yml --env-file .env exec -T mysql \
      mysql -uroot -p"$TEST_DB_PW" fin_framework --default-character-set=utf8mb4 \
      < "$SEED_SRC/skill-rows.sql" \
      && log "step_seed_skills: skill 表种子注入完成"
    TEST_MINIO_USER=$(grep -E '^TEST_MINIO_USER=' "$DEPLOY_DIR/.env" | head -1 | cut -d= -f2- | sed 's/^"\(.*\)"$/\1/') || true
    TEST_MINIO_PASSWORD=$(grep -E '^TEST_MINIO_PASSWORD=' "$DEPLOY_DIR/.env" | head -1 | cut -d= -f2- | sed 's/^"\(.*\)"$/\1/') || true
    docker image inspect minio/mc:latest >/dev/null 2>&1 || docker pull minio/mc:latest >/dev/null 2>&1
    docker run --rm --network "$(basename "$DEPLOY_DIR")_default" \
      -v "$SEED_SRC/zips":/zips:ro \
      -e "MC_HOST_s=http://${TEST_MINIO_USER}:${TEST_MINIO_PASSWORD}@minio:9000" \
      minio/mc:latest mirror /zips s/skills --overwrite \
      && log "step_seed_skills: minio 技能包同步完成（$(ls "$SEED_SRC/zips" | wc -l) 个）"
  fi
fi

# ---- step_seed_users（预置用户种子：密码固定 Admin@123，幂等覆盖，每次部署回归）----
# sys_user 由 JPA 建表（lead 启动后），故种子须在 lead 启动后应用；ON DUPLICATE KEY UPDATE 每次
# 都把密码回归 Admin@123，根治「首启动吃错 env 的 JWT_DEFAULT_PASSWORD（曾为 123456）」的预置密码漂移。
USER_SEED_SQL="$SRC/tools/deploy/seed/user-rows.sql"
if [ ! -f "$USER_SEED_SQL" ]; then
  log "step_seed_users: skip（仓库无 seed/user-rows.sql）"
else
  log "step_seed_users: 等待 mysql 就绪..."
  mysql_ready=0
  for i in $(seq 1 60); do
    if docker compose -f docker-compose.test.yml --env-file .env exec -T mysql \
       mysqladmin ping -h localhost --silent 2>/dev/null; then mysql_ready=1; break; fi
    sleep 2
  done
  if [ "$mysql_ready" -eq 1 ]; then
    TEST_DB_PW=$(grep -E '^TEST_DB_PASSWORD=' "$DEPLOY_DIR/.env" | head -1 | cut -d= -f2- | sed 's/^"\(.*\)"$/\1/') || true
    docker compose -f docker-compose.test.yml --env-file .env exec -T mysql \
      mysql -uroot -p"$TEST_DB_PW" fin_framework --default-character-set=utf8mb4 \
      < "$USER_SEED_SQL" \
      && log "step_seed_users: 预置用户注入完成（密码 Admin@123）"
  else
    warn "step_seed_users: mysql 未就绪，跳过用户种子"
  fi
fi

# ---- step_health（端口探活 + lead HTTP 200，仿灰度 /dev/tcp 模式）----
health_port(){  # $1=port $2=name
  local i=0
  while [ "$i" -lt 45 ]; do
    (echo > /dev/tcp/127.0.0.1/"$1") 2>/dev/null && { log "  ✓ $2 (port $1)"; return 0; }
    sleep 2; i=$((i+1))
  done
  warn "  ✗ $2 (port $1) 120s 内未就绪"; FAILED=1; return 1
}
log "step_health: 健康检查（最多 ~2 分钟/服务）"
health_port 8080 lead-agent || true
if [ "$RUN_A2A_AGENTS" = "1" ]; then
  health_port 18090 xindai-credit || true
fi
if command -v curl >/dev/null; then
  log "lead HTTP 就绪轮询（Spring Boot 启动需 30-90s，最长等 120s）"
  i=0; code="000"
  while [ "$i" -lt 24 ]; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 http://127.0.0.1:8080/ || true)
    [ "$code" = "200" ] && break
    sleep 5; i=$((i+1))
  done
  log "lead HTTP 状态: $code"
  [ "$code" = "200" ] || { warn "lead HTTP 120s 内未就绪"; FAILED=1; }
fi

# ---- finalize（成功写基线；失败回滚 :test-prev → :test）----
if [ "$FAILED" -eq 0 ]; then
  echo "$SHA" > "$BASELINE_FILE"
  docker image prune -f >/dev/null 2>&1 || true
  log "✅ 部署成功: $SHA（profile=$PROFILE）"
  log "QA 入口: http://<本机IP>:8080/ (admin)  /user/ (用户端)——浏览器用服务器外部可达 IP 访问"

  # ---- step_e2e: 部署后 E2E 冒烟（独立变量，不碰 FAILED——部署已成功，基线已写）----
  if [ "$SKIP_E2E" != "1" ] && [ -n "$E2E_RUNNER" ] && [ -f "$E2E_RUNNER" ]; then
    log "step_e2e: E2E 冒烟开始（suite=$E2E_SUITE，约 10-20 分钟）"
    E2E_RC=0
    bash "$E2E_RUNNER" "$E2E_SUITE" || E2E_RC=$?
    if [ "$E2E_RC" -eq 0 ]; then
      log "✅ E2E 冒烟通过"
    else
      log "❌ E2E 冒烟失败（rc=$E2E_RC）——部署本身已成功不回滚，报告见 e2e-reports/latest/"
    fi
    exit "$E2E_RC"
  elif [ "$SKIP_E2E" != "1" ]; then
    warn "step_e2e: 未找到 run_e2e.sh（$E2E_RUNNER），跳过 E2E 冒烟"
  fi
else
  log "健康检查失败 → 回滚 :test-prev → :test 并重启"
  for svc in "${JAVA_SERVICES[@]}"; do
    img="${svc%%|*}"
    if docker image inspect "$img:test-prev" >/dev/null 2>&1; then
      docker tag "$img:test-prev" "$img:test"
    fi
  done
  cd "$DEPLOY_DIR" && docker compose "${COMPOSE_ARGS[@]}" up -d --remove-orphans || true
  exit 1
fi
