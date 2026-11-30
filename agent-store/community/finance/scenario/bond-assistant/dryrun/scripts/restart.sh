#!/bin/bash
# 一键重启
set -e
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
bash "${SCRIPT_DIR}/stop.sh"
sleep 1
bash "${SCRIPT_DIR}/start.sh"
