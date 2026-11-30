#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPOSITORY_ROOT="$(cd "${PROJECT_ROOT}/.." && pwd)"
CCE_ROOT="${SCRIPT_DIR}/cce"

usage() {
    cat <<'HELP'
Usage: build_cce_release.sh --version VERSION --arch amd64|arm64 [options]

Build five images, export archives, assemble and verify the CCE release, then
write only consumer-cce-VERSION-ARCH.tar.gz, retaining checksums inside it.

Options:
  --cpu-level v1|v2        JiuwenBox CPU compatibility level (default: v1)
  --output-dir DIR        Output directory (default: consumer/dist/cce)
  --images-manifest FILE  Reuse prepared image metadata; requires --input-root
  --input-root DIR        Reuse prepared archives; skips image builds
  -h, --help              Show this help
HELP
}
fail() { echo "Error: $*" >&2; exit 2; }
VERSION=""; ARCH=""; CPU_LEVEL="v1"
IMAGES_MANIFEST=""; INPUT_ROOT=""; OUTPUT_DIR="${PROJECT_ROOT}/dist/cce"
while (($#)); do
    case "$1" in
        -h|--help) usage; exit 0 ;;
        --version|--arch|--cpu-level|--images-manifest|--input-root|--output-dir)
            (($# >= 2)) && [[ -n "$2" && "$2" != --* ]] || fail "missing value for $1"
            case "$1" in
                --version) VERSION="$2" ;;
                --arch) ARCH="$2" ;;
                --cpu-level) CPU_LEVEL="$2" ;;
                --images-manifest) IMAGES_MANIFEST="$2" ;;
                --input-root) INPUT_ROOT="$2" ;;
                --output-dir) OUTPUT_DIR="$2" ;;
            esac
            shift 2 ;;
        *) fail "unknown option: $1" ;;
    esac
done
[[ -n "$VERSION" ]] || fail "missing required option: --version"
[[ "$ARCH" == amd64 || "$ARCH" == arm64 ]] || fail "--arch must be amd64 or arm64"
[[ "$CPU_LEVEL" == v1 || "$CPU_LEVEL" == v2 ]] || fail "--cpu-level must be v1 or v2"
RELEASE_VERSION='^[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?(-[A-Za-z0-9.-]+)?(\+[A-Za-z0-9.-]+)?$'
[[ "$VERSION" =~ $RELEASE_VERSION ]] || fail "release version must have three or four numeric components with optional version suffixes"
if [[ -n "$IMAGES_MANIFEST" || -n "$INPUT_ROOT" ]]; then
    [[ -n "$IMAGES_MANIFEST" && -n "$INPUT_ROOT" ]] || fail "--images-manifest and --input-root must be supplied together"
    [[ -f "$IMAGES_MANIFEST" ]] || fail "image metadata not found: $IMAGES_MANIFEST"
    [[ -d "$INPUT_ROOT" ]] || fail "image input root not found: $INPUT_ROOT"
fi
for tool in python3 tar sha256sum; do
    command -v "$tool" >/dev/null || fail "required command not found: $tool"
done
python3 -c 'import sys, yaml; sys.exit(0 if sys.version_info >= (3, 10) else 1)' || fail "Python 3.10+ and PyYAML are required"
[[ -d "$CCE_ROOT/chart" ]] || fail "CCE chart not found: $CCE_ROOT/chart"
for notice in LICENSE NOTICE; do
    [[ -s "$REPOSITORY_ROOT/$notice" ]] || fail "required release notice missing: $notice"
done
BUNDLE="consumer-cce-${VERSION}-${ARCH}"
mkdir -p "$OUTPUT_DIR"
[[ ! -L "$OUTPUT_DIR" ]] || fail "output directory cannot be a symbolic link"
OUTPUT_DIR="$(cd "$OUTPUT_DIR" && pwd)"
for target in "$BUNDLE.tar.gz"; do
    [[ ! -e "$OUTPUT_DIR/$target" && ! -L "$OUTPUT_DIR/$target" ]] || fail "output already exists: $OUTPUT_DIR/$target"
done
if [[ -z "$IMAGES_MANIFEST" ]]; then
    command -v docker >/dev/null || fail "Docker is required for image builds"
    command -v git >/dev/null || fail "git is required for the JiuwenBox build"
    command -v flock >/dev/null || fail "flock is required for image builds"
    # Serialize local CCE image builds across versions, architectures and output paths.
    exec {IMAGE_LOCK_FD}>"${TMPDIR:-/tmp}/consumer-cce-images-${UID}.lock"
    flock -n "$IMAGE_LOCK_FD" || fail "another CCE image build is active for this user"
    docker buildx version >/dev/null || fail "Docker buildx is required"
    docker info >/dev/null || fail "Docker daemon is unavailable"
fi
# Serialize builds of the same release; remove only this invocation's temporary files.
LOCK_DIR="$OUTPUT_DIR/.$BUNDLE.build-lock"
mkdir "$LOCK_DIR" 2>/dev/null || fail "another build is active, or a previous build left a lock: $LOCK_DIR"
WORK_DIR=""
cleanup() {
    [[ -z "$WORK_DIR" ]] || rm -rf -- "$WORK_DIR"
    rmdir "$LOCK_DIR"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
# Recheck under the lock in case another invocation finished after the first check.
for target in "$BUNDLE.tar.gz"; do
    [[ ! -e "$OUTPUT_DIR/$target" && ! -L "$OUTPUT_DIR/$target" ]] || fail "output already exists: $OUTPUT_DIR/$target"
done
WORK_DIR="$(mktemp -d "$OUTPUT_DIR/.$BUNDLE.XXXXXX")"
if [[ -z "$IMAGES_MANIFEST" ]]; then
    INPUT_ROOT="$WORK_DIR/input"
    mkdir -p "$INPUT_ROOT/images"
    # '+' is valid in release versions but not in Docker tags.
    IMAGE_TAG="${VERSION//+/-}"
    ((${#IMAGE_TAG} <= 128)) || fail "release version is too long for a Docker tag"
    PLATFORM="linux/$ARCH"
    echo "Building CCE release $VERSION for $PLATFORM (JiuwenBox CPU level: $CPU_LEVEL)"
    docker buildx build --platform "$PLATFORM" --load \
        -t "onto-agent-backend:$IMAGE_TAG" -f "$PROJECT_ROOT/backend/Dockerfile" "$REPOSITORY_ROOT"
    docker buildx build --platform "$PLATFORM" --load \
        -t "onto-agent-frontend:$IMAGE_TAG" "$PROJECT_ROOT/frontend"
    docker buildx build --platform "$PLATFORM" --load \
        -t "onto-agent-auth-server:$IMAGE_TAG" "$REPOSITORY_ROOT/auth-server"
    JIUWENBOX_ARCH=amd
    [[ "$ARCH" != arm64 ]] || JIUWENBOX_ARCH=arm
    CPU_LEVEL="$CPU_LEVEL" bash "$SCRIPT_DIR/build_jiuwenbox.sh" \
        "onto-agent-jiuwenbox:$IMAGE_TAG" "$JIUWENBOX_ARCH"
    docker buildx build --platform "$PLATFORM" --load \
        -t "onto-agent-opsctl-runtime:$IMAGE_TAG" -f "$SCRIPT_DIR/opsctl-runtime/Dockerfile" "$REPOSITORY_ROOT"
    IMAGE_ARGS=()
    for image in backend frontend auth-server jiuwenbox opsctl-runtime; do
        ref="onto-agent-$image:$IMAGE_TAG"
        docker save -o "$INPUT_ROOT/images/$image.tar" "$ref"
        IMAGE_ARGS+=(--image "$image=$ref")
    done
    python3 "$CCE_ROOT/prepare_image_metadata.py" \
        --input-root "$INPUT_ROOT" --arch "$ARCH" "${IMAGE_ARGS[@]}"
    IMAGES_MANIFEST="$INPUT_ROOT/images.json"
fi
python3 "$CCE_ROOT/package_release.py" \
    --version "$VERSION" --arch "$ARCH" \
    --images-manifest "$IMAGES_MANIFEST" --input-root "$INPUT_ROOT" \
    --cce-root "$CCE_ROOT" --output-dir "$WORK_DIR/output"
(cd "$WORK_DIR/output/$BUNDLE" && sha256sum -c checksums.sha256)
tar -C "$WORK_DIR/output" -czf "$WORK_DIR/$BUNDLE.tar.gz" "$BUNDLE"
for target in "$BUNDLE.tar.gz"; do
    [[ ! -e "$OUTPUT_DIR/$target" && ! -L "$OUTPUT_DIR/$target" ]] || fail "output appeared during build: $OUTPUT_DIR/$target"
done
mv "$WORK_DIR/$BUNDLE.tar.gz" "$OUTPUT_DIR/"
printf 'CCE archive: %s\n' "$OUTPUT_DIR/$BUNDLE.tar.gz"
