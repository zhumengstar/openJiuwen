"""由真实 openJiuwen WorkflowAgent 调度每一轮业务节点。"""

from __future__ import annotations

import asyncio
import re
import time
from uuid import uuid4


class WorkflowFailure(ValueError):
    def __init__(self, state):
        super().__init__(state["_error"])
        self.receipt = state.get("_failure_receipt")
        self.nodes = state.get("nodes", [])
        self.timings = state.get("timings", [])


def run_dialogue_workflow(handlers: list[tuple[str, object]], initial: dict) -> dict:
    """只在显式 v2 调用时加载 SDK，旧入口不受额外依赖影响。"""
    from openjiuwen.core.application.workflow_agent import WorkflowAgent
    from openjiuwen.core.single_agent.legacy import WorkflowAgentConfig
    from openjiuwen.core.workflow import End, Start, Workflow, WorkflowCard
    from openjiuwen.core.workflow.components.component import WorkflowComponent
    from openjiuwen.core.runner.runner import Runner

    class Stage(WorkflowComponent):
        def __init__(self, name, handler):
            self.name, self.handler = name, handler

        async def invoke(self, inputs, session, context):
            state = dict(inputs["state"])
            started = time.perf_counter()
            if state.get("_error"):
                result = state
            else:
                try:
                    result = self.handler(state)
                except Exception as exc:
                    code = str(exc)
                    if not re.fullmatch(
                        r"(?:model|business|identity|autonomous|dialogue)-[a-z-]+", code
                    ):
                        code = "workflow-stage-failed"
                    result = {
                        **state,
                        "_error": code,
                        "_failure_receipt": getattr(exc, "receipt", None),
                    }
            # 节点回执仅由执行器追加，策略不能伪造步骤。
            result["nodes"] = [*state.get("nodes", []), self.name]
            result["timings"] = [
                *state.get("timings", []),
                {
                    "node": self.name,
                    "status": "skipped"
                    if state.get("_error")
                    else "failed"
                    if result.get("_error")
                    else "complete",
                    "elapsed_ms": round((time.perf_counter() - started) * 1000, 2),
                },
            ]
            return {"state": result}

    async def execute():
        # SDK 图节点在构造时创建 asyncio.Future，必须在本轮运行循环内装配。
        identifier = uuid4().hex
        card = WorkflowCard(
            id="dialogue_" + identifier,
            name="dialogue_turn",
            version="1.0.0",
            input_params={
                "type": "object",
                "properties": {"state": {"type": "object"}},
                "required": ["state"],
            },
        )
        workflow = Workflow(card=card)
        workflow.set_start_comp("start", Start(), inputs_schema={"state": "${state}"})
        previous = "start"
        for name, handler in handlers:
            workflow.add_workflow_comp(
                name,
                Stage(name, handler),
                inputs_schema={"state": "${" + previous + ".state}"},
            )
            workflow.add_connection(previous, name)
            previous = name
        workflow.set_end_comp(
            "end", End(), inputs_schema={"state": "${" + previous + ".state}"}
        )
        workflow.add_connection(previous, "end")
        agent = WorkflowAgent(
            WorkflowAgentConfig(id="dialogue_agent_" + identifier, version="1.0.0")
        )
        agent.add_workflows([workflow])
        try:
            result = await Runner.run_agent(agent, {"state": initial})
            output = result.get("output")
            if output is None or getattr(output.state, "value", None) != "COMPLETED":
                raise RuntimeError("dialogue-workflow-not-completed")
            final_state = output.result["output"]["state"]
            if final_state.get("_error"):
                raise WorkflowFailure(final_state)
            return final_state
        finally:
            agent.remove_workflows([(card.id, card.version)])

    return asyncio.run(execute())
