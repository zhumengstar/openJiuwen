#!/bin/bash
set -euo pipefail

load_ports() {
    local env="${PREFLIGHT_ENV_FILE_OVERRIDE:-${BUNDLE_ROOT}/backend/.env}"
    BACKEND_PORT="${BACKEND_PORT:-$(env_get "$env" BACKEND_PORT)}"; BACKEND_PORT="${BACKEND_PORT:-5055}"
    MCP_SERVER_PORT="${MCP_SERVER_PORT:-$(env_get "$env" MCP_SERVER_PORT)}"; MCP_SERVER_PORT="${MCP_SERVER_PORT:-7488}"
    FRONTEND_PORT="${FRONTEND_PORT:-$(env_get "$env" FRONTEND_PORT)}"; FRONTEND_PORT="${FRONTEND_PORT:-8888}"
    FRONTEND_TLS_ENABLED="$(env_get "$env" FRONTEND_TLS_ENABLED)"; FRONTEND_TLS_ENABLED="${FRONTEND_TLS_ENABLED:-false}"
    FRONTEND_HTTPS_PORT="$(env_get "$env" FRONTEND_HTTPS_PORT)"; FRONTEND_HTTPS_PORT="${FRONTEND_HTTPS_PORT:-443}"
    export BACKEND_PORT MCP_SERVER_PORT FRONTEND_PORT FRONTEND_TLS_ENABLED FRONTEND_HTTPS_PORT
}

status_output() {
    local format="$1" rows
    rows="$(docker ps -a --format '{{.Names}}\t{{.ID}}\t{{.Status}}\t{{.Image}}\t{{.Ports}}' 2>/dev/null | grep -E '^onto-agent-(backend|mcp|frontend|auth-server|jiuwenbox)[[:space:]]' || true)"
    if [ "$format" = json ]; then
        printf '{"services":['
        local first=1 name container_id status image ports
        while IFS=$'\t' read -r name container_id status image ports; do
            [ -n "$name" ] || continue
            [ "$first" -eq 1 ] || printf ','; first=0
            printf '{"name":"%s","container_id":"%s","status":"%s","image":"%s"}' "$name" "$container_id" "$status" "$image"
        done <<<"$rows"
        printf ']}\n'
    else
        printf '%-32s %-14s %-30s %-36s %s\n' NAME 'CONTAINER ID' STATUS IMAGE PORTS
        [ -z "$rows" ] || printf '%s\n' "$rows" | awk -F '\t' '{printf "%-32s %-14s %-30s %-36s %s\n",$1,$2,$3,$4,$5}'
    fi
}

verify_core() {
    load_ports
    local name health frontend_url curl_tls_arg=""
    frontend_url="http://127.0.0.1:${FRONTEND_PORT}/"
    if [ "${FRONTEND_TLS_ENABLED}" = true ]; then
        frontend_url="https://127.0.0.1:${FRONTEND_HTTPS_PORT}/"
        # Certificate trust and hostname identity are deployment-specific. A
        # separate curl without -k is needed for public certificate validation.
        curl_tls_arg="-k"
    fi
    while IFS= read -r name; do
        health="$(container_health "$name")"
        case "$health" in healthy|running) pass_check "VERIFY-CONTAINER-${name}" "${name}状态${health}" ;; *) block_check "VERIFY-CONTAINER-${name}" "${name}状态${health:-missing}" ;; esac
    done < <(managed_containers)
    local label url
    while IFS='|' read -r label url; do
        if curl ${curl_tls_arg} -fsS --max-time 5 "$url" >/dev/null 2>&1; then pass_check "VERIFY-${label}" "${url}可用"; else block_check "VERIFY-${label}" "${url}不可用"; fi
    done <<URLS
BACKEND|http://127.0.0.1:${BACKEND_PORT}/health
READY|http://127.0.0.1:${BACKEND_PORT}/ready
MCP|http://127.0.0.1:${MCP_SERVER_PORT}/health
FRONTEND|${frontend_url}
URLS
    # Auth and JiuwenBox expose no host port in the release Compose file; their
    # container health checks are the service-level evidence for those paths.
    case "$(container_health onto-agent-auth-server)" in
        healthy|running) pass_check VERIFY-AUTH "Auth服务健康" ;;
        *) block_check VERIFY-AUTH "Auth服务不可用" ;;
    esac
    case "$(container_health onto-agent-jiuwenbox)" in
        healthy|running) pass_check VERIFY-JIUWENBOX "JiuwenBox健康" ;;
        *) block_check VERIFY-JIUWENBOX "JiuwenBox不可用" ;;
    esac
    verify_solver
}

# The probe runs inside the backend container so that it exercises the same
# network and mounted token as the Consumer connector.  The overlay always
# serves the Solver as http://ortools-solver:8080.  It prints one line and
# never the token.
SOLVER_CAPABILITIES_PROBE='
import json, os, sys, urllib.request
try:
    endpoint = (os.environ.get("SOLVER_DEFAULT_BINDING_ENDPOINT") or "http://ortools-solver:8080").rstrip("/")
    token_file = os.environ.get("SOLVER_SERVICE_TOKEN_FILE") or ""
    if not token_file:
        raise RuntimeError("backend has no Solver token file setting")
    with open(token_file, encoding="utf-8") as handle:
        token = handle.read().strip()
    request = urllib.request.Request(
        endpoint + "/api/v1/capabilities",
        headers={"Authorization": "Bearer " + token},
    )
    with urllib.request.urlopen(request, timeout=5) as response:
        payload = json.load(response)
    engine = payload.get("engine") or {}
    print("api_versions=%s engine=%s/%s" % (
        ",".join(payload.get("api_versions") or []), engine.get("name"), engine.get("version")))
except Exception as exc:
    print("%s: %s" % (type(exc).__name__, exc))
    sys.exit(1)
'

verify_solver() {
    local env="${PREFLIGHT_ENV_FILE_OVERRIDE:-${BUNDLE_ROOT}/backend/.env}" health result
    if [ "$(env_get "$env" SOLVER_ENABLED)" != true ]; then
        if [ "$(docker container inspect --format '{{.Name}}' solver-ortools 2>/dev/null || true)" = /solver-ortools ]; then
            warn_check VERIFY-SOLVER "检测到solver-ortools容器，但backend/.env未启用SOLVER_ENABLED，求解器未接入Backend"
        fi
        return 0
    fi
    health="$(container_health solver-ortools)"
    case "$health" in
        healthy|running) pass_check VERIFY-SOLVER-CONTAINER "solver-ortools状态${health}" ;;
        *) block_check VERIFY-SOLVER-CONTAINER "solver-ortools状态${health:-missing}"; return 0 ;;
    esac
    if result="$(docker exec onto-agent-backend python -c "$SOLVER_CAPABILITIES_PROBE" 2>&1)"; then
        pass_check VERIFY-SOLVER-CONNECTOR "Backend经认证查询求解器能力成功" "$(printf '%s' "$result" | tr '\t\n' '  ' | cut -c1-300)"
    else
        block_check VERIFY-SOLVER-CONNECTOR "Backend无法经认证查询求解器能力" "$(printf '%s' "$result" | tr '\t\n' '  ' | cut -c1-300)"
    fi
}
