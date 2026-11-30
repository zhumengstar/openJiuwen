#!/bin/bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

# DeepAnalyze MinerU NPU setup script — out-of-the-box on Ascend 910B3.
#
# What this script does:
#   1. Sources CANN environment (set_env.sh) so torch_npu can initialize.
#   2. Installs the `mineru` package (>= 2.0) which provides mineru-api CLI
#      and built-in Ascend NPU device detection.
#   3. Downloads MinerU pipeline models via modelscope (HF mirror redirects
#      to gated huggingface.co which is unreachable without auth).
#   4. Generates ~/mineru.json config with models-dir pointed to the cache.
#   5. (Optional) Launches mineru-api on port 8001 in the background.
#
# Usage:
#   sudo bash setup-mineru-npu.sh           # full setup + launch
#   bash setup-mineru-npu.sh --no-launch    # setup only, don't launch
#   bash setup-mineru-npu.sh --skip-download # skip model download if already done
#
# Environment variables:
#   MINERU_MODELS_DIR  — override models directory (default: <repo>/data/models/mineru-ms-cache)
#   HTTP_PROXY/HTTPS_PROXY — corporate proxy for model downloads
#   REQUESTS_CA_BUNDLE  — corporate proxy CA bundle (for SSL interception)
#   MINERU_PORT         — override port (default 8001)

set -e

LAUNCH=yes
SKIP_DOWNLOAD=no
for arg in "$@"; do
    case "$arg" in
        --no-launch)      LAUNCH=no ;;
        --skip-download)  SKIP_DOWNLOAD=yes ;;
        *) echo "[setup] Unknown arg: $arg"; exit 1 ;;
    esac
done

# Paths — resolve repo root from script location.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
ASCEND_ENV_SCRIPT="${ASCEND_ENV_SCRIPT:-/usr/local/Ascend/ascend-toolkit/set_env.sh}"
# Auto-detect models dir: check common locations before falling back to default
if [ -z "${MINERU_MODELS_DIR:-}" ]; then
  for candidate in \
    "${REPO_ROOT}/data/models/mineru-ms-cache" \
    "$(dirname "$REPO_ROOT")/data/models/mineru-ms-cache" \
    "${DATA_DIR:-/app/data}/models/mineru-ms-cache"; do
    if [ -d "$candidate/OpenDataLab" ] || [ -d "$candidate" ]; then
      MINERU_MODELS_DIR="$candidate"
      break
    fi
  done
  MINERU_MODELS_DIR="${MINERU_MODELS_DIR:-${REPO_ROOT}/data/models/mineru-ms-cache}"
fi
MINERU_PORT="${MINERU_PORT:-8001}"

echo "[setup] MinerU NPU setup starting"
echo "[setup]   REPO_ROOT:        $REPO_ROOT"
echo "[setup]   MINERU_MODELS_DIR: $MINERU_MODELS_DIR"
echo "[setup]   MINERU_PORT:      $MINERU_PORT"
echo "[setup]   LAUNCH:           $LAUNCH"
echo "[setup]   SKIP_DOWNLOAD:    $SKIP_DOWNLOAD"

# Step 1: Source CANN environment.
# Disable set -u temporarily — CANN set_env.sh references PYTHONPATH before
# setting it, which trips unbound-variable errors under `set -u`.
set +u
if [ -f "$ASCEND_ENV_SCRIPT" ]; then
    # shellcheck disable=SC1090
    source "$ASCEND_ENV_SCRIPT"
    echo "[setup] Sourced CANN env from $ASCEND_ENV_SCRIPT"
else
    echo "[setup] WARNING: CANN set_env.sh not found at $ASCEND_ENV_SCRIPT. NPU will not be available."
fi
set -u

# Step 2: Verify torch_npu imports.
if ! python3 -c "import torch_npu; import torch; assert torch.npu.is_available()" 2>/dev/null; then
    echo "[setup] ERROR: torch_npu not available. Cannot proceed with NPU setup."
    exit 1
fi
echo "[setup] torch_npu OK — NPU is available"

# Step 3: Install mineru package (idempotent).
if ! command -v mineru-api >/dev/null 2>&1; then
    echo "[setup] Installing mineru package..."
    HTTPS_PROXY="${HTTPS_PROXY:-}" HTTP_PROXY="${HTTP_PROXY:-}" \
    REQUESTS_CA_BUNDLE="${REQUESTS_CA_BUNDLE:-}" \
        pip install -U mineru
fi
# Pipeline deps that mineru doesn't declare as hard deps (#223 + #241).
# - shapely/six: mineru OCR utils; ftfy: unimernet (formula recognition)
# - pyclipper/paddleocr/paddlepaddle: OCR text detection pipeline
#   (db_postprocess.py imports pyclipper; paddleocr/paddlepaddle provide models)
# - transformers<5: 5.x removed find_pruneable_heads_and_indices (layout model)
MINERU_DEPS="shapely six ftfy pyclipper paddleocr paddlepaddle"
for dep in $MINERU_DEPS; do
    if ! python3 -c "import $dep" 2>/dev/null; then
        echo "[setup] Installing $dep (mineru pipeline dependency)..."
        HTTPS_PROXY="${HTTPS_PROXY:-}" HTTP_PROXY="${HTTP_PROXY:-}" \
        REQUESTS_CA_BUNDLE="${REQUESTS_CA_BUNDLE:-}" \
            pip install "$dep"
    fi
done
# transformers must be <5 (5.x breaks mineru's layout model)
if ! python3 -c "import transformers,sys; sys.exit(0 if int(transformers.__version__.split('.')[0])<5 else 1)" 2>/dev/null; then
    echo "[setup] Installing transformers<5 (5.x breaks mineru layout model)..."
    HTTPS_PROXY="${HTTPS_PROXY:-}" HTTP_PROXY="${HTTP_PROXY:-}" \
    REQUESTS_CA_BUNDLE="${REQUESTS_CA_BUNDLE:-}" \
        pip install 'transformers<5'
fi
echo "[setup] mineru package: $(python3 -c 'from mineru.version import __version__; print(__version__)')"

# Step 4: Download models (if not skipped).
MS_CACHE="$MINERU_MODELS_DIR"
if [ "$SKIP_DOWNLOAD" = "no" ]; then
    if [ ! -d "$MS_CACHE/OpenDataLab/PDF-Extract-Kit-1___0/models/Layout/PP-DocLayoutV2" ] || \
       [ ! -f "$MS_CACHE/OpenDataLab/PDF-Extract-Kit-1___0/models/Layout/PP-DocLayoutV2/model.safetensors" ]; then
        echo "[setup] Downloading MinerU pipeline models from modelscope..."
        echo "[setup]   destination: $MS_CACHE"
        echo "[setup]   This will download ~5GB. Progress is logged below."
        mkdir -p "$MS_CACHE"
        HTTPS_PROXY="${HTTPS_PROXY:-}" HTTP_PROXY="${HTTP_PROXY:-}" \
        REQUESTS_CA_BUNDLE="${REQUESTS_CA_BUNDLE:-}" \
            modelscope download \
                --model OpenDataLab/PDF-Extract-Kit-1.0 \
                --cache_dir "$MS_CACHE" \
                --max-workers 8 \
                --include "models/Layout/PP-DocLayoutV2/*" "models/MFR/unimernet_hf_small_2503/*" "models/OCR/paddleocr_torch/*" "models/TabRec/SlanetPlus/*" "models/TabRec/UnetStructure/*" "models/TabCls/paddle_table_cls/*"
        echo "[setup] Model download complete"
    else
        echo "[setup] Models already present at $MS_CACHE — skipping download"
    fi
else
    echo "[setup] Skipping model download (--skip-download)"
fi

# Step 5: Generate ~/mineru.json config.
MODELS_ROOT="$MS_CACHE/OpenDataLab/PDF-Extract-Kit-1___0"
if [ ! -d "$MODELS_ROOT" ]; then
    echo "[setup] ERROR: Models not found at $MODELS_ROOT. Run without --skip-download."
    exit 1
fi

MINERU_CONFIG_FILE="$HOME/mineru.json"
echo "[setup] Writing $MINERU_CONFIG_FILE (models-dir → $MODELS_ROOT)"
MODELS_ROOT="$MODELS_ROOT" MINERU_CONFIG_FILE="$MINERU_CONFIG_FILE" python3 -c '
import json, os
cfg = {
    "models-dir": {
        "pipeline": os.environ["MODELS_ROOT"],
        "vlm": os.environ["MODELS_ROOT"],
    },
    "model-source": "local",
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

# Step 6: Verify device detection.
echo "[setup] Verifying MinerU device detection..."
DETECTED=$(python3 -c 'from mineru.utils.config_reader import get_device; print(get_device())')
echo "[setup]   get_device() → $DETECTED"
if [ "$DETECTED" != "npu" ]; then
    echo "[setup] WARNING: Device is '$DETECTED', not 'npu'. Set MINERU_DEVICE_MODE=npu to force."
fi

# Step 7: Launch mineru-api (optional).
if [ "$LAUNCH" = "yes" ]; then
    echo "[setup] Launching mineru-api on port $MINERU_PORT..."
    LOG_DIR="${REPO_ROOT}/logs"
    mkdir -p "$LOG_DIR"
    MINERU_DEVICE_MODE="${MINERU_DEVICE_MODE:-npu}" \
        nohup mineru-api --host 0.0.0.0 --port "$MINERU_PORT" \
        > "$LOG_DIR/mineru-api.log" 2>&1 &
    PID=$!
    echo "[setup] mineru-api launched, pid=$PID, log=$LOG_DIR/mineru-api.log"
    echo "[setup] Wait ~30s for model loading, then check http://127.0.0.1:$MINERU_PORT/health"
    sleep 10
    if curl -sf "http://127.0.0.1:$MINERU_PORT/health" >/dev/null 2>&1; then
        echo "[setup] mineru-api is healthy"
    else
        echo "[setup] mineru-api not yet healthy (still loading models) — check log"
    fi
fi

echo "[setup] Done."
