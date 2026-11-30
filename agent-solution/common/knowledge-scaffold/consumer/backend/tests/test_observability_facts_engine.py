# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Fact projection driven by the real engine's event order.

Hand-written event sequences encode assumptions about when the engine emits
each event. This test runs the Jiuwen loop engine with fake model callbacks
and two tool calls in one iteration, so the recorder sees the order the
engine really produces: the first iteration is reported finished only when
the second model call starts.
"""

from __future__ import annotations

import json
from pathlib import Path
import time
from types import SimpleNamespace

from agent.tools.base import ToolBatchResult
from agent.tools.events import emit_tool_finished, emit_tool_started
from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.schema import FactEvent
from integration.observability.facts.writer import FactWriter, wait_until_idle
from test_jiuwen_react_adapter import (  # noqa: F401  # pylint: disable=unused-import
    _REAL_IMPORT_MODULE,
    JiuwenReactLoopEngine,
    _agent_config,
    _configure_workspace_runtime,
    _RemovableFakeResourceManager,
    _run_engine,
)

GAP_S = 0.05


def _read(log_dir: Path, stem: str) -> list[dict]:
    lines = []
    for path in sorted(log_dir.glob("{}-*.jsonl".format(stem))):
        lines.extend(json.loads(line) for line in path.read_text(encoding="utf-8").splitlines())
    return lines


class _CallbackEvent:
    BEFORE_MODEL_CALL = "before_model_call"
    AFTER_MODEL_CALL = "after_model_call"
    ON_MODEL_EXCEPTION = "on_model_exception"


class _CallbackManager:
    def __init__(self):
        self.callbacks = {}

    async def register_callback(self, event, callback, priority=100):
        del priority
        self.callbacks[event] = callback

    @staticmethod
    async def unregister(event, callback):
        del event, callback


def _model_context(agent, finish_reason, tool_calls):
    response = SimpleNamespace(
        content="",
        reasoning_content="",
        usage_metadata=SimpleNamespace(model_dump=lambda: {"prompt_tokens": 10, "completion_tokens": 2}),
        finish_reason=finish_reason,
        tool_calls=tool_calls,
    )
    return SimpleNamespace(
        agent=agent,
        inputs=SimpleNamespace(messages=[], tools=[], response=response),
        exception=None,
    )


def _run_engine_with_two_tools(monkeypatch, observer):
    monkeypatch.setattr("agent.core.jiuwen_engine.is_openjiuwen_available", lambda: True)
    monkeypatch.setattr("agent.core.jiuwen_engine._jiuwen_agent_callback_event_class", lambda: _CallbackEvent)
    created = {}

    class ToolCard:
        def __init__(self, **kwargs):
            self.id = kwargs["id"]
            self.name = kwargs["name"]
            self.description = kwargs.get("description", "")
            self.input_params = kwargs.get("input_params", {})

    class Tool:
        def __init__(self, card):
            self.card = card

    class ResourceManager(_RemovableFakeResourceManager):
        @staticmethod
        def add_tool(tool, *, tag=None, refresh=False):
            del tag, refresh
            tools = tool if isinstance(tool, list) else [tool]
            created["tools"] = {item.card.name: item for item in tools}

    class Agent:
        card = SimpleNamespace(id="agent-facts")

        def __init__(self):
            self.ability_manager = SimpleNamespace(add=lambda cards: None)
            self.agent_callback_manager = _CallbackManager()
            self._config = SimpleNamespace(model_name="model-demo")

        async def _model_call(self, finish_reason, tool_calls):
            ctx = _model_context(self, finish_reason, tool_calls)
            await self.agent_callback_manager.callbacks[_CallbackEvent.BEFORE_MODEL_CALL](ctx)
            time.sleep(GAP_S)
            await self.agent_callback_manager.callbacks[_CallbackEvent.AFTER_MODEL_CALL](ctx)

        async def stream(self, inputs):
            del inputs
            calls = [
                SimpleNamespace(id="call-a", type="function", name="business_data_search", arguments="{}"),
                SimpleNamespace(id="call-b", type="function", name="business_data_search", arguments="{}"),
            ]
            await self._model_call("tool_calls", calls)
            tool = created["tools"]["business_data_search"]
            await tool.invoke({"query": "A"})
            await tool.invoke({"query": "B"})
            # Message preparation before the next model call.
            time.sleep(GAP_S)
            await self._model_call("stop", [])
            yield SimpleNamespace(type="answer", payload={"output": "done", "result_type": "answer"})

    def import_module(name):
        modules = {
            "openjiuwen.core.foundation.tool": SimpleNamespace(Tool=Tool, ToolCard=ToolCard),
            "openjiuwen.core.runner": SimpleNamespace(Runner=SimpleNamespace(resource_mgr=ResourceManager())),
        }
        return modules.get(name) or _REAL_IMPORT_MODULE(name)

    def executor(tool_calls, context):
        call = tool_calls[0]
        # The real executor reports tools through these same helpers.
        emit_tool_started(
            context=context, tool_name=call.name, tool_call_id=call.id, tool_input={}, message="run"
        )
        time.sleep(GAP_S)
        emit_tool_finished(
            context=context, tool_name=call.name, tool_call_id=call.id, status="completed",
            raw_output="ok", error=None, elapsed_ms=int(GAP_S * 1000),
        )
        return ToolBatchResult(
            messages=[{"role": "tool", "content": "ok", "tool_call_id": call.id, "name": call.name}],
        )

    agent = Agent()
    monkeypatch.setattr("agent.core.jiuwen_engine.importlib.import_module", import_module)
    monkeypatch.setattr("agent.core.jiuwen_engine.create_default_jiuwen_agent", lambda **_kwargs: agent)
    monkeypatch.setattr("agent.core.jiuwen_engine.aexecute_tool_batch", executor)
    state = {
        "run_id": "run-engine-facts",
        "session_id": "session-engine",
        "current_turn_id": 1,
        "user_request": "use two tools",
        "messages": [],
        "results": {},
    }
    _run_engine(JiuwenReactLoopEngine(agent_config=_agent_config()), state, caller="main", observer=observer)


def test_engine_order_attributes_tools_and_context_to_the_right_iteration(monkeypatch, tmp_path):
    writer = FactWriter(detail_capacity=1000, summary_capacity=100)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    recorder.run_queued(
        run_id="run-engine-facts", session_id="session-engine", turn_id=1, workspace_id="ws-demo",
        user_id="user-a", entry="chat",
    )
    recorder.run_started(run_id="run-engine-facts")
    observer = SimpleNamespace(enabled=True, emit=recorder.emit)

    _run_engine_with_two_tools(monkeypatch, observer)
    recorder.run_ended(run_id="run-engine-facts", status="completed")
    assert wait_until_idle(writer)
    writer.close()

    events = _read(tmp_path, "events")
    by_event = {}
    for record in events:
        by_event.setdefault(record["event"], []).append(record)
    first, second = sorted(by_event.get(FactEvent.ITERATION_ENDED, []), key=lambda record: record["iteration"])
    tools = by_event.get(FactEvent.TOOL_ENDED, [])
    contexts = sorted(by_event.get(FactEvent.CONTEXT_ENDED, []), key=lambda record: record["iteration"])
    [summary] = _read(tmp_path, "runs")

    # Both tools of one model turn hang under that turn's iteration.
    assert [tool["parent_span_id"] for tool in tools] == [first["span_id"], first["span_id"]]
    assert [tool["iteration"] for tool in tools] == [1, 1]
    # The first iteration ends with its last tool, not when the engine reports it.
    assert first["end_ms"] == max(tool["end_ms"] for tool in tools)
    # The gap before the second model call is context building, not "other".
    assert contexts[-1]["iteration"] == 2
    assert contexts[-1]["start_ms"] == first["end_ms"]
    assert contexts[-1]["duration_ms"] >= int(GAP_S * 1000) - 5
    assert second["start_ms"] == first["end_ms"]
    assert summary["breakdown"]["context_ms"] >= int(GAP_S * 1000) - 5
    assert sum(summary["breakdown"].values()) == summary["duration_ms"]
    assert summary["tools"]["calls"] == 2
