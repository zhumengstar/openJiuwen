"""Workspace / artifact path helpers."""

from __future__ import annotations

from pathlib import Path


def create_task_workspace(base_work_dir: str | Path, task_id: str) -> Path:
    """Create `<work_dir>/<task_id>/` and return it."""
    root = Path(base_work_dir).expanduser().resolve()
    root.mkdir(parents=True, exist_ok=True)
    task_dir = root / task_id
    task_dir.mkdir(parents=True, exist_ok=True)
    (task_dir / "artifacts").mkdir(exist_ok=True)
    (task_dir / "testsets").mkdir(exist_ok=True)
    return task_dir


def stage_output_dir(work_dir: str | Path) -> Path:
    """L1 §5.5: stage products (datasets + reports) go to ``testsets/``."""
    d = Path(work_dir) / "testsets"
    d.mkdir(parents=True, exist_ok=True)
    return d


def register_artifact(artifacts: dict[str, str], name: str, path: str | Path) -> None:
    artifacts[name] = str(Path(path))
