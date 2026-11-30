#!/usr/bin/env bash
# 仅构建 EDP Agent 镜像；不创建网络、volume 或容器。
set -euo pipefail
source "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/_lib.sh"

check_docker

IMAGE="$(config_value EDP_IMAGE edp-agent-java:0.1.1)"
validate_image_ref "${IMAGE}"

JAR_PATH="$(require_edp_engine_jar)"
log "选中运行 jar：${JAR_PATH#${SERVICE_DIR}/}"

REQUIRED_PATHS=(
    "${SERVICE_DIR}/deploy/requirements-mcp.txt"
    "${SERVICE_DIR}/deploy/config/edp-config.yaml"
    "${SERVICE_DIR}/engine/src/main/resources/governance"
    "${SERVICE_DIR}/scenarios/wealth-demo"
)
for required in "${REQUIRED_PATHS[@]}"; do
    [ -e "${required}" ] || die "Docker 构建上下文缺少：${required#${SERVICE_DIR}/}"
done

log "开始构建镜像：${IMAGE}"
docker build \
    -t "${IMAGE}" \
    -f "${SCRIPT_DIR}/Dockerfile" \
    "${SERVICE_DIR}"

log "镜像构建完成：${IMAGE}"
docker image inspect --format 'ID={{.Id}} Created={{.Created}}' "${IMAGE}"
