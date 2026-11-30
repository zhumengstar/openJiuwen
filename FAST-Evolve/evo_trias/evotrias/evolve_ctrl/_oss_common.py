# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Shared utilities for optional open-source evolution adapters."""

from __future__ import annotations

import importlib
import math
import os
import sys
from pathlib import Path
from typing import Any

from evotrias.utils.io import read_jsonl


def coerce_finite_float(value: Any) -> float | None:
    """Convert numeric values to finite floats, rejecting bool/NaN/Inf."""
    if isinstance(value, bool) or value is None:
        return None
    try:
        num = float(value)
    except (TypeError, ValueError):
        return None
    if math.isnan(num) or math.isinf(num):
        return None
    return num


def resolve_repo_candidates(
    *,
    repo_path: str = "",
    env_var: str = "",
    sibling_dir: str = "",
) -> list[Path]:
    """Return candidate local checkout roots for optional OSS packages."""
    candidates: list[Path] = []
    env_val = os.getenv(env_var, "").strip() if env_var else ""
    for raw in (repo_path.strip(), env_val):
        if raw:
            candidates.append(Path(raw).expanduser().resolve())
    if sibling_dir:
        repo_root = Path(__file__).resolve().parents[4]
        candidates.extend([repo_root / sibling_dir, repo_root.parent / sibling_dir])
    return candidates


def import_oss_module(
    module_name: str,
    *,
    repo_path: str = "",
    env_var: str = "",
    sibling_dir: str = "",
    marker_relpath: str = "",
    install_hint: str = "",
) -> Any:
    """Import an optional OSS Python module with configured local checkout fallback."""
    try:
        return importlib.import_module(module_name)
    except ImportError as first_error:
        for candidate in resolve_repo_candidates(
            repo_path=repo_path,
            env_var=env_var,
            sibling_dir=sibling_dir,
        ):
            search_root = candidate / "src" if (candidate / "src").is_dir() else candidate
            marker = candidate / marker_relpath if marker_relpath else search_root
            if not marker.exists():
                continue
            path_str = str(search_root)
            if path_str not in sys.path:
                sys.path.insert(0, path_str)
            try:
                return importlib.import_module(module_name)
            except ImportError:
                continue
        hint = install_hint or f"install optional package providing {module_name!r}"
        raise RuntimeError(f"Optional dependency {module_name!r} is unavailable; {hint}.") from first_error


def select_recent_entries(
    path: Path,
    *,
    parent_id: str | None,
    limit: int = 3,
) -> list[dict[str, Any]]:
    """Return recent JSONL entries matching ``parent_id`` when available."""
    entries = read_jsonl(path)
    if not entries:
        return []
    relevant = [
        item
        for item in entries
        if parent_id and (item.get("parent_id") == parent_id or item.get("task_id") == parent_id)
    ]
    return (relevant or entries)[-max(1, limit) :]
