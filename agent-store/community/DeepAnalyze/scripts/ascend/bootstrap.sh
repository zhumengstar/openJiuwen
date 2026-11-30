#!/usr/bin/env bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

# bootstrap.sh — One-click Ascend 910B3 deployment entry point for DA + HUB.
#
# Chains the four setup steps needed for out-of-the-box NPU acceleration on
# any Ascend server with CANN 8.2.RC1 installed:
#
#   1. patch-torch-npu-compat.sh  — patch torch_npu UnicodeDecodeError + NumPy 2.0 shim + decorator
#   2. setup-mineru-npu.sh        — install mineru + ftfy, download pipeline models from modelscope
#   3. verify-mineru-npu.sh       — 6-step NPU verification (health, device, HBM, parse, shape, delta)
#   4. start.py                   — launch DA backend with ascend_env auto-loaded
#
# Each step is idempotent and skipped if already done. Missing scripts are
# skipped with a warning (so bootstrap.sh works even if only some of the
# related PRs are merged — see PRs #110, #111, #113).
#
# Usage:
#   bash scripts/ascend/bootstrap.sh              # full bootstrap + start DA
#   bash scripts/ascend/bootstrap.sh --no-start   # bootstrap only, don't start DA
#   bash scripts/ascend/bootstrap.sh --verify-only # only run verification

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

NO_START=0
VERIFY_ONLY=0
for arg in "$@"; do
    case "$arg" in
        --no-start) NO_START=1 ;;
        --verify-only) VERIFY_ONLY=1 ;;
        *)
            echo "Unknown argument: $arg"
            echo "Usage: bash scripts/ascend/bootstrap.sh [--no-start|--verify-only]"
            exit 1
            ;;
    esac
done

echo "================================================================"
echo " DeepAnalyze + Hub Ascend 910B3 bootstrap"
echo " Repo: $REPO_ROOT"
echo " Date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "================================================================"

# Pre-flight: verify CANN driver is present.
if ! command -v npu-smi >/dev/null 2>&1; then
    echo "[FAIL] npu-smi not found. Install CANN driver first:"
    echo "       https://www.hiascend.com/software/cann/community"
    exit 1
fi
echo "[OK] npu-smi available"
npu-smi info | head -20 || true
echo

# Step 1: patch torch_npu + NumPy 2.0 compat
if [ "$VERIFY_ONLY" -eq 1 ]; then
    echo "[SKIP] patch-torch-npu-compat.sh (--verify-only)"
else
    PATCH_SCRIPT="$SCRIPT_DIR/patch-torch-npu-compat.sh"
    if [ -f "$PATCH_SCRIPT" ]; then
        echo "[1/4] Running patch-torch-npu-compat.sh"
        bash "$PATCH_SCRIPT"
    else
        echo "[1/4] SKIP: patch-torch-npu-compat.sh not found (PR #113 not merged)"
        echo "       Manual fix: see Issue #112 for the three compat patches"
    fi
    echo
fi

# Step 2: setup MinerU NPU (install + model download)
if [ "$VERIFY_ONLY" -eq 1 ]; then
    echo "[SKIP] setup-mineru-npu.sh (--verify-only)"
else
    SETUP_SCRIPT="$SCRIPT_DIR/setup-mineru-npu.sh"
    if [ -f "$SETUP_SCRIPT" ]; then
        echo "[2/4] Running setup-mineru-npu.sh"
        bash "$SETUP_SCRIPT"
    else
        echo "[2/4] SKIP: setup-mineru-npu.sh not found (PR #110 not merged)"
        echo "       Manual setup: pip install mineru ftfy, download pipeline models from modelscope"
    fi
    echo
fi

# Step 3: verify MinerU NPU
VERIFY_SCRIPT="$SCRIPT_DIR/verify-mineru-npu.sh"
if [ -f "$VERIFY_SCRIPT" ]; then
    echo "[3/4] Running verify-mineru-npu.sh"
    bash "$VERIFY_SCRIPT" || echo "[WARN] verify-mineru-npu.sh reported issues — MinerU may not be fully operational"
else
    echo "[3/4] SKIP: verify-mineru-npu.sh not found (PR #110 not merged)"
fi
echo

# Step 4: start DA backend
if [ "$NO_START" -eq 1 ] || [ "$VERIFY_ONLY" -eq 1 ]; then
    echo "[4/4] SKIP: start.py (--no-start or --verify-only)"
else
    echo "[4/4] Starting DA backend via start.py"
    if [ -f "$REPO_ROOT/start.py" ]; then
        # start.py auto-loads ascend_env.sh if present (PR #111). If not merged,
        # source CANN set_env.sh here so the backend subprocess inherits it.
        if [ ! -f "$REPO_ROOT/ascend_env.sh" ]; then
            echo "       ascend_env.sh not found (PR #111 not merged) — sourcing CANN set_env.sh directly"
            set +u
            # shellcheck disable=SC1091
            source /usr/local/Ascend/ascend-toolkit/set_env.sh >/dev/null 2>&1 || true
            set -u
        fi
        cd "$REPO_ROOT"
        exec python3 start.py
    else
        echo "[4/4] FAIL: start.py not found at $REPO_ROOT/start.py"
        exit 1
    fi
fi

echo
echo "================================================================"
echo " Bootstrap complete."
echo " Setup wizard: http://localhost:21000"
echo " MinerU API:   http://localhost:8001/health"
echo "================================================================"
