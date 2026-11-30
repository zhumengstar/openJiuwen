#!/bin/bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

set -e

# DeepAnalyze MinerU service entrypoint.
#
# Uses the official `mineru-api` CLI from the `mineru` package (>= 2.0) which
# provides a FastAPI server with /file_parse, /tasks, /tasks/{id}, /tasks/{id}/result,
# and /health endpoints. This matches the DA mineru-client.ts contract.
#
# Multi-platform device support (Ascend NPU / NVIDIA CUDA / CPU) is handled by
# MinerU's built-in get_device() which checks MINERU_DEVICE_MODE env var first,
# then torch.cuda.is_available(), then torch_npu.npu.is_available(), then falls
# back to "cpu". Setting MINERU_DEVICE_MODE=npu forces NPU on Ascend.
#
# Out-of-the-box on any Ascend server:
#   - Source ascend_env.sh (CANN toolkit) if present
#   - Auto-detect NPU/CUDA/CPU
#   - Generate mineru.json config with detected device and models-dir
#   - Launch mineru-api on port 8001

# Clear inherited host proxy — inside container, 127.0.0.1 proxy is unreachable.
# On Ascend host, keep proxy if explicitly set (for model downloads).
if [ -z "${DA_KEEP_HOST_PROXY:-}" ]; then
    export http_proxy="" https_proxy="" HTTP_PROXY="" HTTPS_PROXY="" no_proxy="*"
fi

HOST="${HOST:-0.0.0.0}"
PORT="${PORT:-8001}"
HF_ENDPOINT="${HF_ENDPOINT:-https://hf-mirror.com}"
export HF_ENDPOINT
export PYTHONUNBUFFERED=1

# Source CANN environment if present (required for torch_npu on Ascend).
# This makes torch_npu usable so MinerU's get_device() detects NPU.
ASCEND_ENV_SCRIPT="${ASCEND_ENV_SCRIPT:-/usr/local/Ascend/ascend-toolkit/set_env.sh}"
if [ -z "${ASCEND_HOME_PATH:-}" ] && [ -f "$ASCEND_ENV_SCRIPT" ]; then
    # shellcheck disable=SC1090
    source "$ASCEND_ENV_SCRIPT"
    echo "[mineru] Sourced CANN environment from $ASCEND_ENV_SCRIPT"
fi

# Auto-detect device if MINERU_DEVICE_MODE is unset.
# This inline detection mirrors MinerU's get_device() but is bash-friendly so
# the entrypoint can log the detected device before Python starts.
if [ -z "${MINERU_DEVICE_MODE:-}" ]; then
    if command -v npu-smi >/dev/null 2>&1 && npu-smi info >/dev/null 2>&1; then
        export MINERU_DEVICE_MODE=npu
        echo "[mineru] Auto-detected Ascend NPU (npu-smi available)"
    elif command -v nvidia-smi >/dev/null 2>&1 && nvidia-smi >/dev/null 2>&1; then
        export MINERU_DEVICE_MODE=cuda
        echo "[mineru] Auto-detected NVIDIA CUDA (nvidia-smi available)"
    else
        export MINERU_DEVICE_MODE=cpu
        echo "[mineru] No accelerator detected; using CPU"
    fi
else
    echo "[mineru] Using MINERU_DEVICE_MODE=${MINERU_DEVICE_MODE}"
fi

# GPU selection for CUDA mode — auto-select idle GPU by default.
# Priority: MINERU_GPU_ID > CUDA_VISIBLE_DEVICES (inherited) > auto-detect.
# Auto-detect picks the GPU with the most free VRAM, avoiding hardcoded
# GPU indices and working on any topology (1/2/4/8/N GPUs).
if [ "${MINERU_DEVICE_MODE}" = "cuda" ]; then
    if [ -n "${MINERU_GPU_ID:-}" ]; then
        export CUDA_VISIBLE_DEVICES="$MINERU_GPU_ID"
        echo "[mineru] Using GPU $MINERU_GPU_ID (from MINERU_GPU_ID)"
    elif [ -z "${CUDA_VISIBLE_DEVICES:-}" ]; then
        if command -v nvidia-smi >/dev/null 2>&1; then
            # Query free memory per GPU; pick the one with most free VRAM.
            GPU_QUERY=$(nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits 2>/dev/null || true)
            if [ -n "$GPU_QUERY" ]; then
                BEST_GPU=$(echo "$GPU_QUERY" | awk '{gsub(/\r/,""); if($1+0 > max+0){max=$1+0; idx=NR-1}} END{print idx}')
                BEST_FREE=$(echo "$GPU_QUERY" | awk '{gsub(/\r/,""); if($1+0 > max+0){max=$1+0}} END{print max}')
                if [ -n "$BEST_GPU" ]; then
                    export CUDA_VISIBLE_DEVICES="$BEST_GPU"
                    echo "[mineru] Auto-selected GPU $BEST_GPU (most free memory: ${BEST_FREE}MiB)"
                fi
            fi
        fi
    else
        echo "[mineru] Using CUDA_VISIBLE_DEVICES=$CUDA_VISIBLE_DEVICES (inherited)"
    fi
fi

# Generate mineru.json config if not present.
# MinerU reads ~/mineru.json (or $MINERU_TOOLS_CONFIG_JSON if set).
# We point models-dir to the shared /app/models volume (or local cache).
# Use Python to avoid shell heredoc dollar-sign escaping issues.
MODELS_DIR="${MINERU_MODELS_DIR:-/app/models}"
MINERU_CONFIG_DIR="${MINERU_CONFIG_DIR:-$HOME}"
MINERU_CONFIG_FILE="${MINERU_CONFIG_DIR}/mineru.json"

if [ ! -f "$MINERU_CONFIG_FILE" ]; then
    echo "[mineru] Generating $MINERU_CONFIG_FILE"
    mkdir -p "$MINERU_CONFIG_DIR"
    # #219: MINERU_MODEL_SOURCE env var controls model source (auto/huggingface/modelscope/local)
    MINERU_SOURCE="${MINERU_MODEL_SOURCE:-auto}"
    echo "[mineru] Model source: $MINERU_SOURCE"
    MODELS_DIR="$MODELS_DIR" MINERU_CONFIG_FILE="$MINERU_CONFIG_FILE" MINERU_SOURCE="$MINERU_SOURCE" python3 -c '
import json, os
cfg = {
    "models-dir": {
        "pipeline": os.environ["MODELS_DIR"],
        "vlm": os.environ["MODELS_DIR"],
    },
    "model-source": os.environ.get("MINERU_SOURCE", "auto"),
    "config_version": "1.3.2",
    "latex-delimiter-config": {
        "display": {"left": "$$", "right": "$$"},
        "inline": {"left": "$", "right": "$"},
    },
    "llm-aided-config": {
        "title_aided": {"enable": False},
    },
}
with open(os.environ["MINERU_CONFIG_FILE"], "w", encoding="utf-8") as f:
    json.dump(cfg, f, indent=2, ensure_ascii=False)
'
    echo "[mineru] Config written: models-dir=$MODELS_DIR, model-source=auto"
else
    echo "[mineru] Using existing $MINERU_CONFIG_FILE"
fi

# Print environment summary for debugging.
echo "[mineru] Environment summary:"
echo "  PORT=$PORT"
echo "  HOST=$HOST"
echo "  MINERU_DEVICE_MODE=$MINERU_DEVICE_MODE"
echo "  HF_ENDPOINT=$HF_ENDPOINT"
echo "  MINERU_TOOLS_CONFIG_JSON=${MINERU_TOOLS_CONFIG_JSON:-$MINERU_CONFIG_FILE}"
echo "  MINERU_MODELS_DIR=$MODELS_DIR"

# Per-worker concurrency (MINERU_API_MAX_CONCURRENT_REQUESTS, MinerU default 3). The pipeline backend is
# most stable with one or two tasks per worker; scale out with more workers instead.
if [ -n "${MINERU_WORKER_CONCURRENCY:-}" ]; then
    export MINERU_API_MAX_CONCURRENT_REQUESTS="$MINERU_WORKER_CONCURRENCY"
fi

# Multiple workers behind mineru-router (MinerU >= 3.0). The router exposes the same API as mineru-api
# (/tasks, /tasks/{id}, /tasks/{id}/result, /health), sends each task to the least-loaded worker and
# restarts workers that exit, so clients keep using one address.
#   MINERU_DEVICES       NPU / GPU cards visible in this container: "all" (every visible card) or a list
#                        such as "0,1,2,3" (container-side ids). One worker per card. Unset: one worker.
#   MINERU_CPU_WORKERS   CPU mode only: number of CPU workers (default 1). Each gets (container CPUs) / N threads.
DEVICES="${MINERU_DEVICES:-}"
CPU_WORKERS="${MINERU_CPU_WORKERS:-1}"
case "$CPU_WORKERS" in ''|*[!0-9]*) echo "[mineru] MINERU_CPU_WORKERS must be a positive integer" >&2; exit 1 ;; esac

if [ "$MINERU_DEVICE_MODE" != "cpu" ] && [ -n "$DEVICES" ]; then
    case "$DEVICES" in
        all|auto) LOCAL_GPUS=auto ;;
        *) LOCAL_GPUS="$DEVICES" ;;
    esac
    echo "[mineru] mineru-router with one worker per card (--local-gpus $LOCAL_GPUS)"
    exec mineru-router --host "$HOST" --port "$PORT" --local-gpus "$LOCAL_GPUS"
fi

if [ "$MINERU_DEVICE_MODE" = "cpu" ] && [ "$CPU_WORKERS" -gt 1 ]; then
    # CPUs granted to the container (cgroup quota, e.g. compose `cpus`), else every CPU nproc sees
    CORES="$(nproc 2>/dev/null || echo 1)"
    if [ -r /sys/fs/cgroup/cpu.max ]; then
        read -r QUOTA PERIOD < /sys/fs/cgroup/cpu.max || true
        if [ "${QUOTA:-max}" != "max" ] && [ "${PERIOD:-0}" -gt 0 ] 2>/dev/null; then
            Q=$(( (QUOTA + PERIOD - 1) / PERIOD ))
            [ "$Q" -ge 1 ] && [ "$Q" -lt "$CORES" ] && CORES="$Q"
        fi
    fi
    THREADS=$((CORES / CPU_WORKERS))
    [ "$THREADS" -ge 1 ] || THREADS=1
    UPSTREAMS=""
    i=1
    while [ "$i" -le "$CPU_WORKERS" ]; do
        WORKER_PORT=$((PORT + 100 + i))
        OMP_NUM_THREADS="$THREADS" MKL_NUM_THREADS="$THREADS" OPENBLAS_NUM_THREADS="$THREADS" mineru-api --host 127.0.0.1 --port "$WORKER_PORT" &
        UPSTREAMS="$UPSTREAMS --upstream-url http://127.0.0.1:$WORKER_PORT"
        i=$((i + 1))
    done
    echo "[mineru] mineru-router with $CPU_WORKERS CPU workers ($THREADS threads each)"
    # shellcheck disable=SC2086
    exec mineru-router --host "$HOST" --port "$PORT" --local-gpus none $UPSTREAMS
fi

# Launch mineru-api (FastAPI HTTP server).
# mineru-api is installed as a console script by the `mineru` package.
# It exposes /file_parse, /tasks, /tasks/{id}, /tasks/{id}/result, /health.
exec mineru-api --host "$HOST" --port "$PORT"
