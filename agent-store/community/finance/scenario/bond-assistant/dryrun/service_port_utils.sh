#!/usr/bin/env bash
# 项目根入口：供兼容旧路径 source；实现位于 scripts/
_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck disable=SC1091
. "${_ROOT}/scripts/service_port_utils.sh"
