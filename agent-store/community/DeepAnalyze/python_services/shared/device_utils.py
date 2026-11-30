#!/usr/bin/env python3


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.
# 修改记录：2026-10-19 钟河东 修复 CodeCheck 空异常与日志规范问题；2026-10-21 清理 Docling 服务引用。

"""Shared device detection for DeepAnalyze Python services.

Supports NVIDIA CUDA, Ascend NPU (via torch_npu), and CPU.
Used by embedding_server.py, whisper-service, etc.

Import pattern:
    from device_utils import pick_device, get_device_info
    device = pick_device()  # returns "npu", "cuda", or "cpu"
"""

from __future__ import annotations

import importlib
import logging
import os

_log = logging.getLogger("device_utils")


def _try_import_torch_npu() -> bool:
    """Return True if torch_npu is importable and NPU is available."""
    try:
        torch_npu = importlib.import_module("torch_npu")
        import torch
        return bool(torch.npu.is_available())
    except ImportError:
        return False
    except Exception as exc:
        _log.warning("torch_npu import failed: %s", exc)
        return False


def _try_import_torch_cuda() -> bool:
    """Return True if torch is installed with CUDA support and a GPU is available."""
    try:
        import torch
        return bool(torch.cuda.is_available())
    except ImportError:
        return False
    except Exception as exc:
        _log.warning("torch.cuda check failed: %s", exc)
        return False


def pick_device(prefer: str | None = None) -> str:
    """Pick the best available compute device.

    Args:
        prefer: Optional override — "npu", "cuda", "cpu", or None for auto.

    Returns:
        One of "npu", "cuda", "cpu".
    """
    if prefer in ("npu", "cuda", "cpu"):
        _log.info("Using user-preferred device: %s", prefer)
        return prefer

    if _try_import_torch_npu():
        _log.info("Detected Ascend NPU")
        return "npu"

    if _try_import_torch_cuda():
        _log.info("Detected NVIDIA CUDA GPU")
        return "cuda"

    _log.info("No accelerator detected, using CPU")
    return "cpu"


def get_device_info() -> dict:
    """Return detailed device info for logging/health endpoints."""
    info = {"device": "cpu", "npu": {"available": False, "count": 0}, "cuda": {"available": False, "count": 0}}
    try:
        import torch
        if _try_import_torch_npu():
            info["device"] = "npu"
            info["npu"] = {"available": True, "count": int(torch.npu.device_count())}
            try:
                info["npu"]["name"] = torch.npu.get_device_name(0)
            except Exception as exc:
                _log.debug('Unable to get NPU device name: %s', exc)
        if _try_import_torch_cuda():
            if info["device"] == "cpu":
                info["device"] = "cuda"
            info["cuda"] = {"available": True, "count": int(torch.cuda.device_count())}
            try:
                info["cuda"]["name"] = torch.cuda.get_device_name(0)
            except Exception as exc:
                _log.debug('Unable to get CUDA device name: %s', exc)
    except ImportError:
        pass
    return info


def resolve_torch_device(device: str | None = None) -> str:
    """Resolve a device string suitable for torch model.to().

    For NPU, returns "npu:0" (first NPU).
    For CUDA, returns "cuda:0" (first GPU).
    For CPU, returns "cpu".
    """
    picked = pick_device(prefer=device)
    if picked == "npu":
        return "npu:0"
    if picked == "cuda":
        return "cuda:0"
    return "cpu"


if __name__ == "__main__":
    _log.setLevel(logging.INFO)
    if not _log.handlers:
        _log_handler = logging.StreamHandler()
        _log_handler.setFormatter(logging.Formatter("%(message)s"))
        _log.addHandler(_log_handler)
    _log.propagate = False
    info = get_device_info()
    _log.info("Device info: %s", info)
    _log.info("Picked device: %s", pick_device())
    _log.info("Torch device: %s", resolve_torch_device())
