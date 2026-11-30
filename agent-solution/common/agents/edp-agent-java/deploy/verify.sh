#!/usr/bin/env bash
# 验证 EDP 进程、Agent Card、Redis；adapter 不可达仅警示。
set -euo pipefail
source "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/_lib.sh"

check_docker

IMAGE="$(config_value EDP_IMAGE edp-agent-java:0.1.1)"
EDP_CONTAINER="$(config_value EDP_CONTAINER edp-agent)"
HOST_PORT="$(config_value EDP_HOST_PORT 8190)"
DEPLOYMENT="$(config_value EDP_REDIS_DEPLOYMENT local)"
REDIS_CONTAINER="$(config_value EDP_REDIS_CONTAINER edp-redis)"
ADAPTER_A2A_URL="$(config_value EDP_AGENT_VERSATILE_A2A_URL http://adapter-versatile:8191)"

validate_resource_name "EDP 容器" "${EDP_CONTAINER}"
validate_port EDP_HOST_PORT "${HOST_PORT}"
validate_http_url EDP_AGENT_VERSATILE_A2A_URL "${ADAPTER_A2A_URL}"

container_exists "${EDP_CONTAINER}" || die "EDP 容器不存在：${EDP_CONTAINER}"
require_owned_container "${EDP_CONTAINER}" edp-agent
container_running "${EDP_CONTAINER}" || {
    show_recent_logs "${EDP_CONTAINER}"
    die "EDP 容器没有运行。"
}
if ! wait_for_health "${EDP_CONTAINER}" 20; then
    show_recent_logs "${EDP_CONTAINER}"
    die "EDP 容器健康检查未通过。"
fi

# 校验容器日志滚动配置已生效（BUG 191 问题2）
ACTUAL_DRIVER="$(docker container inspect --format '{{.HostConfig.LogConfig.Type}}' "${EDP_CONTAINER}" 2>/dev/null || echo "none")"
if [ "${ACTUAL_DRIVER}" = "json-file" ] || [ "${ACTUAL_DRIVER}" = "local" ]; then
    ACTUAL_MAX_SIZE="$(docker container inspect --format '{{index .HostConfig.LogConfig.Config "max-size"}}' "${EDP_CONTAINER}" 2>/dev/null || echo "")"
    ACTUAL_MAX_FILE="$(docker container inspect --format '{{index .HostConfig.LogConfig.Config "max-file"}}' "${EDP_CONTAINER}" 2>/dev/null || echo "")"
    if [ -n "${ACTUAL_MAX_SIZE}" ] && [ -n "${ACTUAL_MAX_FILE}" ]; then
        log "Docker 日志滚动已配置：driver=${ACTUAL_DRIVER}, max-size=${ACTUAL_MAX_SIZE}, max-file=${ACTUAL_MAX_FILE}"
    else
        warn "Docker 日志驱动为 ${ACTUAL_DRIVER} 但缺少 max-size/max-file 配置，请检查部署脚本版本。"
    fi
else
    warn "Docker 日志驱动为 ${ACTUAL_DRIVER}（非 json-file/local），未配置 size 轮转。请确认该驱动具备自身轮转能力。"
fi

# 校验容器内没有落日志文件（BUG 191 问题1）：日志应只走 stdout，由 Docker 日志驱动接管。
# 若这里发现 .log，说明 logging.config 没生效，依赖 agent-core-java jar 根目录的
# logback.xml 又被 Spring Boot 当作"自初始化"配置采用了，双写冗余已复现。
STRAY_LOGS="$(docker exec "${EDP_CONTAINER}" \
    find /app -maxdepth 3 -name '*.log' -type f 2>/dev/null || true)"
if [ -n "${STRAY_LOGS}" ]; then
    warn "容器内仍在落日志文件，Docker Logs 冗余未消除（BUG 191 问题1）："
    printf '%s\n' "${STRAY_LOGS}" >&2
    warn "请确认 application.yml 的 logging.config 指向 classpath:logback-edp.xml，且镜像已重新构建。"
else
    log "容器内无日志文件，日志仅走 stdout：符合预期。"
fi

docker exec "${EDP_CONTAINER}" python3 -c \
    "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8190/.well-known/agent-card.json', timeout=4).read(1)" \
    >/dev/null \
    || die "容器内 Agent Card 验证失败。"
log "容器内 Agent Card 验证通过。"

if command -v curl >/dev/null 2>&1; then
    curl -fsS --max-time 5 "http://127.0.0.1:${HOST_PORT}/.well-known/agent-card.json" >/dev/null \
        || die "宿主机端口 ${HOST_PORT} 无法访问 Agent Card。"
    log "宿主机 Agent Card 验证通过：http://127.0.0.1:${HOST_PORT}/.well-known/agent-card.json"
else
    warn "宿主机未安装 curl，已跳过宿主端口 HTTP 验证；容器内验证已通过。"
fi

if [ "${DEPLOYMENT}" = "local" ]; then
    container_exists "${REDIS_CONTAINER}" || die "local 模式的 Redis 容器不存在：${REDIS_CONTAINER}"
    require_owned_container "${REDIS_CONTAINER}" redis
    container_running "${REDIS_CONTAINER}" || die "local Redis 容器没有运行：${REDIS_CONTAINER}"
    [ "$(docker exec "${REDIS_CONTAINER}" redis-cli ping 2>/dev/null || true)" = "PONG" ] \
        || die "local Redis PING 失败。"
    log "local Redis PING 验证通过。"
else
    log "external Redis 由外部系统负责；EDP 启动健康已证明其启动时 PING/INFO 校验通过。"
fi

ADAPTER_CARD_URL="$(adapter_agent_card_url "${ADAPTER_A2A_URL}")"
if docker exec "${EDP_CONTAINER}" python3 -c \
    'import sys, urllib.request; urllib.request.urlopen(sys.argv[1], timeout=4).read(1)' \
    "${ADAPTER_CARD_URL}" >/dev/null 2>&1; then
    log "adapter 连通性验证通过：${ADAPTER_CARD_URL}"
else
    warn "adapter 连通性验证失败：${ADAPTER_CARD_URL}。EDP 自身可用，但 Versatile 业务暂不可用。"
fi

log "基础部署验证完成。"
