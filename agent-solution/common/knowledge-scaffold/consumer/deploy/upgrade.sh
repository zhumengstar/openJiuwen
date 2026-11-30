#!/bin/bash

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RELEASE_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
INSTALL_DIR="${1:-/opt/onto-agent}"

UPGRADE_OPERATION_ID="${UPGRADE_OPERATION_ID:-${OPSCTL_SESSION_ID:-$(date -u +%Y%m%dT%H%M%SZ)-upgrade-$$}}"
case "${UPGRADE_OPERATION_ID}" in
    ''|*[!a-zA-Z0-9._-]*) UPGRADE_OPERATION_ID="$(date -u +%Y%m%dT%H%M%SZ)-upgrade-$$" ;;
esac
export UPGRADE_OPERATION_ID
UPGRADE_REPORT_ROOT="${INSTALL_DIR}/.onto-runtime/opsctl/reports"
UPGRADE_REPORT_DIR="${UPGRADE_REPORT_ROOT}/${UPGRADE_OPERATION_ID}"

prepare_upgrade_phase() {
    local phase_name="$1"
    UPGRADE_PHASE_DIR="${UPGRADE_REPORT_DIR}/${phase_name}"
    mkdir -p "${UPGRADE_PHASE_DIR}/logs"
    chmod 700 "${UPGRADE_REPORT_ROOT}" "${UPGRADE_REPORT_DIR}" "${UPGRADE_PHASE_DIR}" "${UPGRADE_PHASE_DIR}/logs"
    : >"${UPGRADE_PHASE_DIR}/checks.tsv"
    : >"${UPGRADE_PHASE_DIR}/logs/commands.log"
    chmod 600 "${UPGRADE_PHASE_DIR}/checks.tsv" "${UPGRADE_PHASE_DIR}/logs/commands.log"
}

finish_upgrade_phase() {
    local phase_name="$1" status="$2" exit_code="$3" message="$4"
    local phase_dir="${UPGRADE_REPORT_DIR}/${phase_name}"
    printf 'operation_id: %s\nstatus: %s\nexit_code: %s\n%s\n' \
        "${UPGRADE_OPERATION_ID}" "${status}" "${exit_code}" "${message}" >"${phase_dir}/summary.txt"
    printf '{"schema_version":"1.0","operation_id":"%s","phase":"%s","status":"%s","exit_code":%s}\n' \
        "${UPGRADE_OPERATION_ID}" "${phase_name}" "${status}" "${exit_code}" >"${phase_dir}/result.json"
    chmod 600 "${phase_dir}/summary.txt" "${phase_dir}/result.json"
}

finish_upgrade_root() {
    local status="$1" exit_code="$2" to_version="$3"
    printf 'operation_id: %s\noperation_type: upgrade\nfrom_version: %s\nto_version: %s\nstatus: %s\nexit_code: %s\n' \
        "${UPGRADE_OPERATION_ID}" "${CURRENT_VERSION:-}" "${to_version}" "${status}" "${exit_code}" >"${UPGRADE_REPORT_DIR}/summary.txt"
    printf '{"schema_version":"1.0","operation_id":"%s","operation_type":"upgrade","from_version":"%s","to_version":"%s","status":"%s","exit_code":%s}\n' \
        "${UPGRADE_OPERATION_ID}" "${CURRENT_VERSION:-}" "${to_version}" "${status}" "${exit_code}" >"${UPGRADE_REPORT_DIR}/result.json"
    chmod 600 "${UPGRADE_REPORT_DIR}/summary.txt" "${UPGRADE_REPORT_DIR}/result.json"
    printf '[upgrade][%s] 报告：%s\n' "${status}" "${UPGRADE_REPORT_DIR}"
}

log() {
    printf '[upgrade] %s\n' "$*"
}

die() {
    printf '[upgrade][error] %s\n' "$*" >&2
    exit 1
}

usage() {
    cat <<EOF
Usage: $(basename "$0") [install-dir]

Upgrade onto-agent from this release package.

  install-dir    Installation directory (default: /opt/onto-agent)

Steps:
  1. Pre-extract backup of config, data and runtime
  2. Overlay new release files into install-dir
  3. Restore protected files from backup
  4. Run deploy.sh to complete the upgrade

Examples:
  $(basename "$0")                           # default /opt/onto-agent
  $(basename "$0") /data/onto-agent          # custom install directory
EOF
}

shift || true
while [ "$#" -gt 0 ]; do
    case "$1" in
        -h|--help|help)
            usage
            exit 0
            ;;
        *)
            die "Unknown argument: $1 (the Consumer deployment has no Modeling scope)"
            ;;
    esac
    shift
done


if [ ! -d "${INSTALL_DIR}/deploy" ] || [ ! -f "${INSTALL_DIR}/VERSION" ]; then
    die "Not a valid installation directory: ${INSTALL_DIR} (expected deploy/ and VERSION to exist)"
fi

[ "${RELEASE_ROOT}" != "$(cd "${INSTALL_DIR}" && pwd)" ] \
    || die "Release source and installation directory must be different"

UPGRADE_LOCK_FILE="${INSTALL_DIR}/.consumer-deploy.lock"

validate_inherited_flock_deployment_lock() {
    local lock_file="$1"
    local lock_fd="${DEPLOY_TRANSACTION_LOCK_FD:-}"
    local lock_identity fd_identity confirmed_lock_identity

    case "${lock_fd}" in
        ''|*[!0-9]*)
            die "Inherited deployment transaction lock has an invalid file descriptor"
            ;;
    esac
    if [ "${lock_fd}" -lt 3 ]; then
        die "Inherited deployment transaction lock cannot use a standard I/O file descriptor"
    fi
    [ -d /proc/self/fd ] \
        || die "Linux /proc/self/fd is required to validate an inherited deployment transaction lock"
    [ -e "/proc/self/fd/${lock_fd}" ] \
        || die "Inherited deployment transaction lock file descriptor is closed"
    lock_identity="$(stat -Lc '%d:%i' "${lock_file}" 2>/dev/null)" \
        || die "Cannot identify the stable deployment transaction lock file"
    fd_identity="$(stat -Lc '%d:%i' "/proc/self/fd/${lock_fd}" 2>/dev/null)" \
        || die "Cannot identify the inherited deployment transaction lock file descriptor"
    [ "${fd_identity}" = "${lock_identity}" ] \
        || die "Inherited deployment transaction lock file descriptor does not reference the stable lock file"
    flock -n "${lock_fd}" \
        || die "Inherited deployment transaction lock is not held by this process"
    confirmed_lock_identity="$(stat -Lc '%d:%i' "${lock_file}" 2>/dev/null)" \
        || die "Cannot revalidate the stable deployment transaction lock file"
    [ "${confirmed_lock_identity}" = "${fd_identity}" ] \
        || die "Stable deployment transaction lock file changed during inherited lock validation"
}

acquire_upgrade_transaction_lock() {
    local lock_fd=9

    command -v flock >/dev/null 2>&1 \
        || die "util-linux flock is required for deployment transaction locking"
    if [ "${DEPLOY_TRANSACTION_LOCK_BACKEND:-}" = "flock" ] \
        && [ -n "${DEPLOY_TRANSACTION_LOCK_TOKEN:-}" ]; then
        validate_inherited_flock_deployment_lock "${UPGRADE_LOCK_FILE}"
        DEPLOY_TRANSACTION_LOCK_HELD=true
        export DEPLOY_TRANSACTION_LOCK_HELD
        return 0
    fi

    exec 9>"${UPGRADE_LOCK_FILE}"
    lock_fd=9
    if ! flock -n "${lock_fd}"; then
        eval "exec ${lock_fd}>&-"
        die "Another deployment transaction is already running"
    fi
    DEPLOY_TRANSACTION_LOCK_BACKEND=flock
    DEPLOY_TRANSACTION_LOCK_FD="${lock_fd}"
    DEPLOY_TRANSACTION_LOCK_TOKEN="$$-${RANDOM}-${RANDOM}"
    DEPLOY_TRANSACTION_LOCK_HELD=true
    export DEPLOY_TRANSACTION_LOCK_BACKEND
    export DEPLOY_TRANSACTION_LOCK_FD DEPLOY_TRANSACTION_LOCK_TOKEN
    export DEPLOY_TRANSACTION_LOCK_HELD
}

acquire_upgrade_transaction_lock

STATE_FILE="${INSTALL_DIR}/deploy/state/current.env"
BACKUP_ROOT="${INSTALL_DIR}/deploy/backups"

if [ ! -f "${STATE_FILE}" ]; then
    die "No previous deployment found in ${INSTALL_DIR}. Run deploy.sh for first-time install."
fi

CURRENT_VERSION=""
# shellcheck disable=SC1090
source "${STATE_FILE}"

[ -n "${CURRENT_VERSION:-}" ] || die "No previous deployment found in ${INSTALL_DIR}. Run deploy.sh for first-time install."
CURRENT_STORAGE_MODE="${CURRENT_STORAGE_MODE:-bind}"
case "${CURRENT_STORAGE_MODE}" in
    bind|volume)
        ;;
    *)
        die "Installed state has invalid CURRENT_STORAGE_MODE: ${CURRENT_STORAGE_MODE}"
        ;;
esac

log "Upgrading from ${CURRENT_VERSION}"
log "Install directory: ${INSTALL_DIR}"

TARGET_VERSION="$(sed -n 's/^[[:space:]]*"app_version":[[:space:]]*"\([^"]*\)".*/\1/p' "${RELEASE_ROOT}/deploy/manifest.json" 2>/dev/null | head -n 1)"
TARGET_VERSION="${TARGET_VERSION:-$(cat "${RELEASE_ROOT}/VERSION" 2>/dev/null || true)}"
if [ -z "${TARGET_VERSION}" ]; then
    prepare_upgrade_phase 01-preflight
    finish_upgrade_phase 01-preflight BLOCK 20 "升级包缺少 app_version"
    finish_upgrade_root BLOCK 20 ""
    exit 20
fi

prepare_upgrade_phase 01-preflight
read_env_value() {
    local key="$1"
    {
        sed -n "s/^[[:space:]]*${key}[[:space:]]*=[[:space:]]*//p" "${INSTALL_DIR}/backend/.env" 2>/dev/null \
            | tail -n 1 \
            | sed -E 's/[[:space:]]+#.*$//; s/^[[:space:]]+//; s/[[:space:]]+$//; s/^"//; s/"$//; s/^'"'"'//; s/'"'"'$//'
    } || true
}
BACKEND_PORT="$(read_env_value BACKEND_PORT)"; BACKEND_PORT="${BACKEND_PORT:-5055}"
MCP_SERVER_PORT="$(read_env_value MCP_SERVER_PORT)"; MCP_SERVER_PORT="${MCP_SERVER_PORT:-7488}"
FRONTEND_PORT="$(read_env_value FRONTEND_PORT)"; FRONTEND_PORT="${FRONTEND_PORT:-8888}"
export BACKEND_PORT MCP_SERVER_PORT FRONTEND_PORT
set +e
if [ -x "${RELEASE_ROOT}/deploy/opsctl" ] && [ -f "${RELEASE_ROOT}/deploy/manifest.json" ]; then
OPSCTL_SESSION_ID="${UPGRADE_OPERATION_ID}" \
OPSCTL_REPORT_ROOT="${UPGRADE_REPORT_ROOT}" \
OPSCTL_MANAGED_BUNDLE_ROOT="${INSTALL_DIR}" \
OPSCTL_SKIP_DEPLOY_LOCK=1 \
PREFLIGHT_ENV_FILE_OVERRIDE="${INSTALL_DIR}/backend/.env" \
PREFLIGHT_RUNTIME_ROOT_OVERRIDE="${INSTALL_DIR}/.onto-runtime" \
PREFLIGHT_TLS_DIR_OVERRIDE="${INSTALL_DIR}/deploy/tls" \
    "${RELEASE_ROOT}/deploy/opsctl" preflight \
    --manifest "${RELEASE_ROOT}/deploy/manifest.json" --profile core \
    >"${UPGRADE_PHASE_DIR}/logs/preflight.log" 2>&1
PREFLIGHT_RC=$?
set -e
cp "${UPGRADE_PHASE_DIR}/logs/preflight.log" "${UPGRADE_PHASE_DIR}/logs/commands.log"
if [ "${PREFLIGHT_RC}" -ge 20 ]; then
    # The staged opsctl normally writes the detailed phase result itself. If it
    # could not start, ensure a result still exists for the upgrade operation.
    [ -f "${UPGRADE_PHASE_DIR}/result.json" ] || finish_upgrade_phase 01-preflight BLOCK "${PREFLIGHT_RC}" "升级预检失败（退出码${PREFLIGHT_RC}）"
    finish_upgrade_root BLOCK "${PREFLIGHT_RC}" "${TARGET_VERSION}"
    cat "${UPGRADE_PHASE_DIR}/logs/preflight.log"
    exit "${PREFLIGHT_RC}"
fi
cat "${UPGRADE_PHASE_DIR}/logs/preflight.log"
else
    printf 'legacy release has no opsctl manifest; continuing with deploy preflight\n' >"${UPGRADE_PHASE_DIR}/logs/preflight.log"
fi

PROTECTED_ITEMS=".env backend/.env backend/logs frontend/logs/nginx"
if [ "${CURRENT_STORAGE_MODE}" = "bind" ]; then
    PROTECTED_ITEMS+=" .onto-runtime .onto-auth"
else
    log "Pre-extract snapshot contains code/config only; authoritative volume data backup runs after writers stop in deploy.sh"
fi

log "Creating pre-extract backup"
TIMESTAMP="$(date +%Y%m%d-%H%M%S)"
PRE_BACKUP="${BACKUP_ROOT}/pre-extract-${TIMESTAMP}"
mkdir -p "${PRE_BACKUP}"

for item in ${PROTECTED_ITEMS}; do
    if [ -e "${INSTALL_DIR}/${item}" ]; then
        tar -C "${INSTALL_DIR}" -czf "${PRE_BACKUP}/${item//\//_}.tar.gz" "${item}"
    fi
done
log "Pre-extract backup saved to ${PRE_BACKUP}"

log "Overlaying new release files"
tar \
    --exclude='./.consumer-deploy.lock' \
    -C "${RELEASE_ROOT}" -c -f - . \
    | tar -C "${INSTALL_DIR}" -xf -
chmod +x "${INSTALL_DIR}/deploy/"*.sh

log "Restoring protected files from backup"
for item in ${PROTECTED_ITEMS}; do
    archive="${PRE_BACKUP}/${item//\//_}.tar.gz"
    if [ -f "${archive}" ]; then
        tar -C "${INSTALL_DIR}" -xzf "${archive}"
    fi
done

log "Running deploy.sh to complete upgrade"
prepare_upgrade_phase 02-deploy
set +e
ONTO_AGENT_INSTALL_DIR="${INSTALL_DIR}" \
UPGRADE_OPERATION_ID="${UPGRADE_OPERATION_ID}" \
    "${INSTALL_DIR}/deploy/deploy.sh" \
    >"${UPGRADE_PHASE_DIR}/logs/upgrade.log" 2>&1
DEPLOY_RC=$?
set -e
cp "${UPGRADE_PHASE_DIR}/logs/upgrade.log" "${UPGRADE_PHASE_DIR}/logs/commands.log"
cat "${UPGRADE_PHASE_DIR}/logs/upgrade.log"
if [ "${DEPLOY_RC}" -ne 0 ]; then
    finish_upgrade_phase 02-deploy ERROR "${DEPLOY_RC}" "升级事务失败（退出码${DEPLOY_RC}）"
    finish_upgrade_root ERROR "${DEPLOY_RC}" "${TARGET_VERSION}"
    exit "${DEPLOY_RC}"
fi
finish_upgrade_phase 02-deploy PASS 0 "升级事务完成"

prepare_upgrade_phase 03-verify
set +e
OPSCTL_SESSION_ID="${UPGRADE_OPERATION_ID}" \
OPSCTL_REPORT_ROOT="${UPGRADE_REPORT_ROOT}" \
    "${INSTALL_DIR}/deploy/opsctl" verify \
    >"${UPGRADE_PHASE_DIR}/logs/verify.log" 2>&1
VERIFY_RC=$?
set -e
cp "${UPGRADE_PHASE_DIR}/logs/verify.log" "${UPGRADE_PHASE_DIR}/logs/commands.log"
cat "${UPGRADE_PHASE_DIR}/logs/verify.log"
case "${VERIFY_RC}" in
    0) finish_upgrade_phase 03-verify PASS 0 "升级后验收通过"; finish_upgrade_root PASS 0 "${TARGET_VERSION}" ;;
    10) finish_upgrade_phase 03-verify WARN 10 "升级后验收完成，但存在警告"; finish_upgrade_root WARN 10 "${TARGET_VERSION}" ;;
    *) finish_upgrade_phase 03-verify BLOCK "${VERIFY_RC}" "升级后验收失败（退出码${VERIFY_RC}）"; finish_upgrade_root BLOCK "${VERIFY_RC}" "${TARGET_VERSION}" ;;
esac
exit "${VERIFY_RC}"
