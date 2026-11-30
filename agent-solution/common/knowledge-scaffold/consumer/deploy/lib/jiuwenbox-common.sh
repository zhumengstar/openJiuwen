#!/usr/bin/env bash
# Shared read-only helpers for inspecting a running JiuwenBox container.
#
# The host only needs bash and docker. Everything that would require Python on
# the host (wheel metadata, JSON, the sandbox probe) is delegated to an
# interpreter inside a container, so offline hosts without Python still work.
#
# This file is meant to be sourced, not executed.

# load_installed() uses `declare -gA`, which needs bash 4.2. Fail with a readable
# message instead of "declare: -A: invalid option" halfway through a run.
if [ "${BASH_VERSINFO[0]:-0}" -lt 4 ] ||
    { [ "${BASH_VERSINFO[0]:-0}" -eq 4 ] && [ "${BASH_VERSINFO[1]:-0}" -lt 2 ]; }; then
    printf '错误：需要 bash 4.2 或更高版本，当前为 %s。\n' "${BASH_VERSION:-未知}" >&2
    exit 2
fi

JIUWENBOX_KEYWORD=jiuwenbox
DEFAULT_PYTHON_BIN=/usr/bin/python3
DEFAULT_JIUWENBOX_SOCKET=/run/jiuwenbox/jiuwenbox.sock
# Only the JiuwenBox image ships the sandbox runtime; this is what tells it apart
# from every other container that merely mounts the management socket.
JIUWENBOX_RUNTIME_MARKER=/app/sandbox-runtime/python

# Host-side commands every script relies on. Anything Python-related runs inside
# the container, so the host list stays to docker plus coreutils staples.
# dirname is deliberately absent: path resolution now uses shell built-ins, so
# requiring it would reject hosts that can run the toolkit just fine.
REQUIRED_HOST_TOOLS="docker awk sed grep tr sort head tail cut du date basename cat uname"

# pip gained --break-system-packages in 23.0 and --dry-run in 22.2.
MIN_PIP_BREAK_SYSTEM_MAJOR=23
MIN_PIP_DRY_RUN_MAJOR=22
MIN_PIP_DRY_RUN_MINOR=2

info() { printf '%s\n' "$*"; }
warn() { printf '%s\n' "$*" >&2; }
die() {
    printf '\n错误：%s\n' "$*" >&2
    exit 2
}

# Report every missing tool at once rather than dying on the first one mid-run.
require_host_tools() {
    local tool missing=""
    for tool in $REQUIRED_HOST_TOOLS; do
        command -v "$tool" >/dev/null 2>&1 || missing="$missing $tool"
    done
    [ -z "$missing" ] ||
        die "宿主机缺少以下命令，无法运行：${missing# }"
}

require_docker() {
    require_host_tools
    docker info >/dev/null 2>&1 ||
        die "无法连接 Docker daemon，请确认权限（是否需要 sudo）与服务状态。"
}

normalize_arch() {
    local value
    value=$(printf '%s' "${1:-}" | tr 'A-Z' 'a-z')
    case "$value" in
        amd64 | x86_64 | x64) printf 'x86_64' ;;
        arm64 | aarch64 | armv8l) printf 'aarch64' ;;
        i386 | i686) printf 'i686' ;;
        armv7l | armhf) printf 'armv7l' ;;
        '') printf 'unknown' ;;
        *) printf '%s' "$value" ;;
    esac
}

arch_family() {
    case "$(normalize_arch "${1:-}")" in
        x86_64 | i686) printf 'x86' ;;
        aarch64 | armv7l) printf 'arm' ;;
        *) normalize_arch "${1:-}" ;;
    esac
}

arch_label() {
    case "$(normalize_arch "${1:-}")" in
        x86_64) printf 'x86 / x86_64 / amd64' ;;
        i686) printf 'x86 / 32 位' ;;
        aarch64) printf 'arm / aarch64 / arm64' ;;
        armv7l) printf 'arm / 32 位' ;;
        *) normalize_arch "${1:-}" ;;
    esac
}

# Normalize a distribution name the way PEP 503 does.
canonical_name() {
    printf '%s' "${1:-}" | tr 'A-Z' 'a-z' | sed 's/[-_.][-_.]*/-/g'
}

host_arch() {
    if command -v uname >/dev/null 2>&1; then
        normalize_arch "$(uname -m)"
    else
        printf 'unknown'
    fi
}

# Warn only on a known mismatch. An undetectable host arch is not a mismatch.
print_arch_mismatch_warning() {
    local host=$1 container_family=$2
    [ "$host" != "unknown" ] || return 0
    [ "$(arch_family "$host")" != "$container_family" ] || return 0
    printf '  ! 宿主机(%s)与容器(%s)架构不同：wheel 必须按容器架构准备。\n' \
        "$(arch_family "$host")" "$container_family"
}

# resolve_container <explicit> <keyword> <role> <flag>
# Prefers an explicit name, then a container-name match, then an image match.
resolve_container() {
    local explicit=${1:-} keyword=${2:-} role=${3:-容器} flag=${4:---container}
    if [ -n "$explicit" ]; then
        printf '%s' "$explicit"
        return 0
    fi
    local name image lowered
    local -a by_name=() by_image=() candidates=()
    while IFS=$'\t' read -r name image; do
        [ -n "$name" ] || continue
        lowered=$(printf '%s' "$name" | tr 'A-Z' 'a-z')
        case "$lowered" in
            *"$keyword"*)
                by_name+=("$name")
                continue
                ;;
        esac
        lowered=$(printf '%s' "$image" | tr 'A-Z' 'a-z')
        case "$lowered" in
            *"$keyword"*) by_image+=("$name") ;;
        esac
    done < <(docker ps --format '{{.Names}}'$'\t''{{.Image}}')

    if [ ${#by_name[@]} -gt 0 ]; then
        candidates=("${by_name[@]}")
    elif [ ${#by_image[@]} -gt 0 ]; then
        candidates=("${by_image[@]}")
    fi
    if [ ${#candidates[@]} -eq 1 ]; then
        printf '%s' "${candidates[0]}"
        return 0
    fi
    if [ ${#candidates[@]} -eq 0 ]; then
        die "未找到正在运行的 ${role} 容器（关键字 '${keyword}'），请用 ${flag} 显式指定。"
    fi
    die "找到多个 ${role} 候选容器：${candidates[*]}；请用 ${flag} 显式指定。"
}

# inspect_container <name>
# Sets C_RUNNING C_STATUS C_HEALTH C_IMAGE_REF C_IMAGE_ID C_IMAGE_ARCH.
inspect_container() {
    local name=$1 output reference arch
    output=$(docker inspect --format \
        '{{.State.Running}}|{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{else}}-{{end}}|{{.Config.Image}}|{{.Image}}' \
        "$name" 2>/dev/null) || die "容器不存在或无法检查：$name"
    IFS='|' read -r C_RUNNING C_STATUS C_HEALTH C_IMAGE_REF C_IMAGE_ID <<<"$output"
    C_IMAGE_ARCH=unknown
    # .Image is the resolved image id, which can dangle after a rebuild; fall
    # back to the configured reference before giving up.
    for reference in "$C_IMAGE_ID" "$C_IMAGE_REF"; do
        [ -n "$reference" ] || continue
        if arch=$(docker image inspect --format '{{.Architecture}}' "$reference" 2>/dev/null); then
            C_IMAGE_ARCH=$(normalize_arch "$arch")
            break
        fi
    done
}

require_running() {
    local name=$1 role=$2
    inspect_container "$name"
    [ "$C_RUNNING" = "true" ] ||
        die "${role} 容器 '${name}' 当前状态为 ${C_STATUS}，未在运行，已中止。"
}

# Refuse to operate on anything that is not a JiuwenBox container. Other
# containers (backend, mcp) also mount the management socket, so the sandbox
# runtime directory is the discriminator. Pass an empty socket path to check the
# marker only.
require_jiuwenbox_container() {
    local name=$1 socket=${2-$DEFAULT_JIUWENBOX_SOCKET}
    docker exec "$name" test -d "$JIUWENBOX_RUNTIME_MARKER" 2>/dev/null ||
        die "容器 '${name}' 不是 JiuwenBox 容器（缺少 ${JIUWENBOX_RUNTIME_MARKER}）。本工具只操作 JiuwenBox 容器。"
    [ -n "$socket" ] || return 0
    docker exec "$name" test -S "$socket" 2>/dev/null ||
        die "容器 '${name}' 中找不到 JiuwenBox 管理套接字 ${socket}，请用 --socket 指定。"
}

# probe_runtime <container> <python-bin>
# Sets R_* facts describing the interpreter inside the container.
probe_runtime() {
    local container=$1 python_bin=$2 output key value
    output=$(docker exec "$container" "$python_bin" -c '
import platform, sys, sysconfig

try:
    import importlib.metadata as metadata
    pip_version = metadata.version("pip")
except Exception:
    pip_version = ""

paths = sysconfig.get_paths()
libc_name, libc_version = platform.libc_ver()
for key, value in (
    ("PYVER", "%d.%d.%d" % sys.version_info[:3]),
    ("PYMAJOR", sys.version_info[0]),
    ("PYMINOR", sys.version_info[1]),
    ("MACHINE", platform.machine()),
    ("SYSTEM", platform.system()),
    ("RELEASE", platform.release()),
    ("LIBCNAME", libc_name),
    ("LIBCVER", libc_version),
    ("PURELIB", paths.get("purelib", "")),
    ("PLATLIB", paths.get("platlib", "")),
    ("PIPVER", pip_version),
    ("EXE", sys.executable),
):
    print("%s=%s" % (key, value))
' 2>/dev/null) || die "无法在容器 '${container}' 中执行 ${python_bin}，请用 --python-bin 指定正确路径。"

    R_PYVER=; R_PYMAJOR=0; R_PYMINOR=0; R_MACHINE=; R_SYSTEM=; R_RELEASE=
    R_LIBCNAME=; R_LIBCVER=; R_PURELIB=; R_PLATLIB=; R_PIPVER=; R_EXE=
    while IFS='=' read -r key value; do
        case "$key" in
            PYVER) R_PYVER=$value ;;
            PYMAJOR) R_PYMAJOR=$value ;;
            PYMINOR) R_PYMINOR=$value ;;
            MACHINE) R_MACHINE=$value ;;
            SYSTEM) R_SYSTEM=$value ;;
            RELEASE) R_RELEASE=$value ;;
            LIBCNAME) R_LIBCNAME=$value ;;
            LIBCVER) R_LIBCVER=$value ;;
            PURELIB) R_PURELIB=$value ;;
            PLATLIB) R_PLATLIB=$value ;;
            PIPVER) R_PIPVER=$value ;;
            EXE) R_EXE=$value ;;
        esac
    done <<<"$output"

    R_ARCH=$(normalize_arch "$R_MACHINE")
    R_FAMILY=$(arch_family "$R_MACHINE")
    R_GLIBC_MAJOR=0
    R_GLIBC_MINOR=0
    if [ "$R_LIBCNAME" = "glibc" ] && [ -n "$R_LIBCVER" ]; then
        R_GLIBC_MAJOR=${R_LIBCVER%%.*}
        local rest=${R_LIBCVER#*.}
        R_GLIBC_MINOR=${rest%%.*}
    fi
    case "$R_GLIBC_MAJOR" in '' | *[!0-9]*) R_GLIBC_MAJOR=0 ;; esac
    case "$R_GLIBC_MINOR" in '' | *[!0-9]*) R_GLIBC_MINOR=0 ;; esac
    R_PIP_MAJOR=${R_PIPVER%%.*}
    local pip_rest=${R_PIPVER#*.}
    R_PIP_MINOR=${pip_rest%%.*}
    case "$R_PIP_MAJOR" in '' | *[!0-9]*) R_PIP_MAJOR=0 ;; esac
    case "$R_PIP_MINOR" in '' | *[!0-9]*) R_PIP_MINOR=0 ;; esac

    R_LIBC_TEXT="未知（可能是 musl）"
    [ -n "$R_LIBCNAME" ] && R_LIBC_TEXT="$R_LIBCNAME ${R_LIBCVER:-?}"
}

pip_supports_break_system_packages() {
    [ "${R_PIP_MAJOR:-0}" -ge "$MIN_PIP_BREAK_SYSTEM_MAJOR" ]
}

pip_supports_dry_run() {
    [ "${R_PIP_MAJOR:-0}" -gt "$MIN_PIP_DRY_RUN_MAJOR" ] ||
        { [ "${R_PIP_MAJOR:-0}" -eq "$MIN_PIP_DRY_RUN_MAJOR" ] &&
            [ "${R_PIP_MINOR:-0}" -ge "$MIN_PIP_DRY_RUN_MINOR" ]; }
}

# Keeps every pip call offline and non-interactive.
container_pip() {
    local container=$1 python_bin=$2
    shift 2
    docker exec "$container" "$python_bin" -m pip \
        --disable-pip-version-check --no-input "$@"
}

# load_installed <container> <python-bin>
# Fills the INSTALLED associative array: canonical name -> version.
load_installed() {
    local container=$1 python_bin=$2 line name version
    declare -gA INSTALLED=()
    INSTALLED_COUNT=0
    while IFS= read -r line; do
        case "$line" in
            *'=='*) ;;
            *) continue ;;
        esac
        name=${line%%==*}
        version=${line#*==}
        INSTALLED["$(canonical_name "$name")"]=$version
        INSTALLED_COUNT=$((INSTALLED_COUNT + 1))
    done < <(container_pip "$container" "$python_bin" list --format=freeze 2>/dev/null)
    [ "$INSTALLED_COUNT" -gt 0 ] ||
        die "无法读取容器 '${container}' 的已安装包列表。"
}

# pip_check <container> <python-bin>; sets PIP_CHECK_TEXT, returns pip's status.
pip_check() {
    local container=$1 python_bin=$2 status=0
    PIP_CHECK_TEXT=$(container_pip "$container" "$python_bin" check 2>&1) || status=$?
    return $status
}

# Print stdin as sorted multi-column text. Byte-based padding, so callers must
# only pass ASCII.
print_columns() {
    local columns=${1:-3}
    awk -v columns="$columns" '
        function pad(text, width,    result) {
            result = text
            while (length(result) < width) result = result " "
            return result
        }
        { items[count++] = $0; if (length($0) > width) width = length($0) }
        END {
            if (count == 0) { print "  (空)"; exit }
            width += 2
            rows = int((count + columns - 1) / columns)
            for (row = 0; row < rows; row++) {
                line = ""
                for (column = 0; column < columns; column++) {
                    index_ = row + rows * column
                    if (index_ < count) line = line pad(items[index_], width)
                }
                sub(/ +$/, "", line)
                print "  " line
            }
        }
    '
}
