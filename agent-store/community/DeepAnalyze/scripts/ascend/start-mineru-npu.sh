#!/bin/bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

# Wrapper to launch mineru-api with CANN env sourced — ensures torch_npu can init.
#
# Usage:
#   bash scripts/ascend/start-mineru-npu.sh
#
# This script sources CANN set_env.sh, sets MINERU_DEVICE_MODE=npu, and execs
# mineru-api on port 8001. Use this when starting mineru-api manually (not via
# setup-mineru-npu.sh which has its own launch step).

set +u
ASCEND_ENV_SCRIPT="${ASCEND_ENV_SCRIPT:-/usr/local/Ascend/ascend-toolkit/set_env.sh}"
if [ -f "$ASCEND_ENV_SCRIPT" ]; then
    # shellcheck disable=SC1090
    source "$ASCEND_ENV_SCRIPT"
fi
set -u

export PYTHONPATH="/usr/local/Ascend/ascend-toolkit/latest/python/site-packages:${PYTHONPATH:-}"
export MINERU_DEVICE_MODE=npu
export PYTHONUNBUFFERED=1

exec mineru-api --host 0.0.0.0 --port "${MINERU_PORT:-8001}"
