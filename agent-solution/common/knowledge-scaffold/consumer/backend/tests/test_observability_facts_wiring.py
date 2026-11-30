# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""How business code reaches the v3 write chain without changing behaviour."""

from __future__ import annotations

import asyncio
import json
import threading
import time
from pathlib import Path
from types import SimpleNamespace

import pytest

from agent.runtime.contracts import (
    PublicEventDraft,
    RunScope,
    RunStatus,
    RuntimeInvocationContext,
    RuntimeResult,
)
from agent.runtime.manager import AsyncRunManager
from agent.runtime.store import utc_now_iso
from agent.tools.base import ToolContext
from agent.tools.events import emit_tool_cancelled_observation, tool_observability_fields
from integration.observability import (
    RuntimeEvent,
    RuntimeEventType,
    bind_observability_context,
    compose_run_observer,
    observe_routed_llm_call,
)
from integration.observability import lifecycle
from integration.observability.facts import runtime as facts_runtime
from integration.observability.facts.leases import publish_lease
from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.schema import FactEvent, FailureCategory, LlmCaller
from integration.observability.facts.writer import FactWriter, wait_until_idle

WORKSPACE = "workspace_demo"


def _read(log_dir: Path, stem: str) -> list[dict]:
    lines = []
    for path in sorted(log_dir.glob("{}-*.jsonl".format(stem))):
        lines.extend(json.loads(line) for line in path.read_text(encoding="utf-8").splitlines())
    return lines


@pytest.fixture
def recorder(tmp_path, monkeypatch):
    """Install a process recorder that records every workspace into ``tmp_path``."""
    writer = FactWriter(detail_capacity=1000, summary_capacity=100)
    installed = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    monkeypatch.setattr(facts_runtime, "_recorder", installed)
    monkeypatch.setattr(facts_runtime, "_closed", False)
    yield installed
    installed.close(timeout=2.0)


def _queue_and_start(recorder: FactRecorder, run_id: str) -> None:
    recorder.run_queued(
        run_id=run_id,
        session_id="session_demo",
        turn_id=1,
        workspace_id=WORKSPACE,
        user_id="operator_a",
        entry="chat",
    )
    recorder.run_started(run_id=run_id)


def _loop_started(run_id: str) -> RuntimeEvent:
    return RuntimeEvent(
        type=RuntimeEventType.AGENT_LOOP_STARTED,
        run_id=run_id,
        session_id="session_demo",
        turn_id=1,
        span_key="agent_loop:main",
        parent_key="run:{}".format(run_id),
        payload={"caller": "main"},
    )


def test_queued_runs_that_never_start_still_get_a_summary(recorder, tmp_path):
    recorder.run_queued(
        run_id="run-queued",
        session_id="session_demo",
        turn_id=1,
        workspace_id=WORKSPACE,
        user_id="operator_a",
        entry="api",
        queued_ms=1760000000000,
    )
    recorder.run_ended(run_id="run-queued", status="failed", cancel_reason="admission_timeout", end_ms=1760000030000)
    assert wait_until_idle(recorder.writer)

    events = _read(tmp_path, "events")
    [summary] = _read(tmp_path, "runs")
    assert [record["event"] for record in events] == [FactEvent.RUN_STARTED, FactEvent.RUN_ENDED]
    assert summary["failure_category"] == FailureCategory.RUN_TIMEOUT
    assert (summary["entry"], summary["duration_ms"]) == ("api", 30000)


def test_run_started_adopts_the_prepared_turn_and_start_time(recorder, tmp_path):
    recorder.run_queued(
        run_id="run-prepared",
        session_id="session_demo",
        turn_id=1,
        workspace_id=WORKSPACE,
        user_id="operator_a",
        entry="mcp",
        agent_mode="quick",
        queued_ms=1760000000000,
    )
    recorder.run_started(run_id="run-prepared", turn_id=3, agent_mode="thinking", start_ms=1760000002000)
    recorder.run_ended(run_id="run-prepared", status="completed", end_ms=1760000005000)
    assert wait_until_idle(recorder.writer)

    started = next(record for record in _read(tmp_path, "events") if record["event"] == FactEvent.RUN_STARTED)
    [summary] = _read(tmp_path, "runs")
    assert (started["turn_id"], started["start_ms"], started["attrs"]["agent_mode"]) == (3, 1760000002000, "thinking")
    assert (summary["turn_id"], summary["duration_ms"], summary["entry"]) == (3, 3000, "mcp")


@pytest.mark.usefixtures("recorder")
def test_unrecorded_runs_get_the_primary_observer_back():
    primary = SimpleNamespace(enabled=True, emit=lambda _event: True)

    assert compose_run_observer(primary, "run-unknown") is primary
    assert compose_run_observer(None, "run-unknown") is None


def test_composed_observer_records_and_keeps_primary_behaviour(recorder):
    class _FullBridge:
        enabled = True
        overflowed = True

        @staticmethod
        def emit(event):
            raise RuntimeError("buffer full")

    _queue_and_start(recorder, "run-composed")
    observer = compose_run_observer(_FullBridge(), "run-composed")

    with pytest.raises(RuntimeError, match="buffer full"):
        observer.emit(_loop_started("run-composed"))
    assert observer.overflowed is True
    assert compose_run_observer(None, "run-composed").emit(_loop_started("run-composed")) is True


def test_routed_llm_calls_join_the_bound_run_without_touching_its_result(recorder, tmp_path):
    _queue_and_start(recorder, "run-routed")
    response = SimpleNamespace(model="gpt-4o-mini", usage={"prompt_tokens": 30, "completion_tokens": 5},
                               finish_reason="stop")
    with bind_observability_context(
        observer=None, run_id="run-routed", session_id="session_demo", turn_id=1, parent_key="agent_loop:main"
    ):
        assert observe_routed_llm_call(lambda: response, purpose="memory", model="gpt-4o-mini") is response
        assert observe_routed_llm_call(lambda: response, purpose="task") is response
        with pytest.raises(TimeoutError):
            observe_routed_llm_call(lambda: (_ for _ in ()).throw(TimeoutError()), purpose="summary")
    assert observe_routed_llm_call(lambda: response, purpose="task") is response
    recorder.run_ended(run_id="run-routed", status="completed")
    assert wait_until_idle(recorder.writer)

    calls = [record for record in _read(tmp_path, "events") if record["event"] == FactEvent.LLM_ENDED]
    assert [(call["attrs"]["caller"], call["status"]) for call in calls] == [
        (LlmCaller.TOOL, "success"),
        (LlmCaller.AUXILIARY, "success"),
        (LlmCaller.AUXILIARY, "error"),
    ]
    assert calls[-1]["failure_category"] == FailureCategory.LLM_TIMEOUT
    [summary] = _read(tmp_path, "runs")
    assert (summary["llm"]["calls"], summary["llm"]["tokens_input"]) == (3, 60)
    assert "model" not in summary or summary["model"] is None


def test_tool_observability_fields_label_solver_operations():
    plain = SimpleNamespace(name="web_search", category="search")
    solve = SimpleNamespace(name="solve", category="solver")
    per_operation = SimpleNamespace(
        name="solver_card_a1b2", category="solver", binding=SimpleNamespace(operation_key="排产优化")
    )

    assert tool_observability_fields(plain, {}) == {"tool_category": "search"}
    assert tool_observability_fields(solve, {"operation_key": "路径规划"}) == {
        "tool_category": "solver",
        "operation_key": "路径规划",
    }
    assert tool_observability_fields(per_operation, {})["operation_key"] == "排产优化"
    assert tool_observability_fields(SimpleNamespace(name="x"), {}) == {}


def _tool_context(observer, protocol_events) -> ToolContext:
    return ToolContext(
        memory_manager=None,
        messages=[],
        run_id="run-tool",
        session_id="session_demo",
        turn_id=1,
        agent_config=SimpleNamespace(),
        caller="main",
        agent_iteration=1,
        observer=observer,
        protocol_event_observer=lambda event_type, payload: protocol_events.append(event_type),
    )


def test_cancelled_tools_are_reported_to_observers_only():
    seen, protocol_events = [], []
    observer = SimpleNamespace(enabled=True, emit=seen.append)

    emit_tool_cancelled_observation(
        context=_tool_context(observer, protocol_events),
        tool_name="solve",
        tool_call_id="call-1",
        elapsed_ms=40,
        observability_fields={"tool_category": "solver", "operation_key": "排产优化"},
    )

    [event] = seen
    assert event.type == RuntimeEventType.TOOL_FINISHED
    assert (event.payload["status"], event.payload["tool_category"]) == ("cancelled", "solver")
    assert protocol_events == []


def test_cancelled_tool_reporting_never_raises():
    def broken(_event):
        raise RuntimeError("observer down")

    emit_tool_cancelled_observation(
        context=_tool_context(SimpleNamespace(enabled=True, emit=broken), []),
        tool_name="web_search",
        tool_call_id="call-2",
        elapsed_ms=1,
    )


class _Runtime:
    def __init__(self, *, fail=False):
        self.fail = fail

    async def execute(self, context, sink):
        if self.fail:
            raise RuntimeError("synthetic runtime failure")
        # A helper model call outside any agent loop, e.g. operation matching.
        observe_routed_llm_call(lambda: SimpleNamespace(usage={"prompt_tokens": 7}), purpose="task")
        await sink.emit(
            PublicEventDraft(
                schema_version="1.0",
                run_id=context.run_id,
                session_id=context.session_id,
                turn_id=context.turn_id,
                event_type="turn.finished",
                status="completed",
                source={"node": "synthetic", "component": "test"},
                payload={"status": "completed", "final_output": "synthetic answer"},
                created_at=utc_now_iso(),
            )
        )
        return RuntimeResult(status="completed", content="synthetic answer")

    @staticmethod
    async def cancel(run_id, reason):
        del run_id, reason
        return True


def _run_through_manager(runtime, run_id: str, status: RunStatus, **context_fields) -> None:
    scope = RunScope("operator_a", WORKSPACE, ("agent:run", "agent:read", "agent:cancel", "agent:interact"))
    context = RuntimeInvocationContext(
        run_id=run_id,
        session_id="session_demo",
        turn_id=1,
        workspace_id=WORKSPACE,
        username="operator_a",
        query="synthetic question",
        **context_fields,
    )

    async def run_test():
        manager = AsyncRunManager(runtime)
        await manager.create_run(context, scope)
        for _ in range(200):
            snapshot = await manager.get_run(run_id, scope)
            if snapshot is not None and snapshot.status == status:
                return
            await asyncio.sleep(0.005)
        raise AssertionError("run did not reach {}".format(status))

    asyncio.run(run_test())


def test_run_manager_records_entry_user_and_outcome(recorder, tmp_path):
    _run_through_manager(_Runtime(), "run-api", RunStatus.COMPLETED, entry="api", agent_mode="thinking")
    _run_through_manager(_Runtime(fail=True), "run-broken", RunStatus.FAILED)
    assert wait_until_idle(recorder.writer)

    summaries = {summary["run_id"]: summary for summary in _read(tmp_path, "runs")}
    assert (summaries["run-api"]["status"], summaries["run-api"]["entry"]) == ("success", "api")
    assert (summaries["run-api"]["user_id"], summaries["run-api"]["agent_mode"]) == ("operator_a", "thinking")
    assert (summaries["run-api"]["llm"]["calls"], summaries["run-api"]["llm"]["tokens_input"]) == (1, 7)
    assert summaries["run-broken"]["entry"] == "chat"
    assert summaries["run-broken"]["failure_category"] == FailureCategory.INTERNAL
    assert recorder.is_recording("run-api") is False


def test_tools_without_a_started_container_hang_off_the_run(recorder, tmp_path):
    # The direct solver executes one tool with no agent loop or batch around it.
    _queue_and_start(recorder, "run-direct-solver")
    for event_type, payload in (
        (RuntimeEventType.TOOL_STARTED, {"tool_name": "solve", "input": {}}),
        (RuntimeEventType.TOOL_FINISHED, {"tool_name": "solve", "status": "completed", "elapsed_ms": 5,
                                          "tool_category": "solver", "operation_key": "排产优化"}),
    ):
        recorder.emit(
            RuntimeEvent(
                type=event_type,
                run_id="run-direct-solver",
                session_id="session_demo",
                turn_id=1,
                span_key="tool:main:1:solve:call-1",
                parent_key="tools:main:1",
                payload=payload,
            )
        )
    recorder.run_ended(run_id="run-direct-solver", status="completed")
    assert wait_until_idle(recorder.writer)

    events = _read(tmp_path, "events")
    run_span = next(record["span_id"] for record in events if record["event"] == FactEvent.RUN_STARTED)
    tool = next(record for record in events if record["event"] == FactEvent.TOOL_ENDED)
    assert tool["parent_span_id"] == run_span
    assert (tool["attrs"]["tool_name"], tool["attrs"]["operation"]) == ("solve", "排产优化")


def test_startup_backfills_crashed_runs(recorder, tmp_path, monkeypatch):
    previous_process = FactRecorder(
        writer=FactWriter(detail_capacity=100, summary_capacity=10),
        log_dir_for=lambda _workspace: tmp_path,
    )
    previous_process.run_queued(
        run_id="run-crashed",
        session_id="session_demo",
        turn_id=1,
        workspace_id=WORKSPACE,
        user_id="operator_a",
        entry="chat",
    )
    previous_process.run_started(run_id="run-crashed", start_ms=recorder.created_ms - 1000)
    assert wait_until_idle(previous_process.writer)
    previous_process.run_queued(
        run_id="run-elsewhere",
        session_id="session_demo",
        turn_id=1,
        workspace_id=WORKSPACE,
        user_id="operator_a",
        entry="mcp",
    )
    previous_process.run_started(run_id="run-elsewhere", start_ms=recorder.created_ms - 1000)
    assert wait_until_idle(previous_process.writer)
    monkeypatch.setattr(lifecycle, "all_workspace_log_dirs", lambda: {WORKSPACE: tmp_path})
    monkeypatch.setattr(lifecycle, "system_dir", lambda: tmp_path / "_system")
    now_ms = int(time.time() * 1000)
    publish_lease(tmp_path / "_system" / "live-runs", "other-process", ["run-elsewhere"], now_ms=now_ms)

    assert lifecycle.recover_crashed_runs(recorder, "this-process") == 1

    # A run another live process still executes is left alone.
    [summary] = _read(tmp_path, "runs")
    assert (summary["run_id"], summary["failure_category"]) == ("run-crashed", FailureCategory.INTERRUPTED)


def test_an_ended_run_stays_leased_until_its_summary_is_on_disk(tmp_path):
    writer = FactWriter(detail_capacity=100, summary_capacity=10)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    gate = threading.Event()
    writer.submit_task(lambda: gate.wait(5))  # hold the writer back
    _queue_and_start(recorder, "run-flushing")

    recorder.run_ended(run_id="run-flushing", status="completed")
    leased_while_queued = "run-flushing" in recorder.live_run_ids()
    gate.set()
    assert wait_until_idle(writer)

    assert leased_while_queued
    assert "run-flushing" not in recorder.live_run_ids()
    assert [summary["run_id"] for summary in _read(tmp_path, "runs")] == ["run-flushing"]
    writer.close(timeout=2.0)


def test_runs_interrupted_at_shutdown_stay_leased_until_written(tmp_path):
    writer = FactWriter(detail_capacity=100, summary_capacity=10)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    gate = threading.Event()
    writer.submit_task(lambda: gate.wait(5))  # hold the writer back
    _queue_and_start(recorder, "run-at-shutdown")
    closing = threading.Thread(target=recorder.close, kwargs={"timeout": 5.0})

    closing.start()
    time.sleep(0.05)
    leased_while_closing = "run-at-shutdown" in recorder.live_run_ids()
    gate.set()
    closing.join(5)

    assert leased_while_closing
    assert "run-at-shutdown" not in recorder.live_run_ids()
    assert [summary["failure_category"] for summary in _read(tmp_path, "runs")] == [FailureCategory.INTERRUPTED]


def test_queued_facade_never_raises_when_the_recorder_cannot_be_built(monkeypatch):
    def cannot_start():
        raise RuntimeError("synthetic: no thread available")

    monkeypatch.setattr(facts_runtime, "get_fact_recorder", cannot_start)

    facts_runtime.record_run_queued(SimpleNamespace(run_id="run-x", session_id="s", turn_id=1,
                                                    workspace_id=WORKSPACE, username="u", traceparent=""))


@pytest.mark.usefixtures("recorder")
def test_facades_do_not_rebuild_a_recorder_after_shutdown(monkeypatch):
    built = []
    monkeypatch.setattr(facts_runtime, "_build_recorder", lambda: built.append(1))

    facts_runtime.shutdown_fact_recorder(timeout=1.0)
    facts_runtime.record_run_queued(SimpleNamespace(run_id="run-late", session_id="s", turn_id=1,
                                                    workspace_id=WORKSPACE, username="u", traceparent=""))
    facts_runtime.record_run_ended("run-late", status="completed")

    assert built == []
    assert compose_run_observer(None, "run-late") is None


def test_stream_trace_ids_follow_the_inbound_traceparent_whether_or_not_recorded(monkeypatch):
    from integration.observability.identity import clear_runtime_trace_identity, resolve_runtime_identity

    monkeypatch.setattr(facts_runtime, "_recorder", None)
    monkeypatch.setattr(facts_runtime, "_closed", True)  # observability unavailable
    context = SimpleNamespace(
        run_id="run-traced", session_id="s", turn_id=1, workspace_id=WORKSPACE, username="u",
        traceparent="00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
    )

    facts_runtime.record_run_queued(context)
    trace_id, _span_id, _parent = resolve_runtime_identity("run-traced", span_key="run:run-traced")
    clear_runtime_trace_identity("run-traced")

    assert trace_id == "4bf92f3577b34da6a3ce929d0e0e4736"
