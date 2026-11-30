"""TEST-001: context + artifacts."""

from __future__ import annotations

from pathlib import Path

from data_factory.artifacts import create_task_workspace, register_artifact
from data_factory.context import TaskStore


def test_create_context_and_workspace(tmp_path: Path) -> None:
    store = TaskStore()
    ctx = store.create(
        run_mode="data_inspection",
        work_dir=str(tmp_path),
        config={},
        inputs={},
        intent_catalog_ref=None,
    )
    assert ctx.similarity_result is None
    task_dir = create_task_workspace(tmp_path, ctx.task_id)
    ctx.work_dir = str(task_dir)
    assert task_dir.is_dir()
    assert (task_dir / "artifacts").is_dir()
    register_artifact(ctx.artifacts, "demo", task_dir / "artifacts" / "demo.txt")
    assert "demo" in ctx.artifacts
