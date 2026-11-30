#!/bin/bash

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck disable=SC1091
source "${SCRIPT_DIR}/common.sh"

PREFLIGHT_OPTION=""
if [ "${1:-}" = "--pre-migration" ]; then
    PREFLIGHT_OPTION="--pre-migration"
    shift
fi
[ "$#" -eq 0 ] || die "Usage: preflight.sh [--pre-migration]"


require_file "${MANIFEST_FILE}"
require_file "${COMPOSE_FILE}"
require_file "${SCRIPT_DIR}/jiuwenbox-policy.yaml"

command -v docker >/dev/null 2>&1 || die "Docker is required but not installed"
docker info >/dev/null 2>&1 || die "Docker daemon is not reachable"
compose_probe_output=""
if ! compose_probe_output="$(docker_compose_cmd 2>&1 >/dev/null)"; then
    if [ -n "${compose_probe_output}" ]; then
        printf '%s\n' "${compose_probe_output}" >&2
    fi
    die "Docker Compose is required but not available (tried 'docker compose' and 'docker-compose')"
fi
[ "$(uname -s)" = "Linux" ] || die "JiuwenBox sandbox deployment requires Linux"

ensure_runtime_layout
ensure_env_files
load_state

PREFLIGHT_STORAGE_VIEW=""
PREFLIGHT_ENV_FILE="${PREFLIGHT_ENV_FILE_OVERRIDE:-${BUNDLE_ROOT}/backend/.env}"
PREFLIGHT_RUNTIME_ROOT="${PREFLIGHT_RUNTIME_ROOT_OVERRIDE:-${BUNDLE_ROOT}/.onto-runtime}"

cleanup_preflight_storage_view() {
    if [ -n "${PREFLIGHT_STORAGE_VIEW}" ]; then
        case "${PREFLIGHT_STORAGE_VIEW}" in
            "${STATE_DIR}"/preflight-storage.*)
                rm -rf "${PREFLIGHT_STORAGE_VIEW}"
                ;;
            *)
                warn "Refusing to remove unexpected preflight storage view path"
                ;;
        esac
    fi
}
trap cleanup_preflight_storage_view EXIT

prepare_preflight_storage_view() {
    [ "${RESOLVED_STORAGE_MODE}" = "volume" ] || return 0
    if ! docker volume inspect "${ACTIVE_RUNTIME_VOLUME}" >/dev/null 2>&1 \
        || ! docker volume inspect "${ACTIVE_AUTH_VOLUME}" >/dev/null 2>&1; then
        [ -z "${CURRENT_VERSION:-}" ] \
            || die "Installed volume storage is missing; refusing to preflight host shadow directories"
        return 0
    fi
    if [ -z "${STORAGE_UTILITY_IMAGE:-}" ] && [ -n "${CURRENT_BACKEND_IMAGE:-}" ]; then
        STORAGE_UTILITY_IMAGE="${CURRENT_BACKEND_IMAGE}"
        export STORAGE_UTILITY_IMAGE
    fi
    PREFLIGHT_STORAGE_VIEW="$(mktemp -d "${STATE_DIR}/preflight-storage.XXXXXX")" \
        || die "Cannot create restricted preflight storage view"
    chmod 700 "${PREFLIGHT_STORAGE_VIEW}"
    run_storage_utility \
        -v "${ACTIVE_RUNTIME_VOLUME}:/source/runtime:ro" \
        -v "${ACTIVE_AUTH_VOLUME}:/source/auth:ro" \
        -v "${PREFLIGHT_STORAGE_VIEW}:/view:rw" \
        -v "${SCRIPT_DIR}:/tool:ro" \
        -- \
        python /tool/storage_integrity.py export-preflight-view \
        --runtime /source/runtime \
        --auth /source/auth \
        --output /view >/dev/null \
        || die "Could not create the read-only volume preflight view"
    mkdir -p "${PREFLIGHT_STORAGE_VIEW}/backend"
    cp "${PREFLIGHT_ENV_FILE}" "${PREFLIGHT_STORAGE_VIEW}/backend/.env"
    chmod 600 "${PREFLIGHT_STORAGE_VIEW}/backend/.env"
    PREFLIGHT_ENV_FILE="${PREFLIGHT_STORAGE_VIEW}/backend/.env"
    PREFLIGHT_RUNTIME_ROOT="${PREFLIGHT_STORAGE_VIEW}/.onto-runtime"
}

prepare_preflight_storage_view
BACKEND_COMPOSE_ENV_FILE="${PREFLIGHT_ENV_FILE}"
PREFLIGHT_TLS_DIR="${PREFLIGHT_TLS_DIR_OVERRIDE:-${BUNDLE_ROOT}/deploy/tls}"
assert_solver_deployment_settings

# Compose image references are release-manifest data, not values supplied by
# the operator environment. Export them before rendering the release Compose
# file so preflight validates the same images that deploy.sh will load.
BACKEND_IMAGE="$(manifest_get backend_image)"
FRONTEND_IMAGE="$(manifest_get frontend_image)"
AUTH_SERVER_IMAGE="$(manifest_get auth_server_image)"
JIUWENBOX_IMAGE="$(manifest_get jiuwenbox_image)"
if [ -n "${BACKEND_IMAGE}" ] && [ -n "${FRONTEND_IMAGE}" ] \
    && [ -n "${AUTH_SERVER_IMAGE}" ] && [ -n "${JIUWENBOX_IMAGE}" ]; then
    export BACKEND_IMAGE FRONTEND_IMAGE AUTH_SERVER_IMAGE JIUWENBOX_IMAGE
fi

build_compose_env_args
PREFLIGHT_COMPOSE_ENV_ARGS=()
for compose_env_file in "${COMPOSE_ENV_FILES[@]}"; do
    if [ "${compose_env_file}" = "${BACKEND_COMPOSE_ENV_FILE}" ]; then
        compose_env_file="${PREFLIGHT_ENV_FILE}"
    fi
    PREFLIGHT_COMPOSE_ENV_ARGS+=(--compose-env-file "${compose_env_file}")
done
COMPOSE_CONFIG_JSON="${STATE_DIR}/preflight-compose-config.json"
OPSCTL_RUNTIME_IMAGE="${OPSCTL_RUNTIME_IMAGE:-$(manifest_get opsctl_runtime_image 2>/dev/null || true)}"
if [ -n "${OPSCTL_RUNTIME_IMAGE}" ]; then
    compose_cmd="$(docker_compose_cmd)" || die "Docker Compose is not available"
    build_compose_file_args
    build_compose_env_args
    BACKEND_IMAGE="${BACKEND_IMAGE}" FRONTEND_IMAGE="${FRONTEND_IMAGE}" \
    AUTH_SERVER_IMAGE="${AUTH_SERVER_IMAGE}" JIUWENBOX_IMAGE="${JIUWENBOX_IMAGE}" \
    ${compose_cmd} "${COMPOSE_ENV_ARGS[@]}" "${COMPOSE_FILE_ARGS[@]}" \
        ${COMPOSE_PROFILE_ARGS[@]+"${COMPOSE_PROFILE_ARGS[@]}"} \
        --project-directory "${BUNDLE_ROOT}" config --format json > "${COMPOSE_CONFIG_JSON}" \
        || die "Could not render Compose configuration"
    docker image inspect "${OPSCTL_RUNTIME_IMAGE}" >/dev/null 2>&1 \
        || die "opsctl-runtime image is not loaded: ${OPSCTL_RUNTIME_IMAGE}"
    docker run --rm --network=none --read-only --cap-drop ALL --security-opt no-new-privileges \
    --user "$(id -u):$(id -g)" \
    -v "${PREFLIGHT_ENV_FILE}:/release/backend/.env:ro" \
    -v "${PREFLIGHT_RUNTIME_ROOT}:/release/.onto-runtime:ro" \
    -v "${COMPOSE_FILE}:/release/deploy/docker-compose.release.yml:ro" \
    -v "${PREFLIGHT_TLS_DIR}:/release/deploy/tls:ro" \
    -v "${COMPOSE_CONFIG_JSON}:/release/preflight-compose-config.json:ro" \
    -v "${STATE_DIR}:/report:rw" \
    "${OPSCTL_RUNTIME_IMAGE}" /opt/opsctl/preflight_config.py \
    --env-file /release/backend/.env \
    --runtime-root /release/.onto-runtime \
    --compose-file /release/deploy/docker-compose.release.yml \
    --tls-dir /release/deploy/tls \
    --compose-config-json /release/preflight-compose-config.json \
    --report /report/preflight-config.json \
    ${PREFLIGHT_OPTION} \
        || die "Auth, MCP, storage, or graph preflight validation failed; inspect ${STATE_DIR}/preflight-config.json"
else
    command -v python3 >/dev/null 2>&1 || die "Python 3 is required for source deployment validation"
    python3 "${SCRIPT_DIR}/preflight_config.py" --env-file "${PREFLIGHT_ENV_FILE}" \
        "${PREFLIGHT_COMPOSE_ENV_ARGS[@]}" \
        --runtime-root "${PREFLIGHT_RUNTIME_ROOT}" --compose-file "${COMPOSE_FILE}" \
        --tls-dir "${PREFLIGHT_TLS_DIR}" \
        --report "${STATE_DIR}/preflight-config.json" ${PREFLIGHT_OPTION} \
        || die "Source preflight validation failed"
fi
if [ -z "${OPSCTL_RUNTIME_IMAGE}" ] && command -v python3 >/dev/null 2>&1; then
    resolved_host_ports="$(python3 -c 'import json,sys; p=json.load(open(sys.argv[1])).get("host_ports",{}); print(p.get("backend") or "", p.get("mcp") or "", p.get("frontend") or "", p.get("frontend_https") or "")' "${STATE_DIR}/preflight-config.json")"
elif [ -n "${OPSCTL_RUNTIME_IMAGE}" ]; then
    resolved_host_ports="$(sed -n '/"host_ports"[[:space:]]*:/,/^[[:space:]]*}/p' "${STATE_DIR}/preflight-config.json" \
        | sed -n 's/^[[:space:]]*"\(backend\|mcp\|frontend\|frontend_https\)"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*$/\2/p' \
        | tr '\n' ' ')"
else
    resolved_host_ports="${BACKEND_PORT:-5055} ${MCP_SERVER_PORT:-7488} ${FRONTEND_PORT:-8888}"
fi
read -r BACKEND_HOST_PORT MCP_HOST_PORT FRONTEND_HOST_PORT FRONTEND_HTTPS_HOST_PORT <<< "${resolved_host_ports}"
BACKEND_HOST_PORT="${BACKEND_HOST_PORT:-$(sed -n 's/^BACKEND_PORT=//p' "${LEGACY_COMPOSE_ENV_FILE}" | tail -n 1)}"
MCP_HOST_PORT="${MCP_HOST_PORT:-$(sed -n 's/^MCP_SERVER_PORT=//p' "${LEGACY_COMPOSE_ENV_FILE}" | tail -n 1)}"
FRONTEND_HOST_PORT="${FRONTEND_HOST_PORT:-$(sed -n 's/^FRONTEND_PORT=//p' "${LEGACY_COMPOSE_ENV_FILE}" | tail -n 1)}"
BACKEND_HOST_PORT="${BACKEND_HOST_PORT:-5055}"
MCP_HOST_PORT="${MCP_HOST_PORT:-7488}"
FRONTEND_HOST_PORT="${FRONTEND_HOST_PORT:-8888}"
if [ -z "${OPSCTL_RUNTIME_IMAGE}" ] && command -v python3 >/dev/null 2>&1; then
    python3 - "${STATE_DIR}/preflight-config.json" "${BACKEND_HOST_PORT}" "${MCP_HOST_PORT}" "${FRONTEND_HOST_PORT}" "${FRONTEND_HTTPS_HOST_PORT:-}" <<'PY'
import json, sys
path = sys.argv[1]
try:
    payload = json.load(open(path, encoding="utf-8"))
    ports = {"backend": int(sys.argv[2]), "mcp": int(sys.argv[3]), "frontend": int(sys.argv[4])}
    if sys.argv[5]:
        ports["frontend_https"] = int(sys.argv[5])
    payload["host_ports"] = ports
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
except Exception:
    pass
PY
fi

host_arch="$(detect_host_arch)"
release_arch="$(manifest_get release_arch)"
[ -n "${release_arch}" ] || die "release_arch is missing in manifest.json"

if [ "${host_arch}" != "${release_arch}" ]; then
    die "Release arch '${release_arch}' does not match host arch '${host_arch}'"
fi

backend_tar="$(manifest_get backend_image_tar)"
frontend_tar="$(manifest_get frontend_image_tar)"
jiuwenbox_tar="$(manifest_get jiuwenbox_image_tar)"

[ -n "${backend_tar}" ] || die "backend_image_tar is missing in manifest.json"
[ -n "${frontend_tar}" ] || die "frontend_image_tar is missing in manifest.json"
[ -n "${jiuwenbox_tar}" ] || die "jiuwenbox_image_tar is missing in manifest.json"

require_file "${BUNDLE_ROOT}/${backend_tar}"
require_file "${BUNDLE_ROOT}/${frontend_tar}"
require_file "${BUNDLE_ROOT}/${jiuwenbox_tar}"
solver_tar="$(manifest_get solver_image_tar)"
[ -n "${solver_tar}" ] || die "solver_image_tar is missing in manifest.json"
require_file "${BUNDLE_ROOT}/${solver_tar}"

check_port_available "${BACKEND_HOST_PORT}"
check_port_available "${MCP_HOST_PORT}"
check_port_available "${FRONTEND_HOST_PORT}"
if [ "$(read_env_value "${BACKEND_COMPOSE_ENV_FILE}" FRONTEND_TLS_ENABLED)" = "true" ]; then
    FRONTEND_HTTPS_HOST_PORT="${FRONTEND_HTTPS_HOST_PORT:-$(read_env_value "${BACKEND_COMPOSE_ENV_FILE}" FRONTEND_HTTPS_PORT)}"
    FRONTEND_HTTPS_HOST_PORT="${FRONTEND_HTTPS_HOST_PORT:-443}"
    check_port_available "${FRONTEND_HTTPS_HOST_PORT}"
fi

# auth-server 附加检查（必备组件，不发布宿主端口，无需查端口占用）
auth_tar="$(manifest_get auth_server_image_tar)"
[ -n "${auth_tar}" ] || die "auth_server_image_tar is missing in manifest.json"
require_file "${BUNDLE_ROOT}/${auth_tar}"

auth_health="$(docker container inspect --format '{{.State.Health.Status}}' onto-agent-auth-server 2>/dev/null || true)"
case "${auth_health}" in
    "" | "<no value>")
        log "auth-server 容器尚未创建（首次部署属正常，部署后会自动拉起）"
        ;;
    healthy)
        log "auth-server 容器健康状态: healthy"
        ;;
    *)
        warn "auth-server 容器健康状态: ${auth_health}（部署会重建该容器）"
        ;;
esac

mcp_health="$(docker container inspect --format '{{.State.Health.Status}}' onto-agent-mcp 2>/dev/null || true)"
case "${mcp_health}" in
    "" | "<no value>")
        log "MCP 容器尚未创建（首次部署属正常，部署后监听 7488）"
        ;;
    healthy)
        # An existing same-name container may belong to an older deployment
        # and expose a different host port. Only probe the requested port when
        # Docker confirms that this container publishes it.
        mcp_port_mapping=""
        if mcp_port_mapping="$(docker port onto-agent-mcp 7488/tcp 2>/dev/null)"; then
            mcp_port_matches=0
            printf '%s\n' "${mcp_port_mapping}" | grep -Eq "(^|:)${MCP_HOST_PORT}$" \
                && mcp_port_matches=1
        else
            # Older Docker shims may not implement `docker port`; retain the
            # historical probe in that case.
            mcp_port_matches=1
        fi
        if [ "${mcp_port_matches}" -eq 1 ]; then
            curl -fsS --max-time 3 "http://127.0.0.1:${MCP_HOST_PORT}/health" >/dev/null \
                || die "MCP container is healthy but host health endpoint is unreachable"
            log "MCP ${MCP_HOST_PORT} health verified"
        else
            log "MCP 容器已存在但未映射当前端口 ${MCP_HOST_PORT}（部署将按新端口重建）"
        fi
        ;;
    *)
        warn "MCP 容器健康状态: ${mcp_health}（部署会重建该容器）"
        ;;
esac

log "Preflight checks passed"
