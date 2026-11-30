#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPOSITORY_ROOT="$(cd "${PROJECT_ROOT}/.." && pwd)"

usage() { printf 'Usage: %s --version <version> [--arch <amd|arm>] [--cpu-level <v1|v2>]\n' "$(basename "$0")"; }
detect_arch() { case "$(uname -m)" in x86_64|amd64) printf 'amd\n' ;; aarch64|arm64) printf 'arm\n' ;; *) printf 'amd\n' ;; esac; }
VERSION=""; ARCH="$(detect_arch)"; CPU_LEVEL="v2"
while [ "$#" -gt 0 ]; do
    case "$1" in
        --version) [ "$#" -ge 2 ] || { usage >&2; exit 1; }; VERSION="$2"; shift 2 ;;
        --arch) [ "$#" -ge 2 ] || { usage >&2; exit 1; }; ARCH="$2"; shift 2 ;;
        --cpu-level) [ "$#" -ge 2 ] || { usage >&2; exit 1; }; CPU_LEVEL="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 1 ;;
    esac
done
[ -n "$VERSION" ] || { usage >&2; exit 1; }
case "$ARCH" in amd) PLATFORM=linux/amd64; RELEASE_ARCH=amd64 ;; arm) PLATFORM=linux/arm64; RELEASE_ARCH=arm64 ;; *) echo "Error: Invalid arch '$ARCH'. Use 'amd' or 'arm'." >&2; exit 1 ;; esac
case "$CPU_LEVEL" in v1|v2) ;; *) echo "Error: Invalid CPU level '$CPU_LEVEL'." >&2; exit 1 ;; esac
if [ "$RELEASE_ARCH" = arm64 ]; then CPU_PROFILE=arm64; CPU_ISA=armv8-a; CPU_FLAGS='[]'; else CPU_PROFILE="amd64-${CPU_LEVEL}"; if [ "$CPU_LEVEL" = v1 ]; then CPU_ISA=x86-64-v1; CPU_FLAGS='[]'; else CPU_ISA=x86-64-v2; CPU_FLAGS='["cx16","lahf_lm","popcnt","pni","ssse3","sse4_1","sse4_2"]'; fi; fi

STAGE_ROOT="${PROJECT_ROOT}/dist/release-${VERSION}-${RELEASE_ARCH}"
BUNDLE_DIR="${STAGE_ROOT}/onto-agent"
IMAGES_DIR="${BUNDLE_DIR}/images"
OUTPUT_FILE="${PROJECT_ROOT}/dist/onto-agent-${VERSION}-linux-${RELEASE_ARCH}"
[ "$RELEASE_ARCH" = amd64 ] && OUTPUT_FILE="${OUTPUT_FILE}-${CPU_LEVEL}"
OUTPUT_FILE="${OUTPUT_FILE}.tar.gz"
NOTICE_FILES=(LICENSE NOTICE)

for notice_file in "${NOTICE_FILES[@]}"; do
    if [ ! -f "${REPOSITORY_ROOT}/${notice_file}" ] || [ ! -s "${REPOSITORY_ROOT}/${notice_file}" ]; then
        echo "Error: Required release notice is missing or empty: ${REPOSITORY_ROOT}/${notice_file}" >&2
        exit 1
    fi
done

cleanup() {
    if [ -n "${STAGE_ROOT:-}" ] && [ -d "${STAGE_ROOT}" ]; then
        rm -rf "${STAGE_ROOT}"
    fi
}
trap cleanup EXIT
rm -rf "$STAGE_ROOT"; mkdir -p "$IMAGES_DIR" "$BUNDLE_DIR/backend" "$BUNDLE_DIR/frontend" "$BUNDLE_DIR/deploy/state"
if docker buildx version >/dev/null 2>&1; then BUILD_CMD="docker buildx build --platform ${PLATFORM} --load"; else BUILD_CMD="docker build"; fi
echo "Building Consumer release ${VERSION} for ${PLATFORM} (${CPU_PROFILE})"

${BUILD_CMD} -t "onto-agent-backend:${VERSION}" -f "${PROJECT_ROOT}/backend/Dockerfile" "${REPOSITORY_ROOT}"
docker save -o "$IMAGES_DIR/onto-agent-backend-${VERSION}.tar" "onto-agent-backend:${VERSION}"
${BUILD_CMD} -t "onto-agent-frontend:${VERSION}" "$PROJECT_ROOT/frontend"
docker save -o "$IMAGES_DIR/onto-agent-frontend-${VERSION}.tar" "onto-agent-frontend:${VERSION}"
AUTH_SERVER_SRC="${PROJECT_ROOT}/../auth-server"
[ -d "$AUTH_SERVER_SRC" ] || { echo "Error: auth-server source not found: $AUTH_SERVER_SRC" >&2; exit 1; }
${BUILD_CMD} -t "onto-agent-auth-server:${VERSION}" "$AUTH_SERVER_SRC"
docker save -o "$IMAGES_DIR/onto-agent-auth-server-${VERSION}.tar" "onto-agent-auth-server:${VERSION}"
CPU_LEVEL="$CPU_LEVEL" bash "$SCRIPT_DIR/build_jiuwenbox.sh" "onto-agent-jiuwenbox:${VERSION}" "${ARCH}"
docker save -o "$IMAGES_DIR/onto-agent-jiuwenbox-${VERSION}.tar" "onto-agent-jiuwenbox:${VERSION}"
# The Solver is shipped disabled; backend/.env SOLVER_ENABLED=true turns it on.
${BUILD_CMD} -t "solver-ortools-service:${VERSION}" -f "${REPOSITORY_ROOT}/plugins/solver/engine/Dockerfile" "${REPOSITORY_ROOT}"
docker save -o "$IMAGES_DIR/solver-ortools-service-${VERSION}.tar" "solver-ortools-service:${VERSION}"

OPSCTL_RUNTIME_IMAGE="onto-agent-opsctl-runtime:${VERSION}"
OPSCTL_RUNTIME_TAR="$IMAGES_DIR/onto-agent-opsctl-runtime-${VERSION}.tar"
if docker buildx version >/dev/null 2>&1; then docker buildx build --platform "$PLATFORM" --load -t "$OPSCTL_RUNTIME_IMAGE" -f "$SCRIPT_DIR/opsctl-runtime/Dockerfile" "${REPOSITORY_ROOT}"; else docker build -t "$OPSCTL_RUNTIME_IMAGE" -f "$SCRIPT_DIR/opsctl-runtime/Dockerfile" "${REPOSITORY_ROOT}"; fi
docker save -o "$OPSCTL_RUNTIME_TAR" "$OPSCTL_RUNTIME_IMAGE"

cp "$PROJECT_ROOT/backend/.env.example" "$BUNDLE_DIR/backend/.env.example"
cp "$PROJECT_ROOT/frontend/.env.example" "$BUNDLE_DIR/frontend/.env.example"
for notice_file in "${NOTICE_FILES[@]}"; do
    cp "${REPOSITORY_ROOT}/${notice_file}" "${BUNDLE_DIR}/${notice_file}"
done
cp -r "$SCRIPT_DIR/"* "$BUNDLE_DIR/deploy/"
# The optional Solver overlay ships from the plugin directory into the same bundle path.
cp "$REPOSITORY_ROOT/plugins/solver/deploy/docker-compose.solver.release.yml" "$BUNDLE_DIR/deploy/"
rm -rf "$BUNDLE_DIR/deploy/state" "$BUNDLE_DIR/deploy/backups" "$BUNDLE_DIR/deploy/tests" "$BUNDLE_DIR/deploy/opsctl-runtime" "$BUNDLE_DIR/deploy/cce" "$BUNDLE_DIR/deploy/build_cce_release.sh" "$BUNDLE_DIR/deploy/install-cce.sh" "$BUNDLE_DIR/deploy/tls"
mkdir -p "$BUNDLE_DIR/deploy/tls"
cat > "$BUNDLE_DIR/deploy/tls/README.md" <<'EOF'
# TLS 证书目录

启用前端 HTTPS 前，将证书和私钥分别放入此目录，默认文件名为 `server.crt` 和 `server.key`。真实证书和私钥不随发布包交付。
EOF
mkdir -p "$BUNDLE_DIR/deploy/bin"
COMPOSE_PLUGIN_PATH="${DOCKER_COMPOSE_PLUGIN_PATH:-$(command -v docker-compose 2>/dev/null || true)}"
[ -z "$COMPOSE_PLUGIN_PATH" ] && [ -x /usr/libexec/docker/cli-plugins/docker-compose ] && COMPOSE_PLUGIN_PATH=/usr/libexec/docker/cli-plugins/docker-compose
[ -z "$COMPOSE_PLUGIN_PATH" ] && [ -x /usr/local/lib/docker/cli-plugins/docker-compose ] && COMPOSE_PLUGIN_PATH=/usr/local/lib/docker/cli-plugins/docker-compose
[ -n "$COMPOSE_PLUGIN_PATH" ] && [ -x "$COMPOSE_PLUGIN_PATH" ] || { echo "Error: Docker Compose v2 binary is required to package the release" >&2; exit 1; }
cp "$COMPOSE_PLUGIN_PATH" "$BUNDLE_DIR/deploy/bin/docker-compose"; chmod 0755 "$BUNDLE_DIR/deploy/bin/docker-compose"
find "$BUNDLE_DIR/deploy" -type d -name __pycache__ -prune -exec rm -rf {} +
find "$BUNDLE_DIR/deploy" -type f -name '*.pyc' -delete
find "$BUNDLE_DIR/deploy" -type f -name '*.sh' -exec sed -i 's/\r$//' {} +
chmod +x "$BUNDLE_DIR/deploy/"*.sh

cat > "$BUNDLE_DIR/deploy/manifest.json" <<MANIFEST
{
  "schema_version": "2",
  "app_version": "$VERSION",
  "release_arch": "$RELEASE_ARCH",
  "cpu_profile": "$CPU_PROFILE",
  "requirements": {"os": "linux", "cpu": {"minimum_isa": "$CPU_ISA", "required_flags": $CPU_FLAGS}, "bash_min_version": "3.2", "docker_min_version": "20.10", "required_commands": ["curl", "sha256sum", "flock", "tar", "gzip"]},
  "backend_image": "onto-agent-backend:$VERSION",
  "frontend_image": "onto-agent-frontend:$VERSION",
  "auth_server_image": "onto-agent-auth-server:$VERSION",
  "jiuwenbox_image": "onto-agent-jiuwenbox:$VERSION",
  "opsctl_runtime_image": "$OPSCTL_RUNTIME_IMAGE",
  "solver_image": "solver-ortools-service:$VERSION",
  "storage_utility_image": "onto-agent-backend:${VERSION}",
  "backend_image_tar": "images/onto-agent-backend-$VERSION.tar",
  "frontend_image_tar": "images/onto-agent-frontend-$VERSION.tar",
  "auth_server_image_tar": "images/onto-agent-auth-server-$VERSION.tar",
  "jiuwenbox_image_tar": "images/onto-agent-jiuwenbox-$VERSION.tar",
  "opsctl_runtime_image_tar": "images/onto-agent-opsctl-runtime-$VERSION.tar",
  "solver_image_tar": "images/solver-ortools-service-$VERSION.tar",
  "bundled_compose": {"path": "deploy/bin/docker-compose", "arch": "$RELEASE_ARCH"},
  "checksums_file": "checksums.txt"
}
MANIFEST
printf '%s\n' "$VERSION" > "$BUNDLE_DIR/VERSION"
(cd "$BUNDLE_DIR" && find VERSION LICENSE NOTICE deploy images -type f -print0 | sort -z | xargs -0 sha256sum > checksums.txt)
mkdir -p "$PROJECT_ROOT/dist"; rm -f "$OUTPUT_FILE"
tar -C "$STAGE_ROOT" -czf "$OUTPUT_FILE" onto-agent
echo "Full Consumer release package created: $OUTPUT_FILE"
