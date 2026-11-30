"""Stage registry and mode schedules."""

from __future__ import annotations

from pathlib import Path  # noqa: F401
from typing import Any, Protocol

from data_factory.context import TaskContext
from data_factory.dedupe import DedupeStage
from data_factory.inspection.stage import InspectionStage
from data_factory.split import SplitStage
from data_factory.synthesis.stage import SynthesisStage


class Stage(Protocol):
    name: str

    def run(self, ctx: TaskContext, injected_config: dict[str, Any]) -> dict[str, Any]:
        ...


class ProbeStage:
    """Records invocation + injected config keys; does not run real algorithms."""

    def __init__(self, name: str) -> None:
        self.name = name

    def run(self, ctx: TaskContext, injected_config: dict[str, Any]) -> dict[str, Any]:
        if ctx.cancel_requested:
            return {"cancelled": True}
        ctx.probe_log.append(
            {
                "stage": self.name,
                "injected_keys": sorted(injected_config.keys()),
            }
        )
        out_name = f"{self.name}_stub"
        from data_factory.artifacts import stage_output_dir

        path = stage_output_dir(ctx.work_dir) / f"{out_name}.txt"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(f"stub:{self.name}\n", encoding="utf-8")
        ctx.artifacts[out_name] = str(path)
        return {"artifact": out_name, "path": str(path)}


STAGES: dict[str, Stage] = {
    "synthesis": SynthesisStage(),
    "inspection": InspectionStage(),
    "dedupe": DedupeStage(),
    # similarity is in-process shared capability (dedupe/split); not a scheduled stage
    "split": SplitStage(),
}

# dedupe owns similarity call; do not schedule a separate similarity stage in pipeline/dedupe modes
MODE_SCHEDULE: dict[str, list[tuple[str, str | None]]] = {
    "full_pipeline": [
        ("synthesis", "synthesis"),
        ("inspection", "inspection"),
        ("dedupe", "dedupe"),
        ("split", "split"),
    ],
    "data_synthesis": [("synthesis", "synthesis")],
    "data_inspection": [("inspection", "inspection")],
    "sample_dedupe": [("dedupe", "dedupe")],
    "dataset_split": [("split", "split")],
}
