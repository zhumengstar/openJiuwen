#!/bin/bash
set -euo pipefail

OPSCTL_LIB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OPSCTL_DIR="$(cd "${OPSCTL_LIB_DIR}/.." && pwd)"
BUNDLE_ROOT="$(cd "${OPSCTL_DIR}/.." && pwd)"
RUNTIME_ROOT="${BUNDLE_ROOT}/.onto-runtime/opsctl"
REPORT_ROOT="${OPSCTL_REPORT_ROOT:-${RUNTIME_ROOT}/reports}"
OPERATION_STATUS=0
REPORT_ENABLED=1

log() { printf '[opsctl] %s\n' "$*"; }
warn() { printf '[opsctl][WARN] %s\n' "$*" >&2; }

die_usage() { printf '[opsctl][ERROR] %s\n' "$1" >&2; exit 30; }

manifest_get_from() {
    local file="$1" key="$2"
    [ -f "$file" ] || return 1
    awk -v key="${key}" 'BEGIN { q=sprintf("%c", 34) } index($0, q key q) { line=$0; sub(".*" q key q "[[:space:]]*:[[:space:]]*" q, "", line); sub(q ".*", "", line); print line; exit }' "$file"
}

env_get() {
    local file="$1" key="$2" value
    value="$([ -f "$file" ] && sed -n "s/^[[:space:]]*\(export[[:space:]]\+\)\?${key}[[:space:]]*=[[:space:]]*//p" "$file" | tail -n 1 || true)"
    value="${value%$'\r'}"
    value="${value%%[[:space:]]#*}"
    value="${value#"${value%%[![:space:]]*}"}"
    value="${value%"${value##*[![:space:]]}"}"
    value="${value%\"}"; value="${value#\"}"
    value="${value%\'}"; value="${value#\'}"
    printf '%s' "$value"
}

host_arch() {
    case "$(uname -m)" in x86_64|amd64) printf 'amd64\n' ;; aarch64|arm64) printf 'arm64\n' ;; *) uname -m ;; esac
}

version_ge() {
    local actual="$1" required="$2" actual_part required_part index
    actual="$(printf '%s' "$actual" | sed 's/[^0-9.].*$//')"
    required="$(printf '%s' "$required" | sed 's/[^0-9.].*$//')"
    index=1
    while [ "$index" -le 3 ]; do
        actual_part="${actual%%.*}"; required_part="${required%%.*}"
        [ "$actual" = "$actual_part" ] && actual="" || actual="${actual#*.}"
        [ "$required" = "$required_part" ] && required="" || required="${required#*.}"
        actual_part="${actual_part:-0}"; required_part="${required_part:-0}"
        case "$actual_part:$required_part" in *[!0-9:]* ) return 1 ;; esac
        [ "$actual_part" -gt "$required_part" ] && return 0
        [ "$actual_part" -lt "$required_part" ] && return 1
        index=$((index + 1))
    done
    return 0
}

valid_port() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    [ "$1" -ge 1 ] && [ "$1" -le 65535 ]
}

compose_cmd() {
    if [ -x "${OPSCTL_DIR}/bin/docker-compose" ]; then "${OPSCTL_DIR}/bin/docker-compose" "$@"; else docker compose "$@"; fi
}

begin_operation() {
    local command_name="$1" session_id="${OPSCTL_SESSION_ID:-}"
    case "$session_id" in ''|*[!a-zA-Z0-9._-]*) session_id="$(date -u +%Y%m%dT%H%M%SZ)-manual-$$" ;; esac
    OPERATION_ID="$session_id"
    OPERATION_NAME="$command_name"
    case "$command_name" in preflight) phase=01-preflight ;; deploy) phase=02-deploy ;; verify) phase=03-verify ;; synthetic-chat) phase=04-synthetic-chat ;; logs) phase=05-logs ;; *) phase="$command_name" ;; esac
    OPERATION_REPORT_DIR="${REPORT_ROOT}/${session_id}/${phase}"
    CHECK_FILE="${OPERATION_REPORT_DIR}/checks.tsv"
    OPERATION_LOG="${OPERATION_REPORT_DIR}/logs/commands.log"
    mkdir -p "${OPERATION_REPORT_DIR}/logs"
    chmod 700 "${REPORT_ROOT}" "${REPORT_ROOT}/${session_id}" "${OPERATION_REPORT_DIR}" "${OPERATION_REPORT_DIR}/logs"
    : >"${CHECK_FILE}"; : >"${OPERATION_LOG}"
    chmod 600 "${CHECK_FILE}" "${OPERATION_LOG}"
    OPERATION_STATUS=0
}

record_check() {
    local id="$1" status="$2" summary="$3" evidence="${4:-}"
    [ "$REPORT_ENABLED" -eq 1 ] || return 0
    summary="${summary//$'\t'/ }"
    printf '%s\t%s\t%s\t%s\n' "$id" "$status" "$summary" "$evidence" >>"${CHECK_FILE}"
    printf '[%s] %s: %s\n' "$status" "$id" "$summary" >>"${OPERATION_LOG}"
}
pass_check() { record_check "$1" PASS "$2" "${3:-}"; }
warn_check() { record_check "$1" WARN "$2" "${3:-}"; [ "$OPERATION_STATUS" -ge 10 ] || OPERATION_STATUS=10; }
block_check() { record_check "$1" BLOCK "$2" "${3:-}"; OPERATION_STATUS=20; }
error_check() { record_check "$1" ERROR "$2" "${3:-}"; OPERATION_STATUS=30; }

check_file() {
    if [ -f "$2" ]; then pass_check "$1" "$3"; else block_check "$1" "缺少文件：$2"; fi
}

check_command() {
    if command -v "$2" >/dev/null 2>&1; then pass_check "$1" "$3"; else block_check "$1" "未找到命令：$2"; fi
}

# Pipelines show only this output, so it has to name what stopped the operation.
# Delegated logs contribute just their error lines: the rest can carry settings
# and stays in the access-restricted report.
print_failed_checks() {
    local id status summary evidence
    while IFS=$'\t' read -r id status summary evidence; do
        case "$status" in BLOCK|ERROR) ;; *) continue ;; esac
        printf '[opsctl][%s] %s: %s\n' "$status" "$id" "$summary"
        case "$evidence" in
            logs/*) grep -F '[error]' "${OPERATION_REPORT_DIR}/${evidence}" 2>/dev/null | tail -n 5 || true ;;
        esac
    done <"$CHECK_FILE"
}

finish_operation() {
    local status=PASS
    case "$OPERATION_STATUS" in 10) status=WARN ;; 20) status=BLOCK ;; 30) status=ERROR ;; esac
    {
        printf 'operation_id: %s\nstatus: %s\nexit_code: %s\n' "$OPERATION_ID" "$status" "$OPERATION_STATUS"
        awk -F '\t' '{printf "[%s] %s: %s\n", $2, $1, $3}' "$CHECK_FILE"
    } >"${OPERATION_REPORT_DIR}/summary.txt"
    printf '{"schema_version":"1.0","operation_id":"%s","phase":"%s","status":"%s","exit_code":%s}\n' \
        "$OPERATION_ID" "$OPERATION_NAME" "$status" "$OPERATION_STATUS" >"${OPERATION_REPORT_DIR}/result.json"
    chmod 600 "${OPERATION_REPORT_DIR}/summary.txt" "${OPERATION_REPORT_DIR}/result.json"
    print_failed_checks
    printf '[opsctl][%s] %s，报告：%s\n' "$status" "$OPERATION_NAME" "$OPERATION_REPORT_DIR"
    exit "$OPERATION_STATUS"
}

run_delegate() {
    local id="$1" label="$2" evidence="logs/${1}.log" rc
    shift 2
    set +e
    "$@" >"${OPERATION_REPORT_DIR}/${evidence}" 2>&1
    rc=$?
    set -e
    chmod 600 "${OPERATION_REPORT_DIR}/${evidence}"
    if [ "$rc" -eq 0 ]; then pass_check "$id" "$label" "$evidence"; else block_check "$id" "${label}失败（退出码${rc}）" "$evidence"; fi
}

runtime_image_info() {
    local manifest="$1"
    OPSCTL_RUNTIME_IMAGE="$(manifest_get_from "$manifest" opsctl_runtime_image || true)"
    OPSCTL_RUNTIME_TAR="$(manifest_get_from "$manifest" opsctl_runtime_image_tar || true)"
    [ -n "$OPSCTL_RUNTIME_IMAGE" ] && [ -n "$OPSCTL_RUNTIME_TAR" ]
}

runtime_python() {
    local script="$1"
    shift
    if [ -n "${OPSCTL_RUNTIME_IMAGE:-}" ] && docker image inspect "${OPSCTL_RUNTIME_IMAGE}" >/dev/null 2>&1; then
        docker run --rm --network=none --read-only --cap-drop ALL --security-opt no-new-privileges \
            --user "$(id -u):$(id -g)" --tmpfs /tmp:rw,noexec,nosuid,size=64m \
            -v "${BUNDLE_ROOT}:${BUNDLE_ROOT}:rw" \
            "${OPSCTL_RUNTIME_IMAGE}" "${script}" "$@"
    else
        return 127
    fi
}

ensure_opsctl_runtime() {
    local manifest="$1"
    runtime_image_info "$manifest" || return 1
    if ! docker image inspect "$OPSCTL_RUNTIME_IMAGE" >/dev/null 2>&1; then
        [ -f "${BUNDLE_ROOT}/${OPSCTL_RUNTIME_TAR}" ] || return 1
        docker load -i "${BUNDLE_ROOT}/${OPSCTL_RUNTIME_TAR}" >/dev/null || return 1
    fi
}

run_opsctl_tool() {
    local network="$1"; shift
    local network_args=(--network=none)
    [ "$network" = none ] || network_args=(--network "$network")
    docker run --rm "${network_args[@]}" --read-only --cap-drop ALL --security-opt no-new-privileges \
        --user "$(id -u):$(id -g)" --tmpfs /tmp:rw,noexec,nosuid,size=64m \
        -v "${BUNDLE_ROOT}:/release:ro" -v "${OPERATION_REPORT_DIR}:/report:rw" \
        "$OPSCTL_RUNTIME_IMAGE" "$@"
}

business_network() {
    docker container inspect onto-agent-backend --format '{{range $name, $_ := .NetworkSettings.Networks}}{{println $name}}{{end}}' 2>/dev/null | head -n 1
}

managed_containers() { printf '%s\n' onto-agent-auth-server onto-agent-jiuwenbox onto-agent-backend onto-agent-mcp onto-agent-frontend; }
container_health() { docker container inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$1" 2>/dev/null || true; }
port_owners() { docker ps --filter "publish=$1" --format '{{.Names}}' 2>/dev/null || true; }
port_owner() { port_owners "$1" | head -n 1; }
container_managed_by_bundle() {
    local container="$1" working_dir
    working_dir="$(docker container inspect "$container" --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' 2>/dev/null || true)"
    [ "$working_dir" = "${OPSCTL_MANAGED_BUNDLE_ROOT:-$BUNDLE_ROOT}" ]
}
port_expected_container() {
    case "$1" in
        BACKEND) printf '%s\n' onto-agent-backend ;;
        MCP) printf '%s\n' onto-agent-mcp ;;
        FRONTEND|FRONTEND-HTTPS) printf '%s\n' onto-agent-frontend ;;
        *) printf '%s\n' '' ;;
    esac
}
port_open() { (exec 8<>"/dev/tcp/127.0.0.1/$1") >/dev/null 2>&1; }
check_preflight_port() {
    local label="$1" port="$2" owner expected unexpected
    if ! port_open "$port"; then
        pass_check "PORT-${label}" "端口${port}可用"
        return 0
    fi
    owner="$(port_owner "$port")"
    expected="$(port_expected_container "$label")"
    unexpected="$(port_owners "$port" | grep -v -Fx "$expected" || true)"
    if [ -n "$unexpected" ]; then
        block_check "PORT-${label}" "端口${port}已被非受管容器${unexpected//$'\n'/、}占用"
    elif [ -n "$owner" ] && [ "$owner" = "$expected" ] && container_managed_by_bundle "$owner"; then
        warn_check "PORT-${label}" "端口${port}已被当前受管容器${owner}占用"
    elif [ -n "$owner" ]; then
        block_check "PORT-${label}" "端口${port}已被其他安装目录的容器${owner}占用"
    else
        block_check "PORT-${label}" "端口${port}已被宿主机进程占用"
    fi
}
