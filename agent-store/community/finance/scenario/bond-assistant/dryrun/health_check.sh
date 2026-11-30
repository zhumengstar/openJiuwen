#!/bin/bash
# 项目根入口：转发到 scripts/
ROOT="$(cd "$(dirname "$0")" && pwd)"
exec bash "${ROOT}/scripts/health_check.sh" "$@"
