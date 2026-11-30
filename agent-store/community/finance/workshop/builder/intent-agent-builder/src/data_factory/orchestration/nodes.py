"""openjiuwen WorkflowComponent wrappers around Data Factory stages.

Nodes never choose the next stage — graph edges / conditional routers do.
"""

from __future__ import annotations

import asyncio
from typing import Any

from openjiuwen.core.workflow.components.component import WorkflowComponent

from data_factory.orchestration.runtime import get_runtime
from data_factory.stages import STAGES


def _inject_for_stage(ctx: Any, config_key: str | None) -> dict[str, Any]:
    injected: dict[str, Any] = {}
    if config_key:
        injected[config_key] = ctx.config.get(config_key) or {}
    if config_key in {"synthesis", "inspection", "dedupe", "split"}:
        env = (ctx.config or {}).get("environment")
        if env is not None:
            injected.setdefault("environment", env)
    if config_key in {"dedupe", "split"}:
        injected["similarity"] = ctx.config.get("similarity") or {}
    return injected


def collect_business_issues(stage_name: str, stage_result: dict[str, Any]) -> tuple[list[dict[str, Any]], bool]:
    """Return (issues, stop_downstream)."""
    issues: list[dict[str, Any]] = []
    stop = False
    if stage_name == "synthesis" and stage_result.get("shortfall"):
        issues.append(
            {
                "kind": "synthesis_shortfall",
                "synthesis": {
                    "per_intent_stats": stage_result.get("per_intent_stats"),
                    "path": stage_result.get("path"),
                },
            }
        )
    if stage_name == "inspection" and stage_result.get("empty_qualified"):
        issues.append(
            {
                "kind": "inspection_empty_qualified",
                "inspection": {
                    "qualified_count": stage_result.get("qualified_count"),
                    "failed_count": stage_result.get("failed_count"),
                    "summary": stage_result.get("summary"),
                    "report_path": stage_result.get("report_path"),
                },
            }
        )
        stop = True
    if stage_name == "split" and stage_result.get("infeasible"):
        issues.append(
            {
                "kind": "split_ratio_infeasible",
                "split": {
                    "reason": stage_result.get("reason"),
                    "targets": stage_result.get("targets"),
                    "report_path": stage_result.get("report_path"),
                    "main_path": stage_result.get("main_path"),
                },
            }
        )
    return issues, stop


class StageNode(WorkflowComponent):
    """Run one Data Factory stage; graph decides successors."""

    def __init__(self, *, task_id: str, stage_name: str, config_key: str | None) -> None:
        super().__init__()
        self.task_id = task_id
        self.stage_name = stage_name
        self.config_key = config_key

    async def invoke(self, inputs: Any, session: Any, context: Any) -> dict[str, Any]:
        del inputs, session, context
        rt = get_runtime(self.task_id)
        ctx = rt.ctx
        if ctx.cancel_requested or rt.cancelled:
            rt.cancelled = True
            return {"stage": self.stage_name, "cancelled": True, "stop": True}

        stage = STAGES[self.stage_name]
        injected = _inject_for_stage(ctx, self.config_key)

        def _run() -> dict[str, Any]:
            return stage.run(ctx, injected) or {}

        try:
            stage_result = await asyncio.to_thread(_run)
        except Exception as exc:  # noqa: BLE001
            rt.error = exc
            raise RuntimeError(f"stage {self.stage_name} failed: {exc}") from exc

        if ctx.cancel_requested:
            rt.cancelled = True
            return {"stage": self.stage_name, "cancelled": True, "stop": True}

        new_issues, stop = collect_business_issues(self.stage_name, stage_result)
        rt.issues.extend(new_issues)
        if stop:
            rt.stop_downstream = True
        return {
            "stage": self.stage_name,
            "result": stage_result,
            "stop": stop,
            "iteration": rt.iteration,
            "max_iterations": rt.max_iterations,
        }
