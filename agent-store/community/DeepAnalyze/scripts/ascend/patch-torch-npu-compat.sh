#!/usr/bin/env bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

# patch-torch-npu-compat.sh — Apply torch_npu + NumPy 2.0 compatibility patches
# for CANN 8.2.RC1 on Ascend 910B3.
#
# Background: Issue #112 — on a fresh CANN 8.2.RC1 install, torch_npu 2.10.0.post2
# and NumPy 2.0+ have three known issues that prevent DA + HUB from running on NPU
# out-of-the-box:
#
#   1. torch_npu/npu/utils.py:get_cann_version() calls torch_npu._C._get_cann_version
#      which can raise UnicodeDecodeError when the CANN version string contains
#      non-UTF-8 bytes (zh_CN locale with GBK-encoded paths). This aborts
#      `import torch_npu` entirely, so NPU is never detected.
#
#   2. NumPy 2.0 removed np.float_, np.int_, np.complex_, np.unicode_ aliases.
#      Several CANN-bundled .so files and older tensor code still reference them
#      at import time, raising AttributeError.
#
#   3. torch_npu imports decorator at runtime but the CANN installer does not
#      pip-install it; on a minimal Python 3.10 image the import fails.
#
# This script automates the three fixes. It is idempotent — safe to re-run.
# Run once after installing CANN + torch_npu, before starting DA backend or
# mineru-api on NPU.
#
# Usage:
#   bash scripts/ascend/patch-torch-npu-compat.sh
#
# Requires: bash, python3, pip, awk, grep. Sources ascend_env.sh if present
# so ASCEND_OPP_PATH is set (needed for `import torch_npu` probes).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

# Source CANN env so torch_npu can be imported for probing. Use set +u around
# the source because CANN's set_env.sh references PYTHONPATH before assigning it.
# Prefer the repo's ascend_env.sh (PR #111); fall back to the CANN default path
# so this script works even before ascend_env.sh is merged.
CANN_SET_ENV="/usr/local/Ascend/ascend-toolkit/set_env.sh"
SOURCED=""
if [ -f "$REPO_ROOT/ascend_env.sh" ]; then
    set +u
    # shellcheck disable=SC1091
    source "$REPO_ROOT/ascend_env.sh" >/dev/null 2>&1 && SOURCED="ascend_env.sh"
    set -u
fi
if [ -z "$SOURCED" ] && [ -f "$CANN_SET_ENV" ]; then
    set +u
    # shellcheck disable=SC1091
    source "$CANN_SET_ENV" >/dev/null 2>&1 && SOURCED="set_env.sh"
    set -u
fi
if [ -z "$SOURCED" ]; then
    echo "[WARN] Could not source CANN env (tried ascend_env.sh and $CANN_SET_ENV)."
    echo "       torch_npu probe will likely fail. Source CANN set_env.sh manually and re-run."
fi

PY="${PYTHON:-python3}"

echo "[1/3] Patching torch_npu/npu/utils.py — UnicodeDecodeError in get_cann_version"

TORCH_NPU_DIR="$($PY -c 'import torch_npu, os; print(os.path.dirname(torch_npu.__file__))' 2>/dev/null || echo "")"
if [ -z "$TORCH_NPU_DIR" ]; then
    echo "[1/3] WARN: torch_npu not importable (CANN env missing). Skipping utils.py patch."
    echo "       Re-run this script after sourcing ascend_env.sh manually."
else
    UTILS_PY="$TORCH_NPU_DIR/npu/utils.py"
    if [ ! -f "$UTILS_PY" ]; then
        echo "[1/3] WARN: $UTILS_PY not found. Skipping."
    else
        if grep -q "except UnicodeDecodeError" "$UTILS_PY"; then
            echo "[1/3] OK: UnicodeDecodeError guard already present. No change."
        else
            # Insert a try/except around the _get_cann_version call. Use awk to
            # match the function body line and rewrite it inline. Idempotent
            # because we check for the guard first.
            awk '
                /^def get_cann_version/ { in_func = 1 }
                in_func && /^    return torch_npu._C._get_cann_version\(module\)/ {
                    print "    try:"
                    print "        return torch_npu._C._get_cann_version(module)"
                    print "    except UnicodeDecodeError:"
                    print "        # Patched by patch-torch-npu-compat.sh — CANN 8.2.RC1"
                    print "        # version string can contain non-UTF-8 bytes under"
                    print "        # zh_CN locales. Fall back to a safe literal so import"
                    print "        # does not abort. See Issue #112."
                    print "        return \"8.2.RC1\""
                    in_func = 0
                    next
                }
                { print }
            ' "$UTILS_PY" > "$UTILS_PY.new"
            mv "$UTILS_PY.new" "$UTILS_PY"
            echo "[1/3] OK: patched get_cann_version with UnicodeDecodeError guard."
        fi
    fi
fi

echo "[2/3] Installing NumPy 2.0 shim into sitecustomize.py"

# Find the sitecustomize.py that is actually loaded by python3 — usually the
# one in the stdlib lib dir. Fall back to writing one into the first site-packages
# if no sitecustomize.py exists.
SITECUSTOMIZE="$($PY -c 'import sitecustomize, os; print(os.path.abspath(sitecustomize.__file__))' 2>/dev/null || echo "")"

if [ -z "$SITECUSTOMIZE" ]; then
    # No existing sitecustomize.py — create one in the first site-packages dir.
    SP_DIR="$($PY -c 'import site, os; print(site.getsitepackages()[0])' 2>/dev/null || echo "")"
    if [ -z "$SP_DIR" ]; then
        echo "[2/3] WARN: cannot locate site-packages. Skipping shim install."
    else
        SITECUSTOMIZE="$SP_DIR/sitecustomize.py"
        echo "# Created by patch-torch-npu-compat.sh — NumPy 2.0 compat shim" > "$SITECUSTOMIZE"
    fi
fi

if [ -n "$SITECUSTOMIZE" ] && [ -f "$SITECUSTOMIZE" ]; then
    if grep -q "np.float_ = _np.float64" "$SITECUSTOMIZE" 2>/dev/null || grep -q "_np.float_ = _np.float64" "$SITECUSTOMIZE" 2>/dev/null; then
        echo "[2/3] OK: NumPy 2.0 shim already present in $SITECUSTOMIZE. No change."
    else
        {
            echo ""
            echo "# NumPy 2.0 compat shim for CANN 8.2.RC1 (torch_npu) — added by patch-torch-npu-compat.sh"
            echo "try:"
            echo "    import numpy as _np"
            echo "    if not hasattr(_np, \"float_\"):"
            echo "        _np.float_ = _np.float64"
            echo "    if not hasattr(_np, \"int_\"):"
            echo "        _np.int_ = _np.int64"
            echo "    if not hasattr(_np, \"complex_\"):"
            echo "        _np.complex_ = _np.complex128"
            echo "    if not hasattr(_np, \"unicode_\"):"
            echo "        _np.unicode_ = _np.str_"
            echo "except Exception:"
            echo "    pass"
        } >> "$SITECUSTOMIZE"
        echo "[2/3] OK: appended NumPy 2.0 shim to $SITECUSTOMIZE"
    fi
fi

echo "[3/3] Installing decorator module (required by torch_npu at runtime)"

if $PY -c "import decorator" 2>/dev/null; then
    echo "[3/3] OK: decorator already importable. No change."
else
    if pip install --quiet decorator 2>/dev/null; then
        echo "[3/3] OK: decorator installed."
    else
        echo "[3/3] WARN: pip install decorator failed. Install manually: pip install decorator"
    fi
fi

echo ""
echo "Done. Verify with:"
echo "  source ascend_env.sh && python3 -c 'import torch_npu; print(torch_npu.__version__)'"
echo "  python3 -c 'import numpy as np; print(np.float_, np.int_)'"
