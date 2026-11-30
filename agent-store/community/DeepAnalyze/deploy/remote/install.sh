#!/usr/bin/env bash
set -Eeuo pipefail

# DeepAnalyze remote-mode Docker lifecycle installer.
# Requires sibling source repositories:
#   deep-analyze, agent-solution (Java Agent and tool services under
#   common/agents/deepanalyze-java); dev builds also compile tools/agent-core-java
#   and tools/agent-runtime-java.

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd)"
ENV_FILE="${ENV_FILE:-$SCRIPT_DIR/.env}"
COMPOSE_FILE="$SCRIPT_DIR/docker-compose.yml"
BACKUP_ROOT="$SCRIPT_DIR/backups"
PROFILE=""
WITH_MINERU=""
WITH_SEARXNG=""
SKIP_BUILD=0
SEARXNG_SERVICE_URL="http://searxng:8080"
MINERU_SERVICE_URL="http://mineru:8001"
# Tool service sources inside agent-solution (built from the same commit as the Java Agent)
TOOL_SOURCE_SUBDIR="common/agents/deepanalyze-java/DeepAnalyze"
COMMAND="install"
COMPOSE_CMD=()

log()  { printf '[INFO] %s\n' "$*"; }
warn() { printf '[WARN] %s\n' "$*"; }
err()  { printf '[ERROR] %s\n' "$*" >&2; }
die()  { err "$*"; exit 1; }

usage() {
  cat <<'EOF'
Usage: ./install.sh [command] [options]

Commands:
  install (default)  Preflight, initialize .env, build, start, and wait for health
  start              Start existing containers without rebuilding
  stop               Stop the stack and preserve volumes
  restart            Restart application containers
  status             Show Compose status
  logs [service]     Show the last 200 log lines
  doctor             Check containers, endpoints, database consistency, and mounts
  migrate            Explicit one-shot TS schema migration; requires --confirm, leaves writers stopped
  backup             Stop writers and create a verified PG/data/Redis snapshot; requires --confirm
  restore DIR        Restore a backup created by this script (requires --confirm)
  upgrade            Backup, rebuild changed images, and roll containers
  uninstall          Stop and remove containers; add --purge-data --yes to remove volumes

Options:
  --profile core|hub  core excludes deepanalyze-hub; hub includes it
  --with-hub          Equivalent to --profile hub
  --no-hub            Equivalent to --profile core
  --with-mineru       Also build and start the local MinerU parser
  --without-mineru    Do not start the local MinerU parser
  --with-searxng      Also start SearXNG as the web_search backend
  --without-searxng   Do not start SearXNG
  --env-file PATH     Use another environment file
  --skip-build        Use local images instead of building
  --confirm           Required by restore
  --yes               Required by uninstall --purge-data
  --purge-data        Remove Docker volumes during uninstall
  -h, --help          Show this help
EOF
}

parse_args() {
  local positional=()
  while [ $# -gt 0 ]; do
    case "$1" in
      install|migrate|start|stop|restart|status|logs|doctor|backup|restore|upgrade|uninstall)
        COMMAND="$1" ;;
      --profile)
        [ $# -ge 2 ] || die "--profile requires core or hub"
        PROFILE="$2"; shift ;;
      --profile=*)
        PROFILE="${1#*=}" ;;
      --with-hub) PROFILE="hub" ;;
      --no-hub) PROFILE="core" ;;
      --with-mineru) WITH_MINERU="1" ;;
      --without-mineru) WITH_MINERU="0" ;;
      --with-searxng) WITH_SEARXNG="1" ;;
      --without-searxng) WITH_SEARXNG="0" ;;
      --env-file)
        [ $# -ge 2 ] || die "--env-file requires a path"
        ENV_FILE="$2"; shift ;;
      --skip-build) SKIP_BUILD=1 ;;
      --confirm) CONFIRM=1 ;;
      --yes) ASSUME_YES=1 ;;
      --purge-data) PURGE_DATA=1 ;;
      -h|--help) usage; exit 0 ;;
      -*)
        usage; die "Unknown argument: $1" ;;
      *)
        positional+=("$1") ;;
    esac
    shift
  done

  if [ "$COMMAND" = "restore" ]; then
    RESTORE_DIR="${positional[0]:-}"
  elif [ "$COMMAND" = "logs" ]; then
    LOG_SERVICE="${positional[0]:-}"
  elif [ "${#positional[@]}" -gt 0 ]; then
    usage
    die "Unexpected argument: ${positional[0]}"
  fi
  if [ -n "$PROFILE" ]; then
    [ "$PROFILE" = "core" ] || [ "$PROFILE" = "hub" ] || die "--profile must be core or hub"
  fi
}

# Generated from MINERU_NPU_DEVICES (see prepare_mineru_devices); layered on top of docker-compose.yml.
mineru_npu_override() { printf '%s' "$SCRIPT_DIR/docker-compose.mineru-npu.yml"; }

compose() {
  local args=()
  if [ -f "$(mineru_npu_override)" ]; then
    args+=(-f "$(mineru_npu_override)")
  fi
  if [ "$PROFILE" = "hub" ]; then
    args+=(--profile hub)
  fi
  if [ "${WITH_MINERU:-$(get_env DEEPANALYZE_WITH_MINERU)}" = "1" ]; then
    args+=(--profile mineru)
  fi
  if [ "${WITH_SEARXNG:-$(get_env DEEPANALYZE_WITH_SEARXNG)}" = "1" ]; then
    args+=(--profile searxng)
  fi
  "${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" "${args[@]}" "$@"
}

detect_compose() {
  if docker compose version >/dev/null 2>&1; then
    COMPOSE_CMD=(docker compose)
  elif command -v docker-compose >/dev/null 2>&1 && docker-compose version >/dev/null 2>&1; then
    COMPOSE_CMD=(docker-compose)
  else
    die "Docker Compose v2 is required. Install the Compose plugin or the standalone docker-compose v2 binary."
  fi
}

get_env() {
  local key="$1" value
  value="$(awk -F= -v key="$key" '$1 == key {print substr($0, length(key) + 2); exit}' "$ENV_FILE" 2>/dev/null || true)"
  printf '%s' "$value"
}

set_env() {
  local key="$1" value="$2" tmp
  tmp="$(mktemp "$SCRIPT_DIR/.env.XXXXXX")"
  awk -F= -v key="$key" -v value="$value" '
    BEGIN { replaced = 0 }
    $1 == key {
      if (!replaced) { print key "=" value; replaced = 1 }
      next
    }
    { print }
    END { if (!replaced) print key "=" value }
  ' "$ENV_FILE" > "$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$ENV_FILE"
}

random_secret() {
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex 32
  else
    od -An -N32 -tx1 /dev/urandom | tr -d ' \n'
  fi
}

resolve_path() {
  local path="$1"
  (cd -- "$SCRIPT_DIR" && cd -- "$path" && pwd)
}

init_env() {
  if [ ! -f "$ENV_FILE" ]; then
    [ -f "$SCRIPT_DIR/.env.example" ] || die ".env.example not found"
    cp "$SCRIPT_DIR/.env.example" "$ENV_FILE"
    chmod 600 "$ENV_FILE"
    log "Created $ENV_FILE"
  else
    chmod 600 "$ENV_FILE"
  fi

  local generated=(KNOWLEDGE_SERVICE_SECRET TOOL_PLATFORM_DELEGATION_SECRET TOOL_PLATFORM_AGENT_DELEGATION_SECRET PG_PASSWORD HUB_PG_PASSWORD REDIS_PASSWORD AGENT_ENGINE_SECRET DA_ENGINE_SECRET JWT_SECRET JWT_REFRESH_SECRET HUB_DATA_KEY SEARXNG_SECRET)
  local key value
  for key in "${generated[@]}"; do
    value="$(get_env "$key")"
    if [[ -z "$value" || "$value" == "change-me" ]]; then
      set_env "$key" "$(random_secret)"
    fi
  done

  # The TS client and Java server must use the same shared secret.
  set_env DA_ENGINE_SECRET "$(get_env AGENT_ENGINE_SECRET)"
  if [ -n "$PROFILE" ]; then
    set_env DEEPANALYZE_PROFILE "$PROFILE"
  else
    PROFILE="$(get_env DEEPANALYZE_PROFILE)"
    [ -n "$PROFILE" ] || PROFILE="core"
  fi

  local profile_from_env
  profile_from_env="$(get_env DEEPANALYZE_PROFILE)"
  [ "$profile_from_env" = "$PROFILE" ] || die "Could not persist DEEPANALYZE_PROFILE"
  [ "$PROFILE" = "core" ] || [ "$PROFILE" = "hub" ] || die "DEEPANALYZE_PROFILE must be core or hub"

  if [ -z "$WITH_MINERU" ]; then
    WITH_MINERU="$(get_env DEEPANALYZE_WITH_MINERU)"
    [ -n "$WITH_MINERU" ] || WITH_MINERU="0"
  fi
  if [ "$WITH_MINERU" != "0" ] && [ "$WITH_MINERU" != "1" ]; then
    die "DEEPANALYZE_WITH_MINERU must be 0 or 1"
  fi
  set_env DEEPANALYZE_WITH_MINERU "$WITH_MINERU"
  # Tool services use MINERU_ENABLED / MINERU_API_URL until a MinerU configuration is saved in the
  # settings page; without them the tool images fall back to the public MinerU service. Enable the
  # bundled parser only when it is deployed; an external address set by the user is kept.
  [ -n "$(get_env MINERU_API_URL)" ] || set_env MINERU_API_URL "$MINERU_SERVICE_URL"
  if [ "$WITH_MINERU" = "1" ]; then
    set_env MINERU_ENABLED true
  elif [ "$(get_env MINERU_API_URL)" = "$MINERU_SERVICE_URL" ]; then
    set_env MINERU_ENABLED false
  elif [ -z "$(get_env MINERU_ENABLED)" ]; then
    set_env MINERU_ENABLED true
  fi

  if [ -z "$WITH_SEARXNG" ]; then
    WITH_SEARXNG="$(get_env DEEPANALYZE_WITH_SEARXNG)"
    [ -n "$WITH_SEARXNG" ] || WITH_SEARXNG="0"
  fi
  if [ "$WITH_SEARXNG" != "0" ] && [ "$WITH_SEARXNG" != "1" ]; then
    die "DEEPANALYZE_WITH_SEARXNG must be 0 or 1"
  fi
  set_env DEEPANALYZE_WITH_SEARXNG "$WITH_SEARXNG"
  # tool-main reaches the bundled SearXNG by service name; an address set by the user is kept
  if [ "$WITH_SEARXNG" = "1" ] && [ -z "$(get_env SEARXNG_URL)" ]; then
    set_env SEARXNG_URL "$SEARXNG_SERVICE_URL"
  elif [ "$WITH_SEARXNG" = "0" ] && [ "$(get_env SEARXNG_URL)" = "$SEARXNG_SERVICE_URL" ]; then
    set_env SEARXNG_URL ""
  fi
}

# MinerU on NPU cards: map exactly the cards listed in MINERU_NPU_DEVICES (host ids) into the MinerU
# container and run one worker per card behind mineru-router. Inside the container the mapped cards are
# numbered from 0, so the container is told to use all cards it sees. Without NPU cards the override is
# removed and MinerU keeps its CPU (or single-device) layout.
prepare_mineru_devices() {
  local devices count id dev path mem_gb
  devices="$(get_env MINERU_NPU_DEVICES | tr -d ' ')"
  if [ "$WITH_MINERU" != "1" ] || [ "$(get_env MINERU_DEVICE)" != "npu" ] || [ -z "$devices" ]; then
    rm -f "$(mineru_npu_override)"
    return 0
  fi
  [[ "$devices" =~ ^[0-9]+(,[0-9]+)*$ ]] || die "MINERU_NPU_DEVICES must be card ids separated by commas, e.g. 0,1,2,3"
  local device_lines=() volume_lines=()
  count=0
  for id in ${devices//,/ }; do
    [ -e "/dev/davinci$id" ] || warn "/dev/davinci$id does not exist on this host"
    device_lines+=("      - /dev/davinci$id:/dev/davinci$id")
    count=$((count + 1))
  done
  for dev in davinci_manager devmm_svm hisi_hdc; do
    [ -e "/dev/$dev" ] && device_lines+=("      - /dev/$dev:/dev/$dev")
  done
  for path in /usr/local/dcmi /usr/local/bin/npu-smi /etc/ascend_install.info; do
    [ -e "$path" ] && volume_lines+=("      - $path:$path:ro")
  done
  {
    echo "# Generated by install.sh from MINERU_NPU_DEVICES=$devices. Do not edit; change .env and rerun."
    echo "services:"
    echo "  mineru:"
    echo "    devices:"
    printf '%s\n' "${device_lines[@]}"
    if [ "${#volume_lines[@]}" -gt 0 ]; then
      echo "    volumes:"
      printf '%s\n' "${volume_lines[@]}"
    fi
    echo "    environment:"
    echo "      MINERU_DEVICES: all"
  } > "$(mineru_npu_override)"
  mem_gb="$(get_env MINERU_MEM | sed -n 's/^\([0-9][0-9]*\)[gG]$/\1/p')"
  if [ -n "$mem_gb" ] && [ "$mem_gb" -lt $((count * 6)) ]; then
    warn "MINERU_MEM=${mem_gb}g is low for $count NPU workers (about 6g each); raise MINERU_MEM and MINERU_CPUS"
  fi
  case "$(get_env MINERU_IMAGE)" in *-cpu) warn "MINERU_IMAGE=$(get_env MINERU_IMAGE) looks like a CPU build; set an NPU image (MINERU_DEVICE=npu builds one)";; esac
  log "MinerU: $count NPU card(s) ($devices), one worker per card behind mineru-router"
}

validate_env() {
  local execution_profile deploy_mode
  execution_profile="$(get_env DA_REMOTE_PROFILE)"
  case "$execution_profile" in knowledge|chat|setup) ;; *) die "DA_REMOTE_PROFILE must explicitly be knowledge, chat or setup" ;; esac
  deploy_mode="$(get_env DA_DEPLOY_MODE)"
  case "$deploy_mode" in dev|release) ;; *) die "DA_DEPLOY_MODE must be dev or release" ;; esac
  if [ "$execution_profile" = setup ]; then COMPOSE_FILE="$SCRIPT_DIR/docker-compose.setup.yml"; fi
  if [ "$deploy_mode" = release ]; then
    SKIP_BUILD=1
    command -v node >/dev/null || die "node is required for release verification"
    node "$SCRIPT_DIR/release.mjs" verify "$(get_env RELEASE_MANIFEST)" "$ENV_FILE" || die "Release manifest rejected"
  fi
  [ "$(get_env TOOL_PLATFORM_DELEGATION_SECRET)" != "$(get_env TOOL_PLATFORM_AGENT_DELEGATION_SECRET)" ] || die "TS and Java delegation keys must differ"

  local key value core_db core_user hub_db hub_user
  core_db="$(get_env PG_DATABASE)"
  core_user="$(get_env PG_USER)"
  hub_db="$(get_env HUB_PG_DATABASE)"
  hub_user="$(get_env HUB_PG_USER)"

  [[ "$core_db" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "PG_DATABASE must be a PostgreSQL identifier"
  [[ "$hub_db" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "HUB_PG_DATABASE must be a PostgreSQL identifier"
  [[ "$core_user" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "PG_USER must be a PostgreSQL identifier"
  [[ "$hub_user" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "HUB_PG_USER must be a PostgreSQL identifier"
  [ "$core_db" != "$hub_db" ] || die "PG_DATABASE and HUB_PG_DATABASE must be different logical databases"
  [ "$core_user" != "$hub_user" ] || die "PG_USER and HUB_PG_USER must be different roles"

  case "$COMMAND" in
    install|start|upgrade)
      if [ "$execution_profile" != setup ]; then
      for key in LLM_API_KEY DA_MODEL_BASE_URL DA_MODEL_NAME; do
        value="$(get_env "$key")"
        [[ -n "$value" && "$value" != "change-me" && "$value" != "https://model.example.com/v1" ]] \
          || die "$key is empty or still a placeholder. Edit $ENV_FILE, then rerun."
      done
      fi
      ;;
  esac

  if [ "$PROFILE" = "hub" ] && [[ "$COMMAND" == "install" || "$COMMAND" == "upgrade" ]]; then
    for key in JWT_SECRET JWT_REFRESH_SECRET HUB_DATA_KEY HUB_EXTERNAL_URL; do
      value="$(get_env "$key")"
      [[ -n "$value" && "$value" != "change-me" ]] || die "Hub mode requires a real $key in $ENV_FILE"
    done
  fi
}

preflight() {
  command -v docker >/dev/null 2>&1 || die "docker is required"
  docker info >/dev/null 2>&1 || die "Docker daemon is not reachable"
  detect_compose
  command -v curl >/dev/null 2>&1 || die "curl is required"

  if [ "$(uname -m)" != "x86_64" ]; then
    warn "Detected $(uname -m). x86_64 is the primary tested architecture; ARM64 is experimental and may fail on native Python packages."
  fi

  [ -f "$ROOT_DIR/Dockerfile.prod" ] || die "DeepAnalyze source not found: $ROOT_DIR"

  if [ "$SKIP_BUILD" -eq 0 ] && [ "$(get_env DA_REMOTE_PROFILE)" != setup ]; then
    AGENT_SOURCE_RESOLVED="$(resolve_path "$(get_env AGENT_SOURCE)")" \
      || die "Cannot resolve AGENT_SOURCE: $(get_env AGENT_SOURCE)"
    [ -f "$AGENT_SOURCE_RESOLVED/common/agents/deepanalyze-java/deploy/Dockerfile" ] \
      || die "Java Agent source not found under AGENT_SOURCE"
    [ -f "$AGENT_SOURCE_RESOLVED/$TOOL_SOURCE_SUBDIR/deploy/main-service.Dockerfile" ] \
      || die "Tool service source not found: AGENT_SOURCE/$TOOL_SOURCE_SUBDIR"
    if [ -n "$(get_env TOOL_SOURCE)" ]; then
      warn "TOOL_SOURCE is no longer used; tool services build from AGENT_SOURCE/$TOOL_SOURCE_SUBDIR"
    fi

    if [ "$PROFILE" = "hub" ]; then
      [ -f "$ROOT_DIR/../deepanalyze-hub/Dockerfile.prod" ] || die "deepanalyze-hub source not found"
    fi
  fi

  local available_kb docker_root check_path
  if command -v df >/dev/null 2>&1; then
    docker_root="$(docker info --format '{{.DockerRootDir}}' 2>/dev/null || true)"
    for check_path in "$SCRIPT_DIR" "${docker_root:-/var/lib/docker}"; do
      # Remote, rootless or Docker Desktop daemons keep their data outside this host's filesystem
      if [ ! -d "$check_path" ]; then
        warn "Cannot check free space on $check_path from this host; make sure the Docker host has 20 GB free"
        continue
      fi
      available_kb="$(df -Pk "$check_path" | awk 'NR == 2 {print $4}')"
      if [ "${available_kb:-0}" -lt 20971520 ]; then
        die "Less than 20 GB free on $check_path. The knowledge-service image alone can be 6-8 GB."
      fi
    done
  fi

  if command -v ss >/dev/null 2>&1; then
    local port service container_id
    for service in deepanalyze hub; do
      [ "$service" != "hub" ] || [ "$PROFILE" = "hub" ] || continue
      if [ "$service" = "deepanalyze" ]; then
        port="$(get_env DEEPANALYZE_PORT)"
      else
        port="$(get_env HUB_PORT)"
      fi
      container_id="$(compose ps -q "$service" 2>/dev/null || true)"
      if [ -n "$port" ] && ss -ltn "sport = :$port" 2>/dev/null | grep -q LISTEN; then
        if [ -n "$container_id" ]; then
          log "Port $port is already bound by the existing $service container"
        else
          die "Port $port is already in use"
        fi
      fi
    done
  fi

  compose config --quiet
  log "Preflight passed"
}

build_java() {
  command -v node >/dev/null || die "node is required for source/artifact provenance"
  command -v "${MAVEN_CMD:-mvn}" >/dev/null || die "Maven and the matching JDK must be installed for dev source builds"
  local core runtime
  core="$(resolve_path "$(get_env CORE_SOURCE)")" || die "CORE_SOURCE is required"
  runtime="$(resolve_path "$(get_env RUNTIME_SOURCE)")" || die "RUNTIME_SOURCE is required"
  node "$SCRIPT_DIR/java-build.mjs" "$core" "$runtime" "$AGENT_SOURCE_RESOLVED" "$SCRIPT_DIR/java-build-receipt.json" || die "Fresh Java source build failed"
}

build_images() {
  if [ "$SKIP_BUILD" -eq 1 ] || [ "$(get_env SKIP_BUILD)" = "1" ]; then
    return 0
  fi
  if [ "$(get_env DA_REMOTE_PROFILE)" = setup ]; then
    docker build -f "$ROOT_DIR/Dockerfile.prod" -t "$(get_env DEEPANALYZE_IMAGE)" "$ROOT_DIR"
    return
  fi
  build_java
  local services=(postgres deepanalyze agent tool-main tool-knowledge)
  [ "$PROFILE" = "hub" ] && services+=(hub)
  [ "$WITH_MINERU" = "1" ] && services+=(mineru)
  compose build "${services[@]}"
}

archive_current_images() {
  local key image timestamp
  timestamp="$(date +%Y%m%d-%H%M%S)"
  for key in DEEPANALYZE_IMAGE AGENT_IMAGE TOOL_MAIN_IMAGE TOOL_KNOWLEDGE_IMAGE POSTGRES_IMAGE HUB_IMAGE; do
    image="$(get_env "$key")"
    if [ -n "$image" ] && docker image inspect "$image" >/dev/null 2>&1; then
      docker tag "$image" "$image-rollback-$timestamp"
      log "Tagged rollback image: $image-rollback-$timestamp"
    fi
  done
}

deactivate_hub_if_needed() {
  if [ "$PROFILE" != "core" ]; then
    return
  fi
  local hub_id
  hub_id="$("${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile hub ps -q hub 2>/dev/null || true)"
  if [ -n "$hub_id" ]; then
    "${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile hub rm -sf hub
    log "Stopped and removed the optional hub service"
  fi
}

deactivate_searxng_if_needed() {
  if [ "$WITH_SEARXNG" = "1" ]; then
    return
  fi
  local searxng_id
  searxng_id="$("${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile searxng ps -q searxng 2>/dev/null || true)"
  if [ -n "$searxng_id" ]; then
    "${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile searxng rm -sf searxng
    log "Stopped and removed the optional SearXNG service"
  fi
}

deactivate_mineru_if_needed() {
  if [ "$WITH_MINERU" = "1" ]; then
    return
  fi
  local mineru_id
  mineru_id="$("${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile mineru ps -q mineru 2>/dev/null || true)"
  if [ -n "$mineru_id" ]; then
    "${COMPOSE_CMD[@]}" --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile mineru rm -sf mineru
    log "Stopped and removed the optional MinerU service"
  fi
}

start_stack() {
  if [ -f "$SCRIPT_DIR/.execution-resume-required" ] && [ "${RESUME_INFLIGHT_UNKNOWN_ACK:-0}" != 1 ]; then
    die "Snapshot/restore has UNKNOWN inflight work. Reconcile external effects, then explicitly set RESUME_INFLIGHT_UNKNOWN_ACK=1"
  fi
  if [ "$PROFILE" = "hub" ]; then
    ensure_hub_database
  fi
  deactivate_hub_if_needed
  deactivate_mineru_if_needed
  deactivate_searxng_if_needed
  # TS migration process exits before any Java/application writer is admitted.
  compose up -d --no-build postgres
  wait_for_service postgres 180
  migrate_empty_database
  compose run --rm --no-deps --entrypoint bun -e DA_SCHEMA_MODE=verify deepanalyze run dist/store/migrate-cli.js --verify-only
  if [ "$(get_env DA_REMOTE_PROFILE)" = setup ]; then
    compose up -d --no-build --no-deps deepanalyze
    return
  fi
  compose up -d --no-build redis tool-main tool-knowledge
  compose up -d --no-build agent
  compose up -d --no-build deepanalyze
  [ "$PROFILE" != hub ] || compose up -d --no-build hub
  [ "$WITH_MINERU" != 1 ] || compose up -d --no-build mineru
  [ "$WITH_SEARXNG" != 1 ] || compose up -d --no-build searxng
}

# A new core database has no TS schema yet: create it once before the verify-only gate.
# A database that already has migrations is never migrated here (use: migrate --confirm).
# The check goes over TCP so it only sees the real server, not the initdb bootstrap one.
migrate_empty_database() {
  local applied="" elapsed=0
  while [ "$elapsed" -lt 120 ]; do
    applied="$(compose exec -T postgres sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -h 127.0.0.1 -At -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT to_regclass('"'"'_pg_migrations'"'"') IS NOT NULL"' \
      2>/dev/null </dev/null || true)"
    [ -z "$applied" ] || break
    sleep 3
    elapsed=$((elapsed + 3))
  done
  case "$applied" in
    t) ;;
    f)
      log "Empty core database: applying the TS schema"
      compose run --rm --no-deps --entrypoint bun -e DA_SCHEMA_MODE=migrate deepanalyze run dist/store/migrate-cli.js
      ;;
    *) die "Cannot inspect the core database $(get_env PG_DATABASE)" ;;
  esac
}

wait_for_service() {
  local service="$1" timeout="${2:-180}" elapsed=0 container_id status
  log "Waiting for $service"
  while [ "$elapsed" -lt "$timeout" ]; do
    container_id="$(compose ps -q "$service")"
    if [ -z "$container_id" ]; then
      die "Container for $service was not created"
    fi
    status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container_id")"
    if [ "$status" = "healthy" ] || [ "$status" = "running" ]; then
      return 0
    fi
    if [ "$status" = "unhealthy" ] || [ "$status" = "exited" ]; then
      compose logs --tail=100 "$service"
      die "$service is $status"
    fi
    sleep 5
    elapsed=$((elapsed + 5))
  done
  compose logs --tail=100 "$service"
  die "$service did not become healthy within ${timeout}s"
}

ensure_hub_database() {
  compose up -d --no-build postgres
  wait_for_service postgres 180
  compose exec -T postgres sh -c \
    'psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --set=hub_database="$HUB_PG_DATABASE" --set=hub_user="$HUB_PG_USER" --set=hub_password="$HUB_PG_PASSWORD"' <<'SQL'
SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'hub_user', :'hub_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'hub_user')
\gexec

ALTER ROLE :"hub_user" WITH LOGIN PASSWORD :'hub_password';

SELECT format('CREATE DATABASE %I OWNER %I', :'hub_database', :'hub_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'hub_database')
\gexec

ALTER DATABASE :"hub_database" OWNER TO :"hub_user";
SQL
}

wait_for_health() {
  if [ "$(get_env DA_REMOTE_PROFILE)" = setup ]; then
    wait_for_service deepanalyze 180
    local code
    code="$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$(get_env DEEPANALYZE_PORT)/api/ready")"
    [ "$code" = 503 ] || die "Setup must remain execution-unready"
    log "Setup control plane only; execution remains disabled"
    return
  fi
  local service
  local services=(postgres redis agent tool-main tool-knowledge deepanalyze)
  [ "$PROFILE" = "hub" ] && services+=(hub)
  [ "$WITH_MINERU" = "1" ] && services+=(mineru)
  [ "$WITH_SEARXNG" = "1" ] && services+=(searxng)

  for service in "${services[@]}"; do
    wait_for_service "$service" 180
  done

  local ts_port hub_port
  ts_port="$(get_env DEEPANALYZE_PORT)"
  curl -fsS "http://localhost:$ts_port/api/health" >/dev/null || die "DeepAnalyze HTTP health check failed"
  if [ "$PROFILE" = "hub" ]; then
    hub_port="$(get_env HUB_PORT)"
    curl -fsS "http://localhost:$hub_port/api/health" >/dev/null || die "Hub HTTP health check failed"
  fi
  log "All services are healthy"
}

container_env() {
  local service="$1" key="$2" container_id
  container_id="$(compose ps -q "$service")"
  [ -n "$container_id" ] || return 0
  docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$container_id" | awk -F= -v key="$key" '$1 == key {print substr($0, length(key) + 2); exit}'
}

container_data_mount() {
  local service="$1" container_id
  container_id="$(compose ps -q "$service")"
  [ -n "$container_id" ] || return 0
  docker inspect --format '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{println .Name}}{{end}}{{end}}' "$container_id"
}

# deepanalyze, agent, tool-main and tool-knowledge must see the same files under /app/data: write a
# marker as deepanalyze and read it back from the others; the agent must also be able to write inside
# a session directory that deepanalyze created.
check_shared_files() {
  local token marker probe_dir service seen bad=0
  token="doctor-$(random_secret | cut -c1-16)"
  marker="/app/data/.doctor-shared-check"
  probe_dir="/app/data/sessions/.doctor-shared-check"
  if ! compose exec -T deepanalyze sh -c 'printf "%s" "$1" > "$2" && mkdir -p "$3"' doctor "$token" "$marker" "$probe_dir" \
    </dev/null; then
    err "deepanalyze cannot write to /app/data"
    return 1
  fi
  for service in agent tool-main tool-knowledge; do
    seen="$(compose exec -T "$service" cat "$marker" 2>/dev/null </dev/null || true)"
    if [ "$seen" != "$token" ]; then
      err "$service does not see the files deepanalyze writes to /app/data"; bad=1
    fi
  done
  if ! compose exec -T agent sh -c 'touch "$1/probe"' doctor "$probe_dir" </dev/null; then
    err "agent cannot write into session directories created by deepanalyze"; bad=1
  fi
  compose exec -T deepanalyze rm -rf "$marker" "$probe_dir" </dev/null || true
  [ "$bad" -ne 0 ] || log "Shared files: deepanalyze, agent, tool-main and tool-knowledge see the same /app/data"
  return "$bad"
}

# The agent mounts the tool-main / tool-knowledge tools only when their addresses answer, and its
# workspace has to be DA_DATA_DIR/sessions on the shared volume; its /ready reports both.
check_agent_wiring() {
  local report name bad=0
  report="$(compose exec -T agent python3 -c '
import json, urllib.error, urllib.request
try:
    body = urllib.request.urlopen("http://127.0.0.1:8192/ready", timeout=15).read()
except urllib.error.HTTPError as error:
    body = error.read()
components = json.loads(body).get("components", {})
for name, state in (components.get("toolServices") or {}).items():
    print("toolService", name, state)
print("dataDir", components.get("dataDir"))
' 2>/dev/null </dev/null || true)"
  if [ -z "$report" ]; then
    err "agent /ready is not reachable"
    return 1
  fi
  for name in tool-platform knowledge-service; do
    if ! printf '%s\n' "$report" | grep -qx "toolService $name up"; then
      err "agent cannot use $name tools ($(printf '%s\n' "$report" | grep "^toolService $name " || echo 'not configured'))"
      bad=1
    fi
  done
  if ! printf '%s\n' "$report" | grep -qx "dataDir up"; then
    err "agent workspace is not DA_DATA_DIR/sessions on the shared volume ($(printf '%s\n' "$report" | grep '^dataDir'))"
    bad=1
  fi
  [ "$bad" -ne 0 ] || log "agent: tool-platform and knowledge-service tools mounted, workspace on the shared volume"
  return "$bad"
}

# The embedding server is not part of the stack. Without it (or a remote provider configured in
# settings) retrieval falls back to hash vectors, so this is a warning, not a failure.
check_embedding() {
  local url
  url="http://$(get_env EMBEDDING_HOST):$(get_env EMBEDDING_PORT)/health"
  if compose exec -T deepanalyze bun -e \
    "fetch('$url',{signal:AbortSignal.timeout(5000)}).then(r=>process.exit(r.ok?0:1),()=>process.exit(1))" \
    >/dev/null 2>&1 </dev/null; then
    log "Embedding server $url: reachable"
  else
    warn "Embedding server $url is not reachable from deepanalyze; retrieval falls back to hash vectors unless a remote embedding provider is configured in settings"
  fi
}

doctor() {
  if [ "$(get_env DA_REMOTE_PROFILE)" = setup ]; then
    wait_for_health
    return
  fi
  compose ps
  local failed=0 core_db hub_db service
  core_db="$(get_env PG_DATABASE)"
  hub_db="$(get_env HUB_PG_DATABASE)"

  for service in postgres redis agent tool-main tool-knowledge deepanalyze; do
    local container_id status
    container_id="$(compose ps -q "$service")"
    if [ -z "$container_id" ]; then
      err "$service is missing"; failed=1; continue
    fi
    status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container_id")"
    if [ "$status" != "healthy" ] && [ "$status" != "running" ]; then
      err "$service status: $status"; failed=1
    else
      log "$service: $status"
    fi
  done

  if [ "$WITH_SEARXNG" = "1" ]; then
    local searxng_id searxng_status
    searxng_id="$(compose ps -q searxng)"
    if [ -z "$searxng_id" ]; then
      err "searxng is missing"; failed=1
    else
      searxng_status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$searxng_id")"
      if [ "$searxng_status" != "healthy" ]; then
        err "searxng status: $searxng_status"; failed=1
      else
        log "searxng: $searxng_status"
      fi
    fi
  fi

  if [ "$WITH_MINERU" = "1" ]; then
    local mineru_id status
    mineru_id="$(compose ps -q mineru)"
    if [ -z "$mineru_id" ]; then
      err "mineru is missing"; failed=1
    else
      status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$mineru_id")"
      if [ "$status" != "healthy" ]; then
        err "mineru status: $status"; failed=1
      else
        log "mineru: $status"
      fi
    fi
  fi

  if [ "$PROFILE" = "hub" ]; then
    local hub_id
    hub_id="$(compose ps -q hub)"
    [ -n "$hub_id" ] || { err "hub is missing"; failed=1; }
    if [ "$(container_env hub PG_DATABASE)" = "$core_db" ]; then
      err "Hub is using the core database instead of $hub_db"; failed=1
    fi
    if [ "$(container_env hub PG_DATABASE)" != "$hub_db" ]; then
      err "Hub is not using Hub database $hub_db"; failed=1
    fi
  fi

  for service in deepanalyze tool-main tool-knowledge; do
    if [ "$(container_env "$service" PG_DATABASE)" != "$core_db" ]; then
      err "$service is not using core database $core_db"; failed=1
    fi
  done
  if [[ "$(container_env agent DA_PG_JDBC_URL)" != *"/$core_db" ]]; then
    err "agent is not using core database $core_db"; failed=1
  fi

  local expected_data_volume service_mount
  expected_data_volume="$(get_env DATA_VOLUME_NAME)"
  for service in deepanalyze agent tool-main tool-knowledge; do
    service_mount="$(container_data_mount "$service")"
    if [ "$service_mount" != "$expected_data_volume" ]; then
      err "$service is not using shared volume $expected_data_volume at /app/data"
      failed=1
    fi
  done
  check_shared_files || failed=1
  check_agent_wiring || failed=1
  check_embedding

  local ts_port
  ts_port="$(get_env DEEPANALYZE_PORT)"
  if curl -fsS "http://localhost:$ts_port/api/health" >/dev/null; then
    log "DeepAnalyze API: healthy"
  else
    err "DeepAnalyze API is not reachable"; failed=1
  fi

  if [ "$PROFILE" = "hub" ]; then
    local hub_port
    hub_port="$(get_env HUB_PORT)"
    if curl -fsS "http://localhost:$hub_port/api/health" >/dev/null; then
      log "Hub API: healthy"
    else
      err "Hub API is not reachable"; failed=1
    fi
  fi

  if [ "$failed" -eq 0 ]; then
    log "Doctor passed"
  else
    die "Doctor found problems"
  fi
}

# Backup is a deliberate maintenance outage. Failure leaves writers stopped.
backup() {
  [ "${CONFIRM:-0}" = 1 ] || die "backup stops writers; add --confirm"
  [ "$(get_env DA_DEPLOY_MODE)" = release ] || die "backup requires a validated release manifest"
  [ "$(get_env DA_REMOTE_PROFILE)" != setup ] || die "setup has no execution snapshot"
  local backup_dir="$BACKUP_ROOT/$(date +%Y%m%d-%H%M%S)" clients
  mkdir -p "$backup_dir"; chmod 700 "$BACKUP_ROOT" "$backup_dir"
  printf '%s\n' "inflight-unknown; manual reconciliation required" > "$SCRIPT_DIR/.execution-resume-required"
  # Stop all claimers and writers, with a bounded graceful shutdown. A terminated
  # invocation is UNKNOWN, never silently successful or safe to execute again.
  compose stop -t "${DRAIN_TIMEOUT_SECONDS:-120}" deepanalyze agent tool-main tool-knowledge
  [ "$PROFILE" != hub ] || compose stop -t 120 hub
  compose stop -t 120 redis
  compose run --rm --no-deps --entrypoint bun -e DA_SCHEMA_MODE=verify deepanalyze run dist/store/migrate-cli.js --verify-only || die "Actual database is not compatible with snapshot schema 056"
  clients="$(compose exec -T postgres psql -At -U "$(get_env PG_USER)" -d "$(get_env PG_DATABASE)" -c "SELECT count(*) FROM pg_stat_activity WHERE backend_type='client backend' AND pid<>pg_backend_pid();")"
  [ "$clients" = 0 ] || die "Other PG clients remain; exclusive writer ownership is required"
  compose exec -T postgres pg_dump -U "$(get_env PG_USER)" "$(get_env PG_DATABASE)" > "$backup_dir/core.sql"
  if [ "$PROFILE" = hub ]; then
    compose exec -T postgres pg_dump -U "$(get_env HUB_PG_USER)" "$(get_env HUB_PG_DATABASE)" > "$backup_dir/hub.sql"
  fi
  local pair volume archive
  for pair in "DATA_VOLUME_NAME:data" "REDIS_VOLUME_NAME:redis"; do
    volume="$(get_env "${pair%%:*}")"; archive="${pair##*:}"
    docker run --rm --network none -v "$volume:/source:ro" -v "$backup_dir:/backup" "$(get_env POSTGRES_IMAGE)" tar czf "/backup/$archive.tar.gz" -C /source .
  done
  if [ "$PROFILE" = hub ]; then
    docker run --rm --network none -v "$(get_env HUB_VOLUME_NAME):/source:ro" -v "$backup_dir:/backup" "$(get_env POSTGRES_IMAGE)" tar czf /backup/hub-data.tar.gz -C /source .
  fi
  node "$SCRIPT_DIR/snapshot.mjs" seal "$backup_dir" "$(get_env RELEASE_MANIFEST)" || die "Snapshot verification failed; writers remain stopped"
  printf '%s\n' "$backup_dir" > "$BACKUP_ROOT/latest"
  log "Snapshot verified; stack remains stopped. Reconcile inflight UNKNOWN before explicit start: $backup_dir"
}

restore() {
  [ "${CONFIRM:-0}" = 1 ] || die "restore requires --confirm"
  [ -n "${RESTORE_DIR:-}" ] || die "restore requires a snapshot directory"
  # All validation precedes Docker mutation. Archive links/traversal are rejected.
  node "$SCRIPT_DIR/snapshot.mjs" verify "$RESTORE_DIR" "$PROFILE" || die "Snapshot rejected"
  [ "$(get_env DA_DEPLOY_MODE)" = release ] || die "Restore requires immutable release artifacts"
  node -e 'const fs=require("fs"); const a=JSON.parse(fs.readFileSync(process.argv[1])); const b=JSON.parse(fs.readFileSync(process.argv[2])); if(JSON.stringify(a.images)!==JSON.stringify(b.release.images))process.exit(1)' "$(get_env RELEASE_MANIFEST)" "$RESTORE_DIR/snapshot.json" || die "Restore must use the snapshot release images"
  local db="${RESTORE_TARGET_DATABASE:-}" hub_db="${RESTORE_TARGET_HUB_DATABASE:-}" key volume archive exists
  local restore_keys=(DATA_VOLUME_NAME REDIS_VOLUME_NAME)
  local seen_volumes="|"
  [[ "$db" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "RESTORE_TARGET_DATABASE must name a NEW database"
  [ "$db" != "$(get_env PG_DATABASE)" ] && [ "$db" != "$(get_env HUB_PG_DATABASE)" ] || die "Refusing to overwrite configured business database"
  if [ "$PROFILE" = hub ]; then
    [[ "$hub_db" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die "RESTORE_TARGET_HUB_DATABASE must name a NEW Hub database"
    [ "$hub_db" != "$db" ] && [ "$hub_db" != "$(get_env PG_DATABASE)" ] && [ "$hub_db" != "$(get_env HUB_PG_DATABASE)" ] || die "Refusing to overwrite an existing configured database"
    restore_keys+=(HUB_VOLUME_NAME)
  fi
  # Restore only into fresh named volumes; existing volumes are never emptied.
  for key in "${restore_keys[@]}"; do
    volume="$(get_env "$key")"
    [[ "$volume" =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]+$ ]] || die "Invalid target volume"
    [[ "$seen_volumes" != *"|$volume|"* ]] || die "Restore volumes must be distinct"
    seen_volumes="$seen_volumes$volume|"
    if docker volume inspect "$volume" >/dev/null 2>&1; then die "Target volume already exists: $volume"; fi
  done
  exists="$(compose exec -T postgres psql -At -U "$(get_env PG_USER)" -d postgres -c "SELECT count(*) FROM pg_database WHERE datname='$db';")"
  [ "$exists" = 0 ] || die "Target database already exists"
  if [ "$PROFILE" = hub ]; then
    exists="$(compose exec -T postgres psql -At -U "$(get_env PG_USER)" -d postgres -c "SELECT count(*) FROM pg_database WHERE datname='$hub_db';")"
    [ "$exists" = 0 ] || die "Target Hub database already exists"
    exists="$(compose exec -T postgres psql -At -U "$(get_env PG_USER)" -d postgres -c "SELECT count(*) FROM pg_roles WHERE rolname='$(get_env HUB_PG_USER)';")"
    [ "$exists" = 1 ] || die "Hub owner role must already exist on the restore PG"
  fi
  compose exec -T postgres createdb -U "$(get_env PG_USER)" -O "$(get_env PG_USER)" "$db"
  compose exec -T postgres psql -U "$(get_env PG_USER)" -d "$db" -v ON_ERROR_STOP=1 < "$RESTORE_DIR/core.sql"
  if [ "$PROFILE" = hub ]; then
    compose exec -T postgres createdb -U "$(get_env PG_USER)" -O "$(get_env HUB_PG_USER)" "$hub_db"
    compose exec -T postgres psql -U "$(get_env PG_USER)" -d "$hub_db" -v ON_ERROR_STOP=1 < "$RESTORE_DIR/hub.sql"
  fi
  for key in "${restore_keys[@]}"; do
    volume="$(get_env "$key")"; archive=data
    [ "$key" != REDIS_VOLUME_NAME ] || archive=redis
    [ "$key" != HUB_VOLUME_NAME ] || archive=hub-data
    docker volume create "$volume" >/dev/null
    docker run --rm --network none -v "$volume:/target" -v "$RESTORE_DIR:/backup:ro" "$(get_env POSTGRES_IMAGE)" tar xzf "/backup/$archive.tar.gz" -C /target
  done
  compose run --rm --no-deps --entrypoint bun -e PG_DATABASE="$db" -e DA_SCHEMA_MODE=verify deepanalyze run dist/store/migrate-cli.js --verify-only || die "Restored staging schema rejected; do not start"
  printf '%s\n' "restored-inflight-unknown; manual reconciliation required" > "$SCRIPT_DIR/.execution-resume-required"
  log "Restored into new core DB $db / Hub DB ${hub_db:-none} and fresh volumes. Nothing started or migrated. Update isolated env, verify schema/doctor, reconcile inflight UNKNOWN, then explicitly start."
}

uninstall() {
  if [ "${ASSUME_YES:-0}" != "1" ]; then
    printf 'This stops and removes containers. Type yes to continue: '
    read -r answer
    [ "$answer" = "yes" ] || die "Cancelled"
  fi

  if [ "${PURGE_DATA:-0}" = "1" ]; then
    warn "Removing all stack volumes and their data"
    compose down --volumes --remove-orphans
  else
    compose down --remove-orphans
    log "Containers removed; data volumes preserved"
  fi
}

# Sourcing only defines functions, allowing isolated command-contract tests.
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return; fi
parse_args "$@"
init_env
validate_env
prepare_mineru_devices
detect_compose

case "$COMMAND" in
  install)
    preflight
    build_images
    start_stack
    wait_for_health
    doctor
    log "DeepAnalyze remote mode is ready: http://localhost:$(get_env DEEPANALYZE_PORT)"
    [ "$PROFILE" != "hub" ] || log "deepanalyze-hub is ready: http://localhost:$(get_env HUB_PORT)"
    ;;
  start)
    preflight
    start_stack
    wait_for_health
    ;;
  stop)
    deactivate_hub_if_needed
    deactivate_mineru_if_needed
    deactivate_searxng_if_needed
    compose down --remove-orphans
    ;;
  migrate)
    [ "${CONFIRM:-0}" = 1 ] || die "Explicit schema migration needs --confirm"
    compose stop -t 120 deepanalyze
    if [ "$(get_env DA_REMOTE_PROFILE)" != setup ]; then compose stop -t 120 agent tool-main tool-knowledge; fi
    [ "$PROFILE" != hub ] || compose stop -t 120 hub
    compose up -d --no-build postgres
    wait_for_service postgres 180
    compose run --rm --no-deps --entrypoint bun -e DA_SCHEMA_MODE=migrate deepanalyze run dist/store/migrate-cli.js
    compose run --rm --no-deps --entrypoint bun -e DA_SCHEMA_MODE=verify deepanalyze run dist/store/migrate-cli.js --verify-only
    log "Migration verified. Writers remain stopped; start explicitly."
    ;;
  restart)
    compose stop -t 120 deepanalyze
    if [ "$(get_env DA_REMOTE_PROFILE)" != setup ]; then compose stop -t 120 agent tool-main tool-knowledge; fi
    start_stack
    wait_for_health
    ;;
  status) compose ps ;;
  logs)
    if [ -n "${LOG_SERVICE:-}" ]; then
      compose logs --tail=200 "$LOG_SERVICE"
    else
      compose logs --tail=200
    fi
    ;;
  doctor) doctor ;;
  backup) backup ;;
  restore) restore ;;
  upgrade)
    preflight
    die "Automatic upgrade disabled: create an explicit --confirm snapshot, verify release manifest, then start the reviewed release"
    archive_current_images
    build_images
    start_stack
    wait_for_health
    doctor
    ;;
  uninstall)
    deactivate_hub_if_needed
    uninstall
    ;;
esac
