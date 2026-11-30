#!/usr/bin/env bash
# 项目根入口：转发到 scripts/（兼容 systemd ExecStartPre 旧路径）
ROOT="$(cd "$(dirname "$0")" && pwd)"
export VENDOR_DIR="${VENDOR_DIR:-${ROOT}/frontend/common/js/vendor}"
exec bash "${ROOT}/scripts/download_vendor_js.sh" "$@"
