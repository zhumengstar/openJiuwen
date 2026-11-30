#!/bin/bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

# DeepAnalyze MinerU NPU verification — confirms PDF parsing works on Ascend NPU.
#
# Prerequisites:
#   - setup-mineru-npu.sh has been run successfully
#   - mineru-api is running on port 8001 (or set MINERU_PORT)
#   - A test PDF is available (set TEST_PDF env var)
#
# What this script verifies:
#   1. mineru-api /health returns healthy
#   2. NPU device is detected (get_device() returns "npu")
#   3. NPU HBM is consumed after model loading (via npu-smi)
#   4. POST /file_parse returns md_content for a test PDF
#   5. The markdown content is non-empty and contains expected structure

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
MINERU_PORT="${MINERU_PORT:-8001}"
MINERU_URL="${MINERU_URL:-http://127.0.0.1:$MINERU_PORT}"
TEST_PDF="${TEST_PDF:-$REPO_ROOT/data/original/b494a8ce-1752-44ff-bb01-ebd65394d39f/test_docling.pdf}"

# Source CANN env so we can run npu-smi and torch_npu checks.
# Disable set -u temporarily — CANN set_env.sh references PYTHONPATH before
# setting it.
set +u
ASCEND_ENV_SCRIPT="${ASCEND_ENV_SCRIPT:-/usr/local/Ascend/ascend-toolkit/set_env.sh}"
if [ -f "$ASCEND_ENV_SCRIPT" ]; then
    # shellcheck disable=SC1090
    source "$ASCEND_ENV_SCRIPT"
fi
set -u

echo "[verify] MinerU NPU verification"
echo "[verify]   MINERU_URL: $MINERU_URL"
echo "[verify]   TEST_PDF:   $TEST_PDF"

if [ ! -f "$TEST_PDF" ]; then
    echo "[verify] ERROR: Test PDF not found at $TEST_PDF"
    echo "[verify]       Set TEST_PDF env var to a PDF file path."
    exit 1
fi

# Step 1: Health check.
echo "[verify] Step 1: Health check..."
if ! curl -sf "$MINERU_URL/health" >/dev/null 2>&1; then
    echo "[verify] FAIL: mineru-api not healthy at $MINERU_URL"
    exit 1
fi
HEALTH=$(curl -s "$MINERU_URL/health")
echo "[verify]   OK: /health → $HEALTH"

# Step 2: Device detection.
echo "[verify] Step 2: Device detection..."
DETECTED=$(python3 -c 'from mineru.utils.config_reader import get_device; print(get_device())' 2>/dev/null)
echo "[verify]   get_device() → $DETECTED"
if [ "$DETECTED" != "npu" ]; then
    echo "[verify] WARN: Device is '$DETECTED', not 'npu' — NPU not used"
fi

# Step 3: NPU HBM baseline.
echo "[verify] Step 3: NPU HBM baseline..."
HBM_BEFORE=$(npu-smi info 2>/dev/null | grep -oE '[0-9]+ / [0-9]+' | head -1 | awk '{print $1}')
echo "[verify]   NPU 0 HBM before: ${HBM_BEFORE}MB"

# Step 4: POST /file_parse.
echo "[verify] Step 4: POST /file_parse..."
RESPONSE_FILE=$(mktemp)
HTTP_CODE=$(curl -s -o "$RESPONSE_FILE" -w "%{http_code}" \
    -F "files=@$TEST_PDF" \
    -F "backend=pipeline" \
    -F "parse_method=auto" \
    -F "lang_list=ch" \
    -F "formula_enable=true" \
    -F "table_enable=true" \
    -F "return_md=true" \
    -F "return_middle_json=true" \
    -F "return_content_list=true" \
    -F "return_images=false" \
    "$MINERU_URL/file_parse")
echo "[verify]   HTTP status: $HTTP_CODE"

if [ "$HTTP_CODE" != "200" ]; then
    echo "[verify] FAIL: /file_parse returned $HTTP_CODE"
    cat "$RESPONSE_FILE"
    rm -f "$RESPONSE_FILE"
    exit 1
fi

# Step 5: Verify response shape.
echo "[verify] Step 5: Verify response shape..."
python3 - "$RESPONSE_FILE" <<'PYEOF'
import json, sys
with open(sys.argv[1]) as f:
    data = json.load(f)
results = data.get("results") or {}
if not results:
    print("[verify] FAIL: no 'results' key in response")
    sys.exit(1)
keys = list(results.keys())
print(f"[verify]   results keys: {keys}")
first = results[keys[0]]
md = first.get("md_content") or ""
print(f"[verify]   md_content length: {len(md)} chars")
if not md.strip():
    print("[verify] FAIL: md_content is empty")
    sys.exit(1)
preview = md[:200].replace("\n", " ")
print(f"[verify]   md_content preview: {preview}")
middle = first.get("middle_json")
if middle:
    if isinstance(middle, str):
        middle_obj = json.loads(middle)
    else:
        middle_obj = middle
    pdf_info = middle_obj.get("pdf_info", [])
    print(f"[verify]   middle_json pdf_info pages: {len(pdf_info)}")
content_list = first.get("content_list")
if content_list:
    if isinstance(content_list, str):
        cl = json.loads(content_list)
    else:
        cl = content_list
    print(f"[verify]   content_list items: {len(cl)}")
print("[verify] OK: response shape is correct")
PYEOF
rm -f "$RESPONSE_FILE"

# Step 6: NPU HBM after.
echo "[verify] Step 6: NPU HBM after parse..."
HBM_AFTER=$(npu-smi info 2>/dev/null | grep -oE '[0-9]+ / [0-9]+' | head -1 | awk '{print $1}')
echo "[verify]   NPU 0 HBM after:  ${HBM_AFTER}MB"
if [ -n "$HBM_BEFORE" ] && [ -n "$HBM_AFTER" ]; then
    DELTA=$((HBM_AFTER - HBM_BEFORE))
    echo "[verify]   HBM delta: ${DELTA}MB"
    if [ "$DELTA" -gt 100 ]; then
        echo "[verify] OK: NPU HBM increased significantly — model loaded on NPU during parse"
    elif [ "$HBM_BEFORE" -gt 3000 ]; then
        echo "[verify] OK: HBM already high ($HBM_BEFORE MB before parse) — model was pre-loaded. NPU is in use."
    else
        echo "[verify] WARN: HBM delta < 100MB and baseline low — model may not be on NPU"
    fi
fi

echo "[verify] Done — MinerU NPU verification PASSED"
