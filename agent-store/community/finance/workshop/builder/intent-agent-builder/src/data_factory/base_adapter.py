"""Compatibility adapters from Intent DataFactory 0.1.0 to Builder Base."""

from __future__ import annotations

from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ResourceKind, ResourceRef
from finance_builder_base.core import (
    Artifact,
    ArtifactManifest,
    BuilderTask,
    TaskStatus,
    WorkspaceContext,
)
from finance_builder_base.data_factory import GenerationMode, GenerationSpec, ProcessingResult
from finance_builder_base.runtime import resolve_workspace_path

from data_factory.context import TaskContext


def _artifact_locator(ctx: TaskContext, artifact_path: str) -> str:
    workspace = Path(ctx.work_dir)
    artifact = Path(artifact_path)
    try:
        relative = artifact.relative_to(workspace)
    except ValueError:
        if artifact.is_absolute():
            raise ValueError("artifact must stay inside the task workspace") from None
        relative = artifact
    return relative.as_posix()


def to_builder_task(ctx: TaskContext, *, session_id: str) -> BuilderTask:
    """Project a legacy TaskContext into the domain-neutral Builder Core model."""

    artifacts = tuple(
        Artifact(
            artifact_id=name,
            role=name,
            resource=ResourceRef(
                kind=ResourceKind.WORKSPACE_PATH,
                locator=_artifact_locator(ctx, path),
            ),
        )
        for name, path in sorted(ctx.artifacts.items())
    )
    manifests = (ArtifactManifest(manifest_id=f"{ctx.task_id}-artifacts", artifacts=artifacts),) if artifacts else ()
    if ctx.task_status == "completed" and ctx.task_result == "failed":
        status = TaskStatus.FAILED
    elif ctx.task_status == "completed" and ctx.task_result == "cancelled":
        status = TaskStatus.CANCELLED
    else:
        status = {
            "running": TaskStatus.RUNNING,
            "completed": TaskStatus.COMPLETED,
            "failed": TaskStatus.FAILED,
            "cancelled": TaskStatus.CANCELLED,
        }.get(ctx.task_status, TaskStatus.CREATED)
    return BuilderTask(
        task_id=ctx.task_id,
        status=status,
        workspace=WorkspaceContext(
            session_id=session_id,
            workspace=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="."),
            default_subdirectory="testsets",
        ),
        manifests=manifests,
    )


def to_generation_spec(ctx: TaskContext) -> GenerationSpec:
    """Map an existing run mode to the closest public generation strategy."""

    mode = (
        GenerationMode.BACKGROUND_FIRST
        if (ctx.config.get("synthesis") or {}).get("background_generation")
        else GenerationMode.DIRECT
    )
    count = int((ctx.config.get("synthesis") or {}).get("sample_count") or 1)
    return GenerationSpec(task_id=ctx.task_id, mode=mode, sample_count=count)


class IntentStageUnit:
    """Expose an existing Intent stage as a composable Base processing unit."""

    def __init__(self, name: str, stage: Any, ctx: TaskContext) -> None:
        self.name = name
        self._stage = stage
        self._ctx = ctx

    def process(self, value: Any, spec: GenerationSpec) -> ProcessingResult[Any]:
        injected = value if isinstance(value, dict) else {}
        return ProcessingResult.completed(self._stage.run(self._ctx, injected))


def resolve_intent_workspace_input(workspace_root: Path, relative_path: str, *, required_type: str = "file") -> Path:
    """Resolve a 0.1.1 workspace-relative Intent input through Base security."""

    return resolve_workspace_path(
        workspace_root,
        relative_path,
        required_type=required_type,
    )
