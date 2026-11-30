# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Where local observability data lives.

Run facts stay next to the workspace they describe; process-level data (the
global configuration and metric snapshots) lives under the runtime root.
"""

from __future__ import annotations

from pathlib import Path

from workspace.workspaces import get_runtime_root, get_workspace_paths, list_workspaces


def observability_root() -> Path:
    return get_runtime_root() / "runtime" / "observability"


def config_path() -> Path:
    return observability_root() / "config.json"


def system_dir() -> Path:
    """Process-level metric snapshots, counted toward the storage limit."""
    return observability_root() / "_system"


def workspace_log_dir(workspace_id: str) -> Path:
    return get_workspace_paths(workspace_id).runtime_dir / "observability"


def log_dir_workspace_exists(log_dir: Path) -> bool:
    """Whether the workspace owning a fact directory still exists (not mid-deletion).

    A directory outside the workspace layout has no owner to check and counts as existing.
    """
    try:
        paths = get_workspace_paths(Path(log_dir).parent.parent.name)
        if Path(log_dir) != paths.runtime_dir / "observability":
            return True
        return paths.metadata_path.exists()
    except (KeyError, ValueError, OSError):
        return True


def all_workspace_log_dirs() -> dict[str, Path]:
    """Return ``{workspace_id: log_dir}`` for every existing workspace."""
    log_dirs = {}
    for workspace in list_workspaces():
        workspace_id = str(workspace.get("id") or "")
        if not workspace_id:
            continue
        try:
            log_dirs[workspace_id] = workspace_log_dir(workspace_id)
        except (KeyError, ValueError):
            continue
    return log_dirs
