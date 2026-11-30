"""Build openjiuwen Workflow graphs for Data Factory run modes (V0: DAG only).

V0: fixed edges + empty-qualified short-circuit after inspection.
Post-V0: may add conditional edge inspection → synthesis using the same StageNode
instances and WorkflowRuntime.iteration / max_iterations fields.
"""

from __future__ import annotations

from typing import Any

from data_factory.core_bridge import require_openjiuwen
from data_factory.orchestration.runtime import get_runtime
from data_factory.stages import MODE_SCHEDULE


def build_workflow_for_mode(*, run_mode: str, task_id: str) -> Any:
    """Construct a mode-specific Workflow. Stages never encode next hops."""
    require_openjiuwen()
    from openjiuwen.core.workflow import End, Start, Workflow, WorkflowCard

    from data_factory.orchestration.nodes import StageNode

    schedule = MODE_SCHEDULE.get(run_mode) or []
    if not schedule:
        raise ValueError(f"unsupported run_mode for workflow: {run_mode}")

    wf = Workflow(
        WorkflowCard(
            id=f"data-factory-{run_mode}",
            name=f"data-factory:{run_mode}",
            description=(
                "Data Factory Agent stage orchestration via openjiuwen Workflow. "
                "V0 is a DAG; future versions may add synth↔inspect loops."
            ),
        )
    )
    wf.set_start_comp("start", Start())
    wf.set_end_comp("end", End())

    if len(schedule) == 1:
        stage_name, config_key = schedule[0]
        node_id = stage_name
        wf.add_workflow_comp(
            node_id,
            StageNode(task_id=task_id, stage_name=stage_name, config_key=config_key),
        )
        wf.add_connection("start", node_id)
        wf.add_connection(node_id, "end")
        return wf

    for stage_name, config_key in schedule:
        wf.add_workflow_comp(
            stage_name,
            StageNode(task_id=task_id, stage_name=stage_name, config_key=config_key),
        )

    wf.add_connection("start", "synthesis")
    wf.add_connection("synthesis", "inspection")

    def after_inspection():
        """V0: stop on empty qualified. Extension point for future loops."""
        rt = get_runtime(task_id)
        # Post-V0 example (not enabled):
        # if should_retry_synth(rt) and rt.iteration < rt.max_iterations:
        #     rt.iteration += 1
        #     return "synthesis"
        if rt.stop_downstream or rt.cancelled:
            return "end"
        return "dedupe"

    wf.add_conditional_connection("inspection", after_inspection)
    wf.add_connection("dedupe", "split")
    wf.add_connection("split", "end")
    return wf
