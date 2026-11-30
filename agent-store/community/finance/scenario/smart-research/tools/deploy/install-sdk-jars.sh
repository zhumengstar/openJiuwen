#!/usr/bin/env sh
# =============================================================================
# SDK 装配脚本（公开树取件 + 两步构建的「第一步」）
#
#   sh tools/deploy/install-sdk-jars.sh [选项]
#
# 选项：
#   --d1               装上游闭包（**仅打印指引，不代做** —— 见下）
#   --d2               把 🔴 单 jar（com.openjiuwen:frc-sdk）装进本地仓
#   --d3               mvn package
#   --fetch            只自取件到目标目录（幂等）
#   --assets <dir>     附件目录：手工模式（目录必须已存在）；也是 --fetch 的落点
#   --release <tag>    Release tag（四号解耦：tag ≠ 版本号，**不能推导**）
#   --print-config     只读探针：打印解析出的版本 / 仓坐标 / tag / URL 后退出
#   -h | --help
#
# 不给 --d1/--d2/--d3 时＝三个都跑（老写法）；只给 --fetch 时＝只取件。
#
# ── 版本配套（2026-10-26 新增）───────────────────────────────────────────────
#   · 版本真值源 = **树根 pom.xml 的 <sdk.version>**（铁律 A5：
#     frc-sdk 的 <revision> ≡ agent-store 的 <sdk.version> ≡ 附件名里的版本）。
#     脚本**不再硬编码版本**；要覆盖必须显式设 REV_SDK_OVERRIDE（会打警告）。
#   · 附件名按该版本**精确匹配**：只要 frc-sdk-<ver>.jar，缺了 fail-closed。
#   · 手工目录里有多个版本 ⇒ **挑匹配的用、其余告警**（不 fail）。
#   · **两条路（自取件 / 手工 --assets）走同一道校验闸**，手工不享受任何豁免。
#
# ── 取件地址（2026-10-30 固定）───────────────────────────────────────────────
#   · tools/deploy/sdk-release.conf 的 SDK_RELEASE_REPO = 制品仓 owner/repo。
#     交付物里已写入正确值 ⇒ **开箱即用，无需手填**；脚本**不自带默认坐标**，
#     取件源未配置就 fail-closed（不猜、不推导）。
#   · 仍兼容环境变量 SDK_RELEASE_REPO（覆盖 conf）与历史占位符
#     __YOUR_SDK_RELEASE_REPO__（视为未配置，fail-closed）。
#   · **不按 `git remote get-url origin` 推导**：交付仓的 origin 里没有 SDK 附件，
#     推导出的 URL 是 403 死链（2026-10-29 实测）。取件源只能显式给出。
#   · Release tag **不能推导**（四号解耦）：tag 形如 sdk-v0.3.2-9efea1458da9、制品是 frc-sdk-0.3.2.jar
#     这种错位是**设计内的**。⇒ 取件时必须由 --release / SDK_RELEASE_TAG / conf 给出。
#
# ── 依赖（客户机）────────────────────────────────────────────────────────────
#   sh + mvn + sha256sum（自取件另需 curl 或 wget）。
#   ⚠️ 刻意**不引 python / jq** ⇒ 不调 API 自动发现 tag，也**用不了服务端 digest 二次校验**。
#      代价＝**只能信侧车 .sha256**（相对作业包 07_fetch_jars.py 的强度降级，已写进文档）。
#
# ⚠️ **直接 mvn package 会挂** —— 🔴 源码不在树里、只有坐标在场，必须先 --d2 把 jar 补进本地仓。
# ⚠️ 2026-10-26 起 🔴 制品由 **7 个坐标收成 1 个**（R5 单 jar 化）：com.openjiuwen:frc-sdk。
#    七域（framework 六域 + standalone-mvp）已 shade 进这一个 jar，包名不变
#    ⇒ 消费方只需**一条**依赖（公共树 pom 同批改，见 §E1–E4）。
# =============================================================================
set -eu

G=com.openjiuwen
CONF_REL="tools/deploy/sdk-release.conf"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJ_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
ROOT_POM="$PROJ_DIR/pom.xml"
CONF="$PROJ_DIR/$CONF_REL"

ASSETS=""
DO1=""; DO2=""; DO3=""; DO_FETCH=""; PRINT_CONFIG=""
REV_SDK_OVERRIDE="${REV_SDK_OVERRIDE:-}"
MVN_EXTRA="${MVN_EXTRA:-}"
DL_KIND=""

usage() {
    cat <<'EOF'
用法: sh tools/deploy/install-sdk-jars.sh [--d1] [--d2] [--d3] [--fetch]
                                           [--assets <dir>] [--release <tag>] [--print-config]

  --d1 / --d2 / --d3   三步（不给任何一步 ⇒ 三步都跑）
  --fetch              只自取件到目标目录（幂等；不装不构建）
  --assets <dir>       附件目录（手工模式必须已存在；也是 --fetch 的落点）
  --release <tag>      Release tag（不能从版本号推导）
  --print-config       打印解析出的 版本 / 仓坐标 / tag / URL 后退出
EOF
}

# ---------------------------------------------------------------- 参数解析
while [ $# -gt 0 ]; do
    case "$1" in
        --d1) DO1=1 ;;
        --d2) DO2=1 ;;
        --d3) DO3=1 ;;
        --fetch) DO_FETCH=1 ;;
        --print-config) PRINT_CONFIG=1 ;;
        --assets|--release)
            [ $# -ge 2 ] || { echo "[FAIL] $1 需要一个值" >&2; exit 2; }
            case "$1" in
                --assets)  ASSETS="$2" ;;
                --release) SDK_RELEASE_TAG="$2" ;;
            esac
            shift ;;
        -h|--help) usage; exit 0 ;;
        --*) echo "[FAIL] 未知参数：$1（-h 看用法）" >&2; exit 2 ;;
        *) ASSETS="$1" ;;   # 兼容老写法：位置参数＝附件目录
    esac
    shift
done

[ -n "$ASSETS" ] || ASSETS="${SDK_ASSETS:-}"

# ---------------------------------------------------------------- 配置解析
# conf 提供默认值；**env / 命令行已给的优先**（先存 env，source conf，再盖回来）。
# 取件仓坐标按以下顺序取第一个非空项：
#   env SDK_RELEASE_REPO > conf SDK_RELEASE_REPO（脚本不内置默认坐标）
_ENV_REPO="${SDK_RELEASE_REPO:-}"
_ENV_TAG="${SDK_RELEASE_TAG:-}"
_ENV_BASE="${SDK_RELEASE_BASE:-}"
if [ -f "$CONF" ]; then
    # shellcheck disable=SC1090
    . "$CONF"
fi
[ -n "$_ENV_REPO" ] && SDK_RELEASE_REPO="$_ENV_REPO"
[ -n "$_ENV_TAG" ] && SDK_RELEASE_TAG="$_ENV_TAG"
[ -n "$_ENV_BASE" ] && SDK_RELEASE_BASE="$_ENV_BASE"
: "${SDK_RELEASE_REPO:=}"
: "${SDK_RELEASE_TAG:=}"
: "${SDK_RELEASE_BASE:=https://gitcode.com}"
SDK_RELEASE_BASE="${SDK_RELEASE_BASE%/}"

read_sdk_version() {   # 树根 pom 的 <sdk.version>；读不到输出空（开发树形状）
    [ -f "$ROOT_POM" ] || return 0
    # 精确匹配 <sdk.version>：<a2a-sdk.version> 里的 "sdk.version" 前面是 '-' 不是 '<'，不会误命中
    sed -n 's/.*<sdk\.version>[[:space:]]*\([^<]*[^<[:space:]]\)[[:space:]]*<\/sdk\.version>.*/\1/p' \
        "$ROOT_POM" | head -1
}

resolve_repo() {   # → owner/repo（不含 host）；未配置 / 占位符 ⇒ 输出空
    # 取件源只认 env / conf；未配置就返回空，交给 fetch_release fail-closed。
    # ⚠️ 刻意**不**回落到 `git remote get-url origin` —— 交付仓的 origin 没有 SDK 附件，
    #    推导出的 URL 会 403（2026-10-29 实测）。
    _raw=""
    if [ -n "${_ENV_REPO:-}" ]; then
        _raw="$_ENV_REPO"
    elif [ -n "${SDK_RELEASE_REPO:-}" ]; then
        _raw="$SDK_RELEASE_REPO"
    fi
    # 空串 / 历史占位符 ⇒ 未配置（保持 __YOUR_SDK_RELEASE_REPO__ 的旧语义）
    if [ -z "$_raw" ] || [ "$_raw" = "__YOUR_SDK_RELEASE_REPO__" ]; then
        return 0
    fi
    printf '%s\n' "$_raw"
}

TREE_VER="$(read_sdk_version)"
if [ -n "$REV_SDK_OVERRIDE" ]; then
    VER="$REV_SDK_OVERRIDE"
    echo "  ⚠️ REV_SDK_OVERRIDE=$REV_SDK_OVERRIDE 覆盖了树里的 <sdk.version>（树值：${TREE_VER:-<无>}）" >&2
else
    VER="$TREE_VER"
fi
REPO="$(resolve_repo)"
TAG="$SDK_RELEASE_TAG"
ASSETS_DIR="${ASSETS:-$PROJ_DIR/sdk-assets}"

print_config() {
    echo "PROJ_DIR    = $PROJ_DIR"
    echo "TREE_VER    = ${TREE_VER:-<空>}   # 树根 pom 的 <sdk.version>（空 = 开发树形状）"
    echo "VER         = ${VER:-<空>}   # 实际使用（REV_SDK_OVERRIDE 可覆盖）"
    echo "REPO        = ${REPO:-<空：取件源未配置，见 $CONF_REL>}   # 取件仓坐标 owner/repo"
    echo "TAG         = ${TAG:-<空>}   # Release tag（不能从版本号推导）"
    echo "BASE        = $SDK_RELEASE_BASE"
    echo "ASSETS_DIR  = $ASSETS_DIR"
    if [ -n "${VER:-}" ] && [ -n "${REPO:-}" ] && [ -n "${TAG:-}" ]; then
        echo "JAR_URL     = $SDK_RELEASE_BASE/$REPO/releases/download/$TAG/frc-sdk-$VER.jar"
    else
        echo "JAR_URL     = <无法拼出：VER / REPO / TAG 有缺>"
    fi
}

if [ -n "$PRINT_CONFIG" ]; then
    print_config
    exit 0
fi

if [ -z "${DO1:-}${DO2:-}${DO3:-}${DO_FETCH:-}" ]; then
    DO1=1; DO2=1; DO3=1
fi

# ---------------------------------------------------------------- 工具
die() { echo "[FAIL] $*" >&2; exit 1; }
warn() { echo "  ⚠️ $*" >&2; }

list_jars() {   # $1=目录 → 逗号分隔的 *.jar 名（无则「(无 .jar)」）
    out=""
    for f in "$1"/*.jar; do
        [ -e "$f" ] || continue
        out="$out $(basename "$f")"
    done
    if [ -n "$out" ]; then printf '%s' "$out"; else printf '(无 .jar)'; fi
}

install_artifact() {   # $1=artifactId $2=version $3=jar
    echo "  install:install-file $1:$2"
    # ⚠️ **这条会把该坐标的 pom 覆盖成 stub**（实测 2026-10-22：
    #    framework-core 的真 pom 2103 B → 473 B，standalone-mvp 10250 B → 482 B）。
    #    为什么必须这样：发布**不附 pom**（🔴 源码与 pom 都不过网），本地仓里没有 pom 时
    #    install:install-file 要么报「pomFile 或 generatePom 缺失」，要么解析不到坐标。
    #    代价 = 🔴 制品的**传递依赖不继承** —— 公共树必须自己把要用的依赖声明全
    #    （根 pom 的 dependencyManagement ＋ 🟢 模块自己的 <dependencies>）。
    #    ⇒ 反过来说：**开发机别随手跑 --d2** —— 你本地仓里那份真 pom 会被盖掉。
    # shellcheck disable=SC2086
    mvn -q install:install-file \
        -Dfile="$3" \
        -DgroupId="$G" -DartifactId="$1" -Dversion="$2" -Dpackaging=jar \
        -DgeneratePom=true ${MVN_EXTRA:-}
}

# ---------------------------------------------------------------- 校验闸（两条路唯一入口）
SELECTED_JAR=""
verify_assets() {   # $1=目录 $2=树要的版本；成功则设 SELECTED_JAR
    d="$1"; want="$2"
    [ -d "$d" ] || die "附件目录不存在：$d"

    match=""; others=""
    for f in "$d"/frc-sdk-*.jar; do
        [ -e "$f" ] || continue
        v="$(basename "$f")"; v="${v#frc-sdk-}"; v="${v%.jar}"
        if [ "$v" = "$want" ]; then match="$f"; else others="$others $v"; fi
    done
    [ -n "$match" ] || die "附件目录里没有 frc-sdk-$want.jar（树要 $want）。目录内实际：$(list_jars "$d")"
    [ -z "$others" ] || warn "附件目录里还有**不匹配**的 frc-sdk 版本（已忽略）：$others"

    sc="$match.sha256"
    [ -f "$sc" ] || die "缺侧车 $(basename "$sc") —— 不校验不敢装（附件发布必须带 .sha256）"
    ( cd "$d" && sha256sum -c "$(basename "$sc")" >/dev/null ) \
        || die "sha256 校验不过：$(basename "$sc")（jar 与侧车不符）"

    for legacy in framework-core framework-rag framework-citation framework-quality \
                  framework-rating framework-skill standalone-mvp; do
        for f in "$d"/"$legacy"-*.jar; do
            [ -e "$f" ] || continue
            warn "附件目录里混有**旧坐标**制品（已忽略）：$(basename "$f") —— 2026-10-26 起七域已收进 frc-sdk 单 jar"
        done
    done

    SELECTED_JAR="$match"
}

# ---------------------------------------------------------------- 自取件
download() {   # $1=url $2=目标文件；失败即 die（半成品不留）
    tmp="$2.part"
    rm -f "$tmp"
    case "$DL_KIND" in
        curl) curl -fsSL --retry 2 -o "$tmp" "$1" || { rm -f "$tmp"; die "下载失败（HTTP 非 2xx 或网络不通）：$1"; } ;;
        wget) wget -q -O "$tmp" "$1" || { rm -f "$tmp"; die "下载失败：$1"; } ;;
    esac
    [ -s "$tmp" ] || { rm -f "$tmp"; die "下载到空文件：$1"; }
    mv "$tmp" "$2"
}

fetch_release() {   # $1=目标目录
    d="$1"
    [ -n "$VER" ] || die "取件需要版本号，但树里读不到 <sdk.version>（$ROOT_POM）—— 请显式设 REV_SDK_OVERRIDE"
    jar="$d/frc-sdk-$VER.jar"
    sc="$jar.sha256"
    mkdir -p "$d"

    # 幂等：jar + 侧车齐且自洽 ⇒ 整对跳过（避免留下与旧侧车「自洽」的陈旧 jar）
    # 刻意排在仓坐标校验之前：附件已预置（--assets）时不必先填 SDK_RELEASE_REPO。
    if [ -f "$jar" ] && [ -f "$sc" ] && ( cd "$d" && sha256sum -c "$(basename "$sc")" >/dev/null 2>&1 ); then
        echo "  ⏭ 跳过（已存在且校验通过）：frc-sdk-$VER.jar (+.sha256)"
        return 0
    fi

    [ -n "$REPO" ] || die "取件需要仓坐标，但取件源未配置 —— 请设 $CONF_REL 的 SDK_RELEASE_REPO=owner/repo，或传同名环境变量"
    [ -n "$TAG" ] || die "取件需要 Release tag，它**不能从版本号推导**（四号解耦）—— 请传 --release <tag>、设 SDK_RELEASE_TAG，或写进 $CONF_REL"

    if command -v curl >/dev/null 2>&1; then DL_KIND=curl
    elif command -v wget >/dev/null 2>&1; then DL_KIND=wget
    else die "取件需要 curl 或 wget（都没有）—— 请手工下载附件后用 --assets <目录> 走离线路径"
    fi

    base="$SDK_RELEASE_BASE/$REPO/releases/download/$TAG"

    rm -f "$jar" "$sc"
    echo "  ⬇ 下载：$base/frc-sdk-$VER.jar.sha256"
    download "$base/frc-sdk-$VER.jar.sha256" "$sc"
    echo "  ⬇ 下载：$base/frc-sdk-$VER.jar"
    download "$base/frc-sdk-$VER.jar" "$jar"
    # GitCode 发行版详情路由是 releases/<tag>；/releases/tag/<tag> 不存在，会落到前端 404
    echo "  页面：$SDK_RELEASE_BASE/$REPO/releases/$TAG"
}

# ---------------------------------------------------------------- 消费侧 pom 自检
check_consumer_poms() {   # $1=树要的版本；**仅在 <sdk.version> 在场的公开树形状下调用**
    bad=0
    for p in "$PROJ_DIR/pom.xml" "$PROJ_DIR/agents/lead-agent/pom.xml" "$PROJ_DIR/tools/search-sdk/pom.xml"; do
        [ -f "$p" ] || continue
        for a in framework-core framework-rag framework-citation framework-quality \
                 framework-rating framework-skill standalone-mvp; do
            if grep -q "<artifactId>$a</artifactId>" "$p"; then
                warn "${p#$PROJ_DIR/} 里仍有旧坐标 <artifactId>$a</artifactId> —— 公开树必须是单坐标 frc-sdk"
                bad=1
            fi
        done
    done
    [ "$bad" -eq 0 ] || die "消费侧 pom 还是旧 7 坐标口径；本次装的是单 jar frc-sdk:$1，两边**必须同批改**（见本脚本头部 §E1–E4）"
    la="$PROJ_DIR/agents/lead-agent/pom.xml"
    if [ -f "$la" ] && ! grep -q '<artifactId>frc-sdk</artifactId>' "$la"; then
        die "agents/lead-agent/pom.xml 里没有 <artifactId>frc-sdk</artifactId> —— 公开树应只依这一条"
    fi
}

# ---------------------------------------------------------------- D1 上游闭包
if [ -n "${DO1:-}" ]; then
    echo "== D1 装上游闭包（源码在 openJiuwen 开源组织，需先自行 clone 并 mvn install）"
    cat <<'EOF'
  本仓 pom.xml 明写构建前置：
    1) mvn install  agent-core-java      (0.1.14, 分支730)
    2) mvn install  agent-runtime-java   (0.1.1)
  a2a-java-sdk-* (1.0.0.Final) 从 Maven Central 自动拉。
  本脚本不代做 —— 上游仓地址与构建方式以上游 README 为准。
EOF
fi

# ---------------------------------------------------------------- D2 装 🔴 jar（+ 取件）
if [ -n "${DO2:-}" ] || [ -n "${DO_FETCH:-}" ]; then
    TARGET="$ASSETS_DIR"

    # 取件条件：显式 --fetch，或（要装 且 没给手工目录）⇒ 一条命令自取件
    if [ -n "${DO_FETCH:-}" ] || { [ -n "${DO2:-}" ] && [ -z "$ASSETS" ]; }; then
        echo "== 取件（自取件）：$TARGET"
        fetch_release "$TARGET"
    elif [ ! -d "$TARGET" ]; then
        die "附件目录不存在：$TARGET —— 手工模式请先把 frc-sdk-<ver>.jar 与 .sha256 下到这里；或去掉 --assets 走自取件"
    fi

    if [ -n "${DO2:-}" ]; then
        [ -n "$VER" ] || die "读不到 <sdk.version>（$ROOT_POM）—— --d2 只在公开树用；开发树请从源码构建。要用别的版本请显式设 REV_SDK_OVERRIDE"
        echo "== D2 装 🔴 jar（版本 $VER；附件目录 $TARGET）"
        verify_assets "$TARGET" "$VER"
        if [ -n "$TREE_VER" ]; then
            check_consumer_poms "$VER"
        fi
        install_artifact frc-sdk "$VER" "$SELECTED_JAR"

        # 契约 api jar（不混淆）—— **尚未产出**（T9/T14 落地后才有）。
        # 只有「改规则 / 写插件」才需要它；缺了不影响构建，但要**明确告警**而不是装死。
        if [ -f "$TARGET/api-$VER.jar" ]; then
            install_artifact "report-rule-api" "$VER" "$TARGET/api-$VER.jar"
        else
            echo "  ⚠️ 附件里没有 api-$VER.jar（契约 api jar = report-rule-api，**尚未产出**，见 T9/T14）。"
            echo "     只跑构建不需要它；要改规则 / 写插件才需要。"
        fi
        echo "  ✅ 已装 1 件：$G:frc-sdk:$VER"
    fi
fi

# ---------------------------------------------------------------- D3 构建
if [ -n "${DO3:-}" ]; then
    echo "== D3 mvn package"
    # shellcheck disable=SC2086
    mvn -DskipTests package ${MVN_EXTRA:-}
    echo
    echo "[OK] 构建完成。起镜像：docker compose build && docker compose up"
fi
