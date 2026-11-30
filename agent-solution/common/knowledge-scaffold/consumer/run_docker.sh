#!/bin/bash

# Run onto-agent with Docker Compose
# Usage: ./run_docker.sh <tag> [all|backend|frontend|solver]
# The all and backend targets start the standalone MCP server alongside FastAPI.
# The solver target explicitly layers the independent OR-Tools Solver Service
# overlay on top of the Consumer stack; it never participates in the default
# startup path.

set -euo pipefail

TAG=${1:-latest}
TARGET=${2:-all}
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

ensure_dir_writable() {
    local dir="$1"
    mkdir -p "$dir"
    if [ ! -w "$dir" ]; then
        echo "Error: directory is not writable: $dir"
        ls -ld "$dir" || true
        echo "Try: sudo chown -R $(id -un):$(id -gn) \"$dir\""
        exit 1
    fi
}

ensure_dir_exists() {
    local dir="$1"
    mkdir -p "$dir"
}

docker_compose_cmd() {
    if docker compose version >/dev/null 2>&1; then
        printf 'docker compose'
        return 0
    fi

    if command -v docker-compose >/dev/null 2>&1; then
        printf 'docker-compose'
        return 0
    fi

    echo "Error: Docker Compose is required but not available (tried 'docker compose' and 'docker-compose')" >&2
    exit 1
}

COMPOSE_CMD="$(docker_compose_cmd)"

echo "Running with tag: $TAG, target: $TARGET"
echo "Using compose command: $COMPOSE_CMD"

export TAG=$TAG

ensure_env() {
    local env_file="$1"
    local example_file="$2"
    if [ ! -f "$env_file" ]; then
        if [ -f "$example_file" ]; then
            cp "$example_file" "$env_file"
            echo "Auto-created $env_file from $(basename "$example_file"). Please review and configure it."
        else
            echo "Error: $env_file not found and no $(basename "$example_file") available."
            exit 1
        fi
    fi
}

require_mcp_token_secret() {
    local env_file="$1"
    local secret
    secret="$(sed -n 's/^[[:space:]]*MCP_TOKEN_SECRET[[:space:]]*=[[:space:]]*//p' "$env_file" | tail -n 1)"
    secret="${secret%\"}"
    secret="${secret#\"}"
    secret="${secret%\'}"
    secret="${secret#\'}"
    if [ "${#secret}" -lt 32 ]; then
        echo "Error: set MCP_TOKEN_SECRET to an independent random value of at least 32 characters in $env_file"
        exit 1
    fi
}

env_value() {
    local file="$1" key="$2" value
    value="$(sed -n "s/^[[:space:]]*\(export[[:space:]]\+\)\?${key}[[:space:]]*=[[:space:]]*//p" "$file" 2>/dev/null | tail -n 1 || true)"
    value="${value%$'\r'}"
    value="${value%%[[:space:]]#*}"
    value="${value#"${value%%[![:space:]]*}"}"
    value="${value%"${value##*[![:space:]]}"}"
    value="${value%\"}"; value="${value#\"}"
    value="${value%\'}"; value="${value#\'}"
    printf '%s' "$value"
}

load_frontend_tls_value() {
    tls_value="$(env_value "$SCRIPT_DIR/backend/.env" FRONTEND_TLS_ENABLED)"
    case "${tls_value:-false}" in
        true|false) ;;
        *) echo "Error: FRONTEND_TLS_ENABLED must be true or false" >&2; exit 1 ;;
    esac
}

case "$TARGET" in
    all)
        bash "${SCRIPT_DIR}/deploy/build_jiuwenbox.sh" "onto-agent-jiuwenbox:${TAG}"
        ensure_env "$SCRIPT_DIR/backend/.env" "$SCRIPT_DIR/backend/.env.example"
        require_mcp_token_secret "$SCRIPT_DIR/backend/.env"
        load_frontend_tls_value
        ensure_dir_exists "$SCRIPT_DIR/backend/config"
        ensure_dir_writable "$SCRIPT_DIR/.onto-runtime/config"
        ensure_dir_writable "$SCRIPT_DIR/backend/logs"
        ensure_dir_writable "$SCRIPT_DIR/frontend/logs/nginx"
        compose_args=(-f "$SCRIPT_DIR/docker-compose.yml")
        if [ "$tls_value" = true ]; then
            compose_args+=(-f "$SCRIPT_DIR/deploy/docker-compose.tls.yml")
        fi
        $COMPOSE_CMD --env-file "$SCRIPT_DIR/backend/.env" "${compose_args[@]}" --project-directory "$SCRIPT_DIR" up -d --build
        ;;
    solver)
        bash "${SCRIPT_DIR}/deploy/build_jiuwenbox.sh" "onto-agent-jiuwenbox:${TAG}"
        ensure_env "$SCRIPT_DIR/backend/.env" "$SCRIPT_DIR/backend/.env.example"
        require_mcp_token_secret "$SCRIPT_DIR/backend/.env"
        load_frontend_tls_value
        ensure_dir_exists "$SCRIPT_DIR/backend/config"
        ensure_dir_writable "$SCRIPT_DIR/.onto-runtime/config"
        ensure_dir_writable "$SCRIPT_DIR/backend/logs"
        ensure_dir_writable "$SCRIPT_DIR/frontend/logs/nginx"
        if [ -z "${SOLVER_SERVICE_TOKEN_FILE:-}" ]; then
            echo "Error: SOLVER_SERVICE_TOKEN_FILE is required for the optional Solver overlay."
            exit 1
        fi
        if [ ! -f "$SOLVER_SERVICE_TOKEN_FILE" ]; then
            echo "Error: Solver service token file not found: $SOLVER_SERVICE_TOKEN_FILE"
            exit 1
        fi
        compose_args=(
            -f "$SCRIPT_DIR/docker-compose.yml"
            -f "$SCRIPT_DIR/../plugins/solver/deploy/docker-compose.solver.yml"
        )
        if [ "$tls_value" = true ]; then
            compose_args+=(-f "$SCRIPT_DIR/deploy/docker-compose.tls.yml")
        fi
        $COMPOSE_CMD \
            --env-file "$SCRIPT_DIR/backend/.env" \
            "${compose_args[@]}" \
            --project-directory "$SCRIPT_DIR" \
            --profile solver-ortools up -d --build
        ;;
    backend)
        bash "${SCRIPT_DIR}/deploy/build_jiuwenbox.sh" "onto-agent-jiuwenbox:${TAG}"
        ensure_env "$SCRIPT_DIR/backend/.env" "$SCRIPT_DIR/backend/.env.example"
        require_mcp_token_secret "$SCRIPT_DIR/backend/.env"
        ensure_dir_exists "$SCRIPT_DIR/backend/config"
        ensure_dir_writable "$SCRIPT_DIR/.onto-runtime/config"
        ensure_dir_writable "$SCRIPT_DIR/backend/logs"
        $COMPOSE_CMD -f "$SCRIPT_DIR/backend/docker-compose.yml" --project-directory "$SCRIPT_DIR/backend" up -d --build
        ;;
    frontend)
        ensure_dir_writable "$SCRIPT_DIR/frontend/logs/nginx"
        load_frontend_tls_value
        compose_args=(-f "$SCRIPT_DIR/frontend/docker-compose.yml")
        if [ "$tls_value" = true ]; then
            compose_args+=(-f "$SCRIPT_DIR/frontend/docker-compose.tls.yml")
        fi
        if [ -f "$SCRIPT_DIR/backend/.env" ]; then
            $COMPOSE_CMD --env-file "$SCRIPT_DIR/backend/.env" "${compose_args[@]}" --project-directory "$SCRIPT_DIR/frontend" up -d --build
        else
            $COMPOSE_CMD "${compose_args[@]}" --project-directory "$SCRIPT_DIR/frontend" up -d --build
        fi
        ;;
    *)
        echo "Error: Invalid target '$TARGET'. Use 'all', 'backend', 'frontend', or 'solver'."
        exit 1
        ;;
esac
