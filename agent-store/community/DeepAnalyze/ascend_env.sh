#!/bin/bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.
# 修改记录：2026-10-21 钟河东 清理 Docling 服务引用。

# DeepAnalyze Ascend CANN environment setup for torch_npu.
#
# Source this before running any NPU Python script:
#   source ascend_env.sh
#
# This is also auto-loaded by start.py when present, so backend subprocesses
# (embedding, whisper) inherit NPU env without manual sourcing.

ASCEND_TOOLKIT_SET_ENV="${ASCEND_TOOLKIT_SET_ENV:-/usr/local/Ascend/ascend-toolkit/set_env.sh}"

if [ -f "$ASCEND_TOOLKIT_SET_ENV" ]; then
    # shellcheck disable=SC1090
    source "$ASCEND_TOOLKIT_SET_ENV"
else
    echo "[ascend_env] WARNING: CANN set_env.sh not found at $ASCEND_TOOLKIT_SET_ENV" >&2
    echo "[ascend_env]          NPU will not be available. Install CANN toolkit first." >&2
    return 1 2>/dev/null || exit 1
fi

# Ensure torch_npu's python site-packages are importable.
export PYTHONPATH="/usr/local/Ascend/ascend-toolkit/latest/python/site-packages:${PYTHONPATH:-}"

# Do NOT set TORCH_DEVICE_BACKEND_AUTOLOAD=0 — torch 2.10 autoload mechanism
# is needed for torch_npu to register the npu device backend.
# Also ensure numpy 2.0 compat shim is loaded (sitecustomize handles np.float_).
