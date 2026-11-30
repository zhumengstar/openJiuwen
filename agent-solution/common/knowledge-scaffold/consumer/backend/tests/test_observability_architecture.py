# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import ast
import re
import sys
import types
from pathlib import Path

import pytest


def test_initialize_open_telemetry_instruments_fastapi_for_trace_context_only(monkeypatch):
    from fastapi import FastAPI
    from integration.observability import otel as otel_mod

    calls = []

    class FakeFastAPIInstrumentor:
        @classmethod
        def instrument_app(cls, application, **kwargs):
            del cls
            calls.append((application, kwargs))

    instrumentation_module = types.ModuleType("opentelemetry.instrumentation.fastapi")
    instrumentation_module.FastAPIInstrumentor = FakeFastAPIInstrumentor
    monkeypatch.setitem(sys.modules, "opentelemetry.instrumentation.fastapi", instrumentation_module)
    monkeypatch.setattr(otel_mod, "_provider_initialized", True)
    monkeypatch.setattr(otel_mod, "_client_instrumentation_initialized", True)
    monkeypatch.setattr(otel_mod, "_instrumented_apps", set())

    application = FastAPI()
    otel_mod.initialize_open_telemetry(application)
    otel_mod.initialize_open_telemetry(application)

    assert calls == [(application, {})]


def test_runtime_events_get_stable_ids_without_starting_otel_spans(monkeypatch):
    import opentelemetry.trace as otel_trace
    from integration.observability import RuntimeEvent, RuntimeEventType
    from integration.observability.identity import clear_runtime_trace_identity

    def no_spans(*_args, **_kwargs):
        raise AssertionError("runtime events must not start OTel spans")

    monkeypatch.setattr(otel_trace, "get_tracer", no_spans)
    first = RuntimeEvent(type=RuntimeEventType.AGENT_LOOP_STARTED, run_id="run-ids", span_key="agent_loop:main",
                         parent_key="run:run-ids")
    again = RuntimeEvent(type=RuntimeEventType.AGENT_LOOP_FINISHED, run_id="run-ids", span_key="agent_loop:main",
                         parent_key="run:run-ids")
    clear_runtime_trace_identity("run-ids")

    assert (first.trace_id, first.span_id) == (again.trace_id, again.span_id)
    assert first.parent_span_id == again.parent_span_id
    assert len(first.trace_id) == 32 and len(first.span_id) == 16


def test_jiuwen_engine_uses_semantic_trace_facade_for_observability():
    repo_root = Path(__file__).resolve().parents[2]
    engine_text = (repo_root / "backend/agent/core/jiuwen_engine.py").read_text(encoding="utf-8")

    assert "AgentRuntimeTrace" in engine_text
    assert "RuntimeEvent(" not in engine_text
    assert "RuntimeEventType." not in engine_text


def _business_sources():
    """Every backend module outside the observability package and the tests."""
    backend_root = Path(__file__).resolve().parents[1]
    observability_root = backend_root / "integration" / "observability"
    for path in sorted(backend_root.rglob("*.py")):
        relative_path = path.relative_to(backend_root)
        if relative_path.parts[0] in {"tests", "venv"} or observability_root in path.parents:
            continue
        yield str(relative_path), path.read_text(encoding="utf-8")


# Business code and routes use the names exported by ``integration.observability``
# and its ``query`` read models; every other module of the package is internal.
_OBSERVABILITY_SUBMODULE_IMPORT = re.compile(
    r"^\s*(?:from|import)\s+integration\.observability\.([\w.]+)",
    re.MULTILINE,
)


def test_business_code_imports_observability_only_through_the_package_root():
    offenders = []
    for relative_path, source in _business_sources():
        for module in _OBSERVABILITY_SUBMODULE_IMPORT.findall(source):
            if module != "query":
                offenders.append("{}: integration.observability.{}".format(relative_path, module))

    assert offenders == []


def _constructs_observability_event(source: str) -> bool:
    tree = ast.parse(source)
    aliases = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.ImportFrom) and (node.module or "").startswith("integration.observability"):
            aliases.update(alias.asname or alias.name for alias in node.names if alias.name == "RuntimeEvent")
    return any(
        isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id in aliases
        for node in ast.walk(tree)
    )


def test_business_code_reports_runtime_events_only_through_trace_facades():
    offenders = [
        relative_path
        for relative_path, source in _business_sources()
        if "integration.observability" in source and _constructs_observability_event(source)
    ]

    assert offenders == []


def test_run_paths_are_wired_to_fact_recording():
    backend_root = Path(__file__).resolve().parents[1]

    def text(relative_path):
        return (backend_root / relative_path).read_text(encoding="utf-8")

    assert "observer=bridge" not in text("agent/runtime/jiuwen.py")
    assert "compose_run_observer(bridge, context.run_id)" in text("agent/runtime/jiuwen.py")
    assert "observer=compose_run_observer(None, context.run_id)" in text("agent/runtime/service.py")
    manager_text = text("agent/runtime/manager.py")
    for facade in ("record_run_queued(", "record_run_started(", "record_run_ended("):
        assert facade in manager_text
    assert "observe_routed_llm_call(" in text("llm/router.py")
    assert "start_observability" in text("app.py") and "shutdown_observability" in text("app.py")
    assert '("run_facts", abandon_run_facts)' in text("agent/runtime/run_scoped_state.py")


def test_jiuwen_engine_balances_agent_loop_trace_without_enabled_branching():
    repo_root = Path(__file__).resolve().parents[2]
    engine_text = (repo_root / "backend/agent/core/jiuwen_engine.py").read_text(encoding="utf-8")

    assert "runtime_trace.agent_loop_started(" in engine_text
    assert "runtime_trace.agent_loop_finished(" in engine_text
    assert "runtime_trace.enabled" not in engine_text


def test_jiuwen_runtime_routes_llm_and_tool_events_through_trace_facades():
    repo_root = Path(__file__).resolve().parents[2]
    engine_text = (repo_root / "backend/agent/core/jiuwen_engine.py").read_text(encoding="utf-8")
    callback_text = (repo_root / "backend/agent/core/jiuwen/trace.py").read_text(encoding="utf-8")

    assert "runtime_trace.tool_batch_started(" in engine_text
    assert "runtime_trace.tool_batch_finished(" in engine_text
    assert "runtime_trace.tool_batch_failed(" in engine_text
    assert "self.runtime_trace.llm_started(" in callback_text
    assert "self.runtime_trace.llm_finished(" in callback_text
    assert "self.runtime_trace.llm_failed(" in callback_text
    assert "RuntimeEvent(" not in engine_text
    assert "RuntimeEvent(" not in callback_text


def test_agent_runtime_trace_finishes_agent_loop_once():
    from integration.observability import AgentRuntimeTrace, RuntimeEventType, RuntimeStatus

    events = []

    class RecordingObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            events.append(event)
            return True

    trace = AgentRuntimeTrace(
        observer=RecordingObserver(),
        run_id="run-once",
        session_id="session-once",
        turn_id=1,
        caller="main",
    )

    trace.agent_loop_finished(RuntimeStatus.ERROR)
    trace.agent_loop_finished(RuntimeStatus.SUCCESS)

    assert [event.type for event in events] == [RuntimeEventType.AGENT_LOOP_FINISHED]
    assert events[0].payload["status"] == RuntimeStatus.ERROR


def test_agent_runtime_trace_scope_finishes_success_and_error():
    from integration.observability import AgentRuntimeTrace, RuntimeEventType, RuntimeStatus

    success_events = []
    error_events = []

    class RecordingObserver:
        enabled = True

        def __init__(self, target):
            self.target = target

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            self.target.append(event)
            return True

    success_trace = AgentRuntimeTrace(
        observer=RecordingObserver(success_events),
        run_id="run-scope-success",
        session_id="session-scope",
        turn_id=1,
        caller="main",
    )
    with success_trace.agent_loop_scope(agent_mode="quick"):
        pass

    assert [event.type for event in success_events] == [
        RuntimeEventType.AGENT_LOOP_STARTED,
        RuntimeEventType.AGENT_LOOP_FINISHED,
    ]
    assert success_events[-1].payload["status"] == RuntimeStatus.SUCCESS

    error_trace = AgentRuntimeTrace(
        observer=RecordingObserver(error_events),
        run_id="run-scope-error",
        session_id="session-scope",
        turn_id=1,
        caller="main",
    )
    with pytest.raises(RuntimeError, match="boom"):
        with error_trace.agent_loop_scope(agent_mode="quick"):
            raise RuntimeError("boom")

    assert [event.type for event in error_events] == [
        RuntimeEventType.AGENT_LOOP_STARTED,
        RuntimeEventType.AGENT_LOOP_FINISHED,
    ]
    assert error_events[-1].payload["status"] == RuntimeStatus.ERROR


def test_agent_runtime_trace_scopes_mark_cancellation_explicitly():
    from agent.exceptions import WorkflowCancelledError
    from integration.observability import AgentRuntimeTrace, RuntimeEventType, RuntimeStatus

    events = []

    class RecordingObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            events.append(event)
            return True

    trace = AgentRuntimeTrace(
        observer=RecordingObserver(),
        run_id="run-cancelled-scope",
        session_id="session-cancelled-scope",
        turn_id=1,
        caller="main",
    )

    with pytest.raises(WorkflowCancelledError):
        with trace.agent_loop_scope(agent_mode="quick"):
            raise WorkflowCancelledError("cancelled")

    assert [event.type for event in events] == [
        RuntimeEventType.AGENT_LOOP_STARTED,
        RuntimeEventType.AGENT_LOOP_FINISHED,
    ]
    assert events[-1].payload["status"] == RuntimeStatus.CANCELLED

    llm_events = []
    llm_trace = AgentRuntimeTrace(
        observer=RecordingObserver(),
        run_id="run-cancelled-llm",
        session_id="session-cancelled-scope",
        turn_id=1,
        caller="main",
    )
    events.clear()

    with pytest.raises(WorkflowCancelledError):
        with llm_trace.llm_call_scope(
            iteration=1,
            messages=[{"role": "user", "content": "hello"}],
            tools=[],
            model="test-model",
        ):
            raise WorkflowCancelledError("cancelled")
    llm_events.extend(events)

    assert [event.type for event in llm_events] == [
        RuntimeEventType.LLM_STARTED,
        RuntimeEventType.LLM_FAILED,
    ]
    assert llm_events[-1].payload["status"] == RuntimeStatus.CANCELLED


def test_agent_runtime_trace_never_builds_llm_content():
    from integration.observability import NOOP_OBSERVER, AgentRuntimeTrace

    events = []

    class RecordingObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            events.append(event)
            return True

    trace = AgentRuntimeTrace(
        observer=RecordingObserver(),
        run_id="run-lazy-enabled",
        session_id="session-lazy",
        turn_id=1,
        caller="main",
    )
    trace.llm_finished(
        iteration=1,
        usage={},
        prompt_text=lambda: (_ for _ in ()).throw(AssertionError("should not build prompt")),
        completion_text=lambda: (_ for _ in ()).throw(AssertionError("should not build completion")),
    )

    # Content builders are never run: observer events carry no content.
    assert not {"prompt_text", "completion_text", "output"} & set(events[0].payload)

    disabled_trace = AgentRuntimeTrace(
        observer=NOOP_OBSERVER,
        run_id="run-lazy-disabled",
        session_id="session-lazy",
        turn_id=1,
        caller="main",
    )
    disabled_trace.llm_finished(
        iteration=1,
        usage={},
        prompt_text=lambda: (_ for _ in ()).throw(AssertionError("should not build prompt")),
        completion_text=lambda: (_ for _ in ()).throw(AssertionError("should not build completion")),
    )


def test_agent_runtime_trace_llm_call_scope_records_success_and_error():
    from integration.observability import AgentRuntimeTrace, RuntimeEventType, RuntimeStatus

    success_events = []
    error_events = []

    class RecordingObserver:
        enabled = True

        def __init__(self, target):
            self.target = target

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            self.target.append(event)
            return True

    success_trace = AgentRuntimeTrace(
        observer=RecordingObserver(success_events),
        run_id="run-llm-scope-success",
        session_id="session-llm-scope",
        turn_id=1,
        caller="main",
    )
    with success_trace.llm_call_scope(
        iteration=2,
        messages=[{"role": "user", "content": "hello"}],
        tools=[{"name": "search"}],
        model="test-model",
    ) as llm_trace:
        llm_trace.finish(
            usage={"total_tokens": 3},
            prompt_text=lambda: "lazy prompt",
            completion_text=lambda: "lazy completion",
        )

    assert [event.type for event in success_events] == [
        RuntimeEventType.LLM_STARTED,
        RuntimeEventType.LLM_FINISHED,
    ]
    assert success_events[0].payload["iteration"] == 2
    assert success_events[0].payload["model"] == "test-model"
    assert success_events[1].payload["status"] == RuntimeStatus.SUCCESS
    assert success_events[1].payload["usage"] == {"total_tokens": 3}

    error_trace = AgentRuntimeTrace(
        observer=RecordingObserver(error_events),
        run_id="run-llm-scope-error",
        session_id="session-llm-scope",
        turn_id=1,
        caller="main",
    )
    with pytest.raises(RuntimeError, match="llm boom"):
        with error_trace.llm_call_scope(
            iteration=3,
            messages=[{"role": "user", "content": "hello"}],
            tools=[],
            model="test-model",
        ):
            raise RuntimeError("llm boom")

    assert [event.type for event in error_events] == [
        RuntimeEventType.LLM_STARTED,
        RuntimeEventType.LLM_FAILED,
    ]
    assert error_events[-1].payload["status"] == RuntimeStatus.ERROR


def test_agent_runtime_trace_tool_batch_scope_records_success_and_error():
    from integration.observability import AgentRuntimeTrace, RuntimeEventType, RuntimeStatus

    success_events = []
    streamed_events = []
    error_events = []

    class RecordingObserver:
        enabled = True

        def __init__(self, target):
            self.target = target

        def emit(self, event):
            self.target.append(event)
            return True

    success_trace = AgentRuntimeTrace(
        observer=RecordingObserver(success_events),
        run_id="run-tool-scope-success",
        session_id="session-tool-scope",
        turn_id=1,
        caller="main",
    )
    with success_trace.tool_batch_scope(iteration=2) as tool_trace:
        tool_trace.finish(
            tool_calls_count=2,
            tool_names=["search", "read"],
            duration_ms=12,
        )

    assert [event.type for event in success_events] == [
        RuntimeEventType.TOOL_BATCH_STARTED,
        RuntimeEventType.TOOL_BATCH_FINISHED,
    ]
    assert success_events[0].payload["iteration"] == 2
    assert success_events[1].payload["status"] == RuntimeStatus.SUCCESS
    assert success_events[1].payload["tool_calls_count"] == 2
    assert success_events[1].payload["tool_names"] == ["search", "read"]
    assert success_events[1].payload["duration_ms"] == 12

    streamed_trace = AgentRuntimeTrace(
        observer=RecordingObserver(streamed_events),
        run_id="run-tool-scope-streamed",
        session_id="session-tool-scope",
        turn_id=1,
        caller="main",
    )
    with streamed_trace.continued_tool_batch_scope(iteration=4) as tool_trace:
        tool_trace.finish(
            tool_calls_count=1,
            tool_names=["streamed"],
            duration_ms=5,
        )

    assert [event.type for event in streamed_events] == [RuntimeEventType.TOOL_BATCH_FINISHED]

    error_trace = AgentRuntimeTrace(
        observer=RecordingObserver(error_events),
        run_id="run-tool-scope-error",
        session_id="session-tool-scope",
        turn_id=1,
        caller="main",
    )
    with pytest.raises(RuntimeError, match="tool boom"):
        with error_trace.tool_batch_wait_scope(iteration=3):
            raise RuntimeError("tool boom")

    assert [event.type for event in error_events] == [RuntimeEventType.TOOL_BATCH_FAILED]
    assert error_events[-1].payload["status"] == RuntimeStatus.ERROR


def test_agent_runtime_trace_records_iteration_perf_events():
    from integration.observability import AgentRuntimeTrace, RuntimeEventType

    events = []

    class RecordingObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            events.append(event)
            return True

    trace = AgentRuntimeTrace(
        observer=RecordingObserver(),
        run_id="run-iteration",
        session_id="session-iteration",
        turn_id=1,
        caller="main",
    )

    trace.iteration_prepared(
        iteration=2,
        purpose="main",
        agent_mode="thinking",
        prompt_build_ms=17,
        system_prompt_chars=32,
        sliding_window_applied=True,
        llm_message_count=3,
        llm_input_chars=44,
        tools_count=2,
    )
    trace.iteration_finished(
        iteration=2,
        status="continue",
        prompt_build_ms=17,
        llm_stream_ms=20,
        llm_wall_ms=27,
        tools_window_ms=11,
        tools_overlap_llm_ms=4,
        tools_after_llm_ms=7,
        tool_calls_count=1,
        tool_names=["search"],
        total_ms=38,
    )

    assert [event.type for event in events] == [
        RuntimeEventType.AGENT_ITERATION_PREPARED,
        RuntimeEventType.AGENT_ITERATION_FINISHED,
    ]
    assert events[0].parent_key == trace.loop_span_key
    assert events[0].payload["agent_mode"] == "thinking"
    assert events[1].payload["status"] == "continue"


def test_tool_span_keys_match_the_agent_loop_facade():
    from integration.observability import AgentRuntimeTrace, ToolSpanKeys

    lineage = {"subagent_id": "sub-1"}
    keys = ToolSpanKeys.of(caller="subagent", lineage=lineage, iteration=2, batch_index=1)
    loop = AgentRuntimeTrace(run_id="run-keys", session_id=None, turn_id=1, caller="subagent", lineage=lineage)

    assert keys.iteration_key == loop.iteration_span_key(2) == "iteration:subagent:sub-1:2"
    assert keys.batch_key == loop.tool_batch_span_key(2, 1) == "tools:subagent:sub-1:2:1"
    assert keys.tool_key("web_search", None) == "tool:subagent:sub-1:2:web_search:no_id"
    assert ToolSpanKeys.of(caller=None, iteration=1).batch_key == "tools:main:1"


def test_tool_runtime_trace_reports_only_tool_events_of_a_recorded_run():
    from integration.observability import RuntimeEventType, ToolRuntimeTrace

    events = []

    class RecordingObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            events.append(event)
            return True

    trace = ToolRuntimeTrace(observer=RecordingObserver(), run_id="run-tool", session_id="session-tool", turn_id=3)
    trace.started(span_key="tool:main:1:solve:call-1", parent_key="tools:main:1", payload={"tool_name": "solve"})
    trace.report("tool_batch.started", span_key="tools:main:1", parent_key=None, payload={})
    ToolRuntimeTrace(observer=RecordingObserver(), run_id="").finished(span_key="k", parent_key=None, payload={})

    assert [event.type for event in events] == [RuntimeEventType.TOOL_STARTED]
    assert (events[0].run_id, events[0].session_id, events[0].turn_id) == ("run-tool", "session-tool", 3)
    assert (events[0].span_key, events[0].parent_key) == ("tool:main:1:solve:call-1", "tools:main:1")
    assert ToolRuntimeTrace(observer=None, run_id="run-tool").enabled is False


def test_tool_protocol_events_emit_runtime_tool_events():
    from agent.tools.base import ToolContext
    from agent.tools.events import emit_tool_finished, emit_tool_started
    from config import AgentConfig
    from integration.observability import RuntimeEventType

    emitted = []

    class FakeObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            emitted.append(event)

    context = ToolContext(
        memory_manager=None,
        messages=[],
        run_id="run-1",
        session_id="session-1",
        turn_id=2,
        agent_config=AgentConfig(
            llm_connection_max_retries=1,
            main_agent_max_iterations=3,
            sub_agent_max_iterations=2,
            sub_agent_max_concurrency=2,
            sub_agent_max_depth=2,
            parallel_default_max_workers=2,
            context_max_rounds=5,
        ),
        caller="subagent",
        agent_iteration=3,
        event_emitter=lambda event_type, payload: None,
        subagent_lineage={"subagent_id": "sub-1", "task_id": "task-1", "depth": 1},
        observer=FakeObserver(),
    )

    emit_tool_started(
        context=context,
        tool_name="read_file",
        tool_call_id="call-1",
        tool_input={"path": "a.md"},
        message="read",
    )
    emit_tool_finished(
        context=context,
        tool_name="read_file",
        tool_call_id="call-1",
        status="completed",
        raw_output="ok",
        error=None,
        elapsed_ms=12,
    )

    assert [event.type for event in emitted] == [
        RuntimeEventType.TOOL_STARTED,
        RuntimeEventType.TOOL_FINISHED,
    ]
    assert emitted[0].span_key == "tool:subagent:sub-1:3:read_file:call-1"
    assert emitted[0].parent_key == "tools:subagent:sub-1:3"
    assert emitted[0].payload["subagent_id"] == "sub-1"


def test_tool_finished_keeps_full_output_only_in_trace_observer(monkeypatch):
    from types import SimpleNamespace

    from agent.tools import events as tool_events

    protocol_events = []
    runtime_events = []
    monkeypatch.setattr(
        tool_events,
        "emit_agent_event",
        lambda **kwargs: protocol_events.append(kwargs),
    )

    class FakeObserver:
        enabled = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def emit(self, event):
            runtime_events.append(event)
            return True

    context = SimpleNamespace(
        run_id="run-trace-output",
        session_id="session-trace-output",
        turn_id=1,
        caller="main",
        agent_iteration=2,
        subagent_lineage=None,
        protocol_event_observer=None,
        observer=FakeObserver(),
        tool_batch_index=None,
    )
    full_search_output = "full search output" * 400

    tool_events.emit_tool_finished(
        context=context,
        tool_name="business_data_search",
        tool_call_id="call-search",
        status="completed",
        raw_output=full_search_output,
        error=None,
        elapsed_ms=15,
    )
    tool_events.emit_tool_finished(
        context=context,
        tool_name="read_file",
        tool_call_id="call-read",
        status="cancelled",
        raw_output="file output",
        error="cancelled",
        elapsed_ms=20,
    )
    search_protocol_payload = protocol_events[0]["payload"]
    read_protocol_payload = protocol_events[1]["payload"]
    search_trace_payload = runtime_events[0].payload
    read_trace_payload = runtime_events[1].payload

    assert len(search_protocol_payload["output_preview"]) == 4096
    assert search_protocol_payload["output_truncated"] is True
    assert search_protocol_payload["output_size"] == len(full_search_output.encode("utf-8"))
    assert "output_full" not in search_protocol_payload
    assert "output_full" not in read_protocol_payload
    assert search_trace_payload["output_full"] == full_search_output
    assert "output_full" not in read_trace_payload
    assert read_protocol_payload["status"] == "cancelled"
