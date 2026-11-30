#!/usr/bin/env bash
# 验证 adapter 容器所有权、运行状态、网络连接、Docker health 与 Agent Card。
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/_lib.sh"

load_management_config
check_docker
container_id="$(assert_owned_container "${ADAPTER_CONTAINER_NAME}")"

state="$(docker container inspect --format '{{.State.Status}}' "${container_id}")"
health="$(docker container inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "${container_id}")"
[ "${state}" = "running" ] || die "容器未运行：state=${state}。"
[ "${health}" = "healthy" ] || die "容器未健康：health=${health}。"

networks="$(docker container inspect --format '{{range $name, $_ := .NetworkSettings.Networks}}{{println $name}}{{end}}' "${container_id}")"
grep -Fxq "${AGENT_NETWORK}" <<< "${networks}" || die "容器未接入约定网络 ${AGENT_NETWORK}。"
verify_agent_card || die "容器内部 Agent Card 请求失败。"

# 校验容器日志滚动配置已生效（BUG 191 问题2）
ACTUAL_DRIVER="$(docker container inspect --format '{{.HostConfig.LogConfig.Type}}' "${container_id}" 2>/dev/null || echo "none")"
if [ "${ACTUAL_DRIVER}" = "json-file" ] || [ "${ACTUAL_DRIVER}" = "local" ]; then
    ACTUAL_MAX_SIZE="$(docker container inspect --format '{{index .HostConfig.LogConfig.Config "max-size"}}' "${container_id}" 2>/dev/null || echo "")"
    ACTUAL_MAX_FILE="$(docker container inspect --format '{{index .HostConfig.LogConfig.Config "max-file"}}' "${container_id}" 2>/dev/null || echo "")"
    if [ -n "${ACTUAL_MAX_SIZE}" ] && [ -n "${ACTUAL_MAX_FILE}" ]; then
        info "Docker 日志滚动已配置：driver=${ACTUAL_DRIVER}, max-size=${ACTUAL_MAX_SIZE}, max-file=${ACTUAL_MAX_FILE}"
    else
        warn "Docker 日志驱动为 ${ACTUAL_DRIVER} 但缺少 max-size/max-file 配置，请检查部署脚本版本。"
    fi
else
    warn "Docker 日志驱动为 ${ACTUAL_DRIVER}（非 json-file/local），未配置 size 轮转。请确认该驱动具备自身轮转能力。"
fi

info "验证通过：owner=${OWNER_LABEL_VALUE}, state=${state}, health=${health}, network=${AGENT_NETWORK}。"
info "宿主机入口：http://127.0.0.1:${ADAPTER_HOST_PORT}/a2a"
info "该验证不调用 Versatile；发布验收还应执行一条真实业务冒烟请求。"
