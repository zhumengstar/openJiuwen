from __future__ import annotations

from pathlib import Path

import pytest
from finance_builder_base.core import TaskStatus
from finance_builder_base.data_factory import GenerationMode, GenerationSpec, ProcessingStatus
from finance_builder_base.runtime import UnsafeWorkspacePath

from data_factory.base_adapter import (
    IntentStageUnit,
    resolve_intent_workspace_input,
    to_builder_task,
    to_generation_spec,
)
from data_factory.context import TaskContext
from data_factory.context.runtime_workspace import (
    TRUSTED_SOURCE_ORCHESTRATOR,
    finance_builder_workspace_context,
    receive_builder_context,
)


def _context() -> TaskContext:
    return TaskContext(
        task_id="intent-task",
        run_mode="data_synthesis",
        work_dir="testsets/intent-task",
        config={"synthesis": {"sample_count": 3}},
        artifacts={"dataset": "testsets/intent-task/dataset.csv"},
    )


def test_legacy_task_projects_to_builder_core_without_changing_entrypoint() -> None:
    task = to_builder_task(_context(), session_id="S1")
    assert task.status is TaskStatus.RUNNING
    assert task.workspace.default_subdirectory == "testsets"
    assert task.manifests[0].artifacts[0].resource.locator == "dataset.csv"


@pytest.mark.parametrize(
    ("task_result", "expected"),
    [
        ("success", TaskStatus.COMPLETED),
        ("completed_with_issues", TaskStatus.COMPLETED),
        ("failed", TaskStatus.FAILED),
        ("cancelled", TaskStatus.CANCELLED),
    ],
)
def test_legacy_terminal_result_maps_to_public_status(
    task_result: str,
    expected: TaskStatus,
) -> None:
    ctx = _context()
    ctx.task_status = "completed"
    ctx.task_result = task_result

    assert to_builder_task(ctx, session_id="S1").status is expected


def test_builder_projection_rejects_absolute_artifact_outside_workspace(tmp_path: Path) -> None:
    workspace = tmp_path / "task"
    workspace.mkdir()
    ctx = _context()
    ctx.work_dir = str(workspace)
    ctx.artifacts = {"dataset": str(tmp_path / "outside.csv")}

    with pytest.raises(ValueError, match="inside the task workspace"):
        to_builder_task(ctx, session_id="S1")


def test_legacy_synthesis_maps_to_public_generation_spec() -> None:
    spec = to_generation_spec(_context())
    assert spec.mode is GenerationMode.DIRECT
    assert spec.sample_count == 3


def test_existing_stage_can_be_composed_as_public_unit() -> None:
    class Stage:
        @staticmethod
        def run(ctx, injected):
            return {"task_id": ctx.task_id, "received": injected}

    result = IntentStageUnit("synthesis", Stage(), _context()).process(
        {"seed": 1},
        GenerationSpec(task_id="intent-task", mode="direct", sample_count=1),
    )
    assert result.status is ProcessingStatus.COMPLETED
    assert result.output == {"task_id": "intent-task", "received": {"seed": 1}}


def test_workspace_input_uses_base_security(tmp_path: Path) -> None:
    (tmp_path / "testsets").mkdir()
    data = tmp_path / "testsets" / "input.csv"
    data.write_text("query,intent\nhello,greeting\n", encoding="utf-8")
    assert resolve_intent_workspace_input(tmp_path, "testsets/input.csv") == data
    with pytest.raises(UnsafeWorkspacePath):
        resolve_intent_workspace_input(tmp_path, "../outside.csv")


def test_required_base_workspace_contract_and_trusted_root_are_repeatable(
    tmp_path: Path,
) -> None:
    workspace = tmp_path / "workspace"
    workspace.mkdir()

    public = finance_builder_workspace_context("S1")
    first = receive_builder_context(
        session_id="S1",
        workspace_root=str(workspace),
        source=TRUSTED_SOURCE_ORCHESTRATOR,
    )
    second = receive_builder_context(
        session_id="S1",
        workspace_root=str(workspace),
        source=TRUSTED_SOURCE_ORCHESTRATOR,
    )

    assert public.session_id == "S1"
    assert public.workspace.locator == "."
    assert first == second
    assert first.workspace_root_path() == workspace.resolve()
