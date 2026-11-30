# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""v3 fact write chain: projection, accumulation, writing and recovery."""

from __future__ import annotations

import json
from pathlib import Path
import threading
import time
from types import SimpleNamespace

from opentelemetry import context as otel_context

from integration.observability import (
    AgentRuntimeTrace,
    LLMRuntimeTrace,
    RuntimeEvent,
    RuntimeEventType,
    RuntimeRequestLabel,
    RuntimeStatus,
    ToolRuntimeTrace,
    ToolSpanKeys,
)
from integration.observability.facts.accumulator import RunAccumulator, compute_breakdown
from integration.observability.facts.failure import run_failure_category
from integration.observability.identity import bind_runtime_trace_identity, clear_runtime_trace_identity
from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.recovery import recover_interrupted_runs
from integration.observability.facts.schema import FactEvent, FailureCategory, sanitize_record
from integration.observability.facts.store import utc_day
from integration.observability.facts.writer import FactWriter, wait_until_idle

T0 = 1760000647580


def _writer(**overrides):
    options = {"detail_capacity": 1000, "summary_capacity": 100}
    options.update(overrides)
    return FactWriter(**options)


def _read(log_dir: Path, stem: str) -> list[dict]:
    lines = []
    for path in sorted(log_dir.glob("{}-*.jsonl".format(stem))):
        lines.extend(json.loads(line) for line in path.read_text(encoding="utf-8").splitlines())
    return lines


def _event(event_type, run_id, span_key, parent_key, ts, **payload):
    return RuntimeEvent(
        type=event_type,
        run_id=run_id,
        session_id="7f3a9b",
        turn_id=2,
        span_key=span_key,
        parent_key=parent_key,
        timestamp_ms=ts,
        payload=payload,
    )


def _sample_events(run_id: str, *, tool_category=None) -> list[RuntimeEvent]:
    """The design document's sample run: two iterations, two concurrent tools."""
    loop, it1, it2 = "agent_loop:main", "iteration:main:1", "iteration:main:2"
    batch = "tools:main:1"
    events = [
        _event(RuntimeEventType.AGENT_LOOP_STARTED, run_id, loop, "run:" + run_id, T0 + 60, caller="main"),
        _event(RuntimeEventType.AGENT_ITERATION_PREPARED, run_id, it1, loop, T0 + 60, iteration=1,
               llm_message_count=12, llm_input_chars=18640),
        _event(RuntimeEventType.LLM_STARTED, run_id, "llm:main:1", it1, T0 + 240, caller="main", model="gpt-4o"),
        _event(RuntimeEventType.LLM_FINISHED, run_id, "llm:main:1", it1, T0 + 2340, status="success",
               model="gpt-4o", model_provider="openai", duration_ms=2100, finish_reason="tool_calls",
               usage={"prompt_tokens": 1420, "completion_tokens": 400, "cache_hit_tokens": 0}),
        _event(RuntimeEventType.TOOL_BATCH_STARTED, run_id, batch, it1, T0 + 2380),
        _event(RuntimeEventType.TOOL_STARTED, run_id, "tool:main:1:web_search:a", batch, T0 + 2380,
               tool_name="web_search", input={"q": "x"}),
        _event(RuntimeEventType.TOOL_STARTED, run_id, "tool:main:1:search:b", batch, T0 + 2380,
               tool_name="business_data_search", input={}),
        _event(RuntimeEventType.TOOL_FINISHED, run_id, "tool:main:1:search:b", batch, T0 + 3580,
               tool_name="business_data_search", status="completed", elapsed_ms=1200, output_size=50),
        _event(RuntimeEventType.TOOL_FINISHED, run_id, "tool:main:1:web_search:a", batch, T0 + 4180,
               tool_name="web_search", status="completed", elapsed_ms=1800, output_size=2140,
               **({"tool_category": tool_category, "operation_key": "排产优化"} if tool_category else {})),
        _event(RuntimeEventType.AGENT_ITERATION_FINISHED, run_id, it1, loop, T0 + 4180, iteration=1,
               caller="main", status="success", total_ms=4120),
        # The engine starts iteration 2 when iteration 1 completes, so the gap
        # before its model call is message preparation (context building).
        _event(RuntimeEventType.AGENT_ITERATION_PREPARED, run_id, it2, loop, T0 + 4300, iteration=2,
               llm_message_count=16, llm_input_chars=20000),
        _event(RuntimeEventType.LLM_STARTED, run_id, "llm:main:2", it2, T0 + 4300, caller="main", model="gpt-4o"),
        _event(RuntimeEventType.LLM_FINISHED, run_id, "llm:main:2", it2, T0 + 5740, status="success",
               model="gpt-4o", model_provider="openai", duration_ms=1440, finish_reason="stop",
               usage={"prompt_tokens": 980, "completion_tokens": 260}),
        _event(RuntimeEventType.AGENT_ITERATION_FINISHED, run_id, it2, loop, T0 + 5760, iteration=2,
               caller="main", status="success", total_ms=1580),
        _event(RuntimeEventType.AGENT_LOOP_FINISHED, run_id, loop, "run:" + run_id, T0 + 5800, status="success"),
    ]
    return events


def _emit_sample_run(recorder: FactRecorder, run_id: str, *, tool_category=None) -> None:
    for event in _sample_events(run_id, tool_category=tool_category):
        assert recorder.emit(event) is True


def _start(recorder, run_id, **overrides):
    options = {
        "run_id": run_id,
        "session_id": "7f3a9b",
        "turn_id": 1,
        "workspace_id": "ws-alpha",
        "user_id": "user-a",
        "entry": "chat",
        "agent_mode": "thinking",
        "queued_ms": T0 - 500,
    }
    options.update(overrides)
    recorder.run_queued(**options)
    recorder.run_started(run_id=run_id, turn_id=2, start_ms=T0)


def test_breakdown_reproduces_the_design_sample():
    breakdown = compute_breakdown(
        start_ms=0,
        end_ms=6060,
        llm=[(240, 2340), (4320, 5760)],
        tool=[(2380, 4180), (2380, 3580)],
        context=[(60, 240), (4180, 4300)],
    )

    assert breakdown == {"llm_ms": 3540, "tool_ms": 1800, "context_ms": 300, "other_ms": 420}


def test_breakdown_gives_overlaps_to_the_higher_priority_segment():
    breakdown = compute_breakdown(start_ms=0, end_ms=100, llm=[(10, 50)], tool=[(30, 80)], context=[(0, 40)])

    assert breakdown == {"llm_ms": 40, "tool_ms": 30, "context_ms": 10, "other_ms": 20}
    assert sum(breakdown.values()) == 100


def test_recorder_writes_whitelisted_details_and_an_exact_summary(tmp_path):
    # The run manager binds the run's trace before recording (see the facts
    # facade); an active OTel span would take precedence, and the sample run
    # id is shared with other suites, so start clean.
    clear_runtime_trace_identity("run_9c2e1a")
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    token = otel_context.attach(otel_context.Context())
    try:
        bind_runtime_trace_identity("run_9c2e1a", trace_id="4bf92f3577b34da6a3ce929d0e0e4736")
    finally:
        otel_context.detach(token)
    _start(recorder, "run_9c2e1a")
    _emit_sample_run(recorder, "run_9c2e1a")
    recorder.run_ended(run_id="run_9c2e1a", status="completed", end_ms=T0 + 6060)
    assert wait_until_idle(writer)

    events = _read(tmp_path, "events")
    [summary] = _read(tmp_path, "runs")
    assert all(sanitize_record(record).error is None for record in events + [summary])
    assert {record["trace_id"] for record in events} == {"4bf92f3577b34da6a3ce929d0e0e4736"}
    assert [record["event"] for record in events].count(FactEvent.CONTEXT_ENDED) == 2
    iteration_one = next(r for r in events if r["event"] == FactEvent.ITERATION_ENDED and r["iteration"] == 1)
    tool = next(r for r in events if r["event"] == FactEvent.TOOL_ENDED and r["attrs"]["tool_name"] == "web_search")
    assert tool["parent_span_id"] == iteration_one["span_id"]
    assert tool["iteration"] == 1
    assert summary["breakdown"] == {"llm_ms": 3540, "tool_ms": 1800, "context_ms": 300, "other_ms": 420}
    assert summary["llm"] == {"calls": 2, "failures": 0, "tokens_input": 2400, "tokens_output": 660,
                              "tokens_cache_hit": 0}
    assert summary["tools"]["by_name"] == {
        "web_search": {"calls": 1, "failures": 0, "sum_ms": 1800},
        "business_data_search": {"calls": 1, "failures": 0, "sum_ms": 1200},
    }
    assert summary["iterations"] == 2
    assert (summary["user_id"], summary["entry"], summary["model"]) == ("user-a", "chat", "gpt-4o")
    assert summary["event_count"] == len(events)
    assert summary["complete"] is True
    assert "failure_category" not in summary


def test_solver_tools_collapse_to_one_name_and_keep_the_operation(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-solver")
    _emit_sample_run(recorder, "run-solver", tool_category="solver")
    recorder.run_ended(run_id="run-solver", status="completed", end_ms=T0 + 6060)
    assert wait_until_idle(writer)

    tool = next(r for r in _read(tmp_path, "events") if r["attrs"].get("operation"))
    assert tool["attrs"]["tool_name"] == "solve"
    assert tool["attrs"]["operation"] == "排产优化"
    assert "solve" in _read(tmp_path, "runs")[0]["tools"]["by_name"]


def test_runs_of_disabled_workspaces_are_not_recorded(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: None)
    _start(recorder, "run-off")

    assert recorder.emit(_event(RuntimeEventType.AGENT_LOOP_STARTED, "run-off", "agent_loop:main", None, T0)) is False
    recorder.run_ended(run_id="run-off", status="completed")
    assert wait_until_idle(writer)
    assert not list(tmp_path.iterdir())


def test_dropped_details_keep_the_summary_exact_but_incomplete(tmp_path):
    writer = _writer(detail_capacity=1)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    blocked = threading.Event()
    writer.submit_task(blocked.wait)
    _start(recorder, "run-full")
    _emit_sample_run(recorder, "run-full")
    recorder.run_ended(run_id="run-full", status="completed", end_ms=T0 + 6060)
    blocked.set()
    assert wait_until_idle(writer)

    [summary] = _read(tmp_path, "runs")
    assert summary["complete"] is False
    assert summary["llm"]["tokens_input"] == 2400
    assert summary["breakdown"]["llm_ms"] == 3540


def test_abandoned_runs_get_an_interrupted_summary(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-lost")
    recorder.abandon_run("run-lost")
    assert wait_until_idle(writer)

    [summary] = _read(tmp_path, "runs")
    assert summary["status"] == "error"
    assert summary["failure_category"] == FailureCategory.INTERRUPTED
    assert summary["complete"] is False
    assert recorder.is_recording("run-lost") is False


def test_awaiting_input_runs_end_without_a_failure_category(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-ask")
    recorder.run_ended(run_id="run-ask", status="awaiting_input", end_ms=T0 + 100)
    assert wait_until_idle(writer)

    [summary] = _read(tmp_path, "runs")
    assert summary["status"] == "awaiting_input"
    assert "failure_category" not in summary


def test_run_failure_category_follows_the_terminating_reason():
    def classify(status, cancel_reason=None, error_code=None, last=None):
        return run_failure_category(
            status=status,
            cancel_reason=cancel_reason,
            error_code=error_code,
            last_failed_unit_category=last,
        )

    assert classify("success") is None
    assert classify("cancelled", "user_requested") == FailureCategory.USER_CANCEL
    assert classify("cancelled", "task_cancelled") == FailureCategory.INTERNAL
    caller_cancels = (
        "user_stop", "disconnect", "a2a_cancel", "acp_cancel", "mcp_chat_request_cancelled", "sync_request_cancelled",
    )
    for caller_cancel in caller_cancels:
        assert classify("cancelled", caller_cancel) == FailureCategory.USER_CANCEL
    assert classify("cancelled", "runtime_cancelled") == FailureCategory.INTERNAL
    assert classify("cancelled", None) == FailureCategory.INTERNAL
    assert classify("cancelled", "mcp_chat_execution_timeout") == FailureCategory.RUN_TIMEOUT
    assert classify("cancelled", "service_shutdown") == FailureCategory.INTERRUPTED
    assert classify("error", "timeout", "MODEL_TIMEOUT") == FailureCategory.RUN_TIMEOUT
    assert classify("error", "admission_timeout") == FailureCategory.RUN_TIMEOUT
    assert classify("error", None, "MODEL_TIMEOUT") == FailureCategory.LLM_TIMEOUT
    assert classify("error", None, "INTERNAL_ERROR", FailureCategory.TOOL_ERROR) == FailureCategory.TOOL_ERROR
    assert classify("error", None, "INTERNAL_ERROR") == FailureCategory.INTERNAL


def test_nested_tools_stay_out_of_tool_statistics():
    accumulator = RunAccumulator(base={"run_id": "r"}, start_ms=0)
    parent = {"event": FactEvent.TOOL_ENDED, "span_id": "a" * 16, "parent_span_id": "f" * 16, "start_ms": 0,
              "end_ms": 50, "status": "success", "attrs": {"tool_name": "business_data_search"}}
    nested = {"event": FactEvent.TOOL_ENDED, "span_id": "b" * 16, "parent_span_id": "a" * 16, "start_ms": 5,
              "end_ms": 20, "status": "success", "attrs": {"tool_name": "hop_search"}}
    accumulator.add(nested)
    accumulator.add(parent)

    summary = accumulator.build_summary(end_ms=100, status="success", failure_category=None)
    assert summary["tools"]["calls"] == 1
    assert list(summary["tools"]["by_name"]) == ["business_data_search"]


def test_recovery_backfills_runs_left_without_a_summary(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-crashed")
    _emit_sample_run(recorder, "run-crashed")
    _start(recorder, "run-done")
    recorder.run_ended(run_id="run-done", status="completed", end_ms=T0 + 10)
    assert wait_until_idle(writer)

    written = []
    recovered = recover_interrupted_runs(
        log_dirs=[tmp_path],
        started_before_ms=T0 + 1,
        now_ms=T0 + 6000,
        write_summary=lambda log_dir, summary: written.append((log_dir, summary)),
    )

    assert recovered == 1
    [(log_dir, summary)] = written
    assert log_dir == tmp_path
    assert summary["run_id"] == "run-crashed"
    assert summary["failure_category"] == FailureCategory.INTERRUPTED
    assert summary["complete"] is False
    assert summary["llm"]["tokens_input"] == 2400
    assert utc_day(summary["end_ms"]) == utc_day(T0 + 5800)


def test_recovery_ignores_runs_started_by_the_current_process(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-live")
    assert wait_until_idle(writer)

    assert recover_interrupted_runs(
        log_dirs=[tmp_path], started_before_ms=T0, now_ms=T0 + 10, write_summary=lambda *_args: None
    ) == 0


def test_summary_reconciles_with_its_detail_lines(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-reconcile")
    _emit_sample_run(recorder, "run-reconcile")
    recorder.run_ended(run_id="run-reconcile", status="completed", end_ms=T0 + 6060)
    assert wait_until_idle(writer)

    events = _read(tmp_path, "events")
    [summary] = _read(tmp_path, "runs")
    llm = [record for record in events if record["event"] == FactEvent.LLM_ENDED]
    tools = [record for record in events if record["event"] == FactEvent.TOOL_ENDED]
    assert summary["llm"]["calls"] == len(llm)
    assert summary["llm"]["tokens_input"] == sum(record["attrs"].get("tokens_input", 0) for record in llm)
    assert summary["llm"]["tokens_output"] == sum(record["attrs"].get("tokens_output", 0) for record in llm)
    assert summary["tools"]["calls"] == len(tools)
    assert sum(item["sum_ms"] for item in summary["tools"]["by_name"].values()) == sum(
        record["duration_ms"] for record in tools
    )
    assert summary["iterations"] == sum(record["event"] == FactEvent.ITERATION_ENDED for record in events)
    assert summary["event_count"] == len(events)
    assert sum(summary["breakdown"].values()) == summary["duration_ms"]


def test_runs_crossing_midnight_split_details_and_summary_by_end_day(tmp_path):
    before_midnight = 1760140799000  # 23:59:59 UTC
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    recorder.run_queued(
        run_id="run-midnight",
        session_id="7f3a9b",
        turn_id=1,
        workspace_id="ws-alpha",
        user_id="user-a",
        entry="chat",
        queued_ms=before_midnight - 100,
    )
    recorder.run_started(run_id="run-midnight", start_ms=before_midnight)
    recorder.run_ended(run_id="run-midnight", status="completed", end_ms=before_midnight + 3000)
    assert wait_until_idle(writer)

    first_day, next_day = utc_day(before_midnight), utc_day(before_midnight + 3000)
    assert first_day != next_day
    started = json.loads((tmp_path / "events-{}.jsonl".format(first_day)).read_text(encoding="utf-8"))
    [summary] = _read(tmp_path, "runs")
    assert started["event"] == FactEvent.RUN_STARTED
    assert (tmp_path / "runs-{}.jsonl".format(next_day)).exists()
    assert (summary["start_ms"], summary["duration_ms"]) == (before_midnight, 3000)


USAGE = {"prompt_tokens": 100, "completion_tokens": 10, "cache_hit_tokens": 0}


def _facade_run(tmp_path, run_id):
    """A recorder fed by the real trace facades, as the runtime wires it."""
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, run_id)
    observer = SimpleNamespace(enabled=True, emit=recorder.emit)
    return writer, recorder, observer


def _loop(observer, run_id, caller, **kwargs):
    trace = AgentRuntimeTrace(observer=observer, run_id=run_id, session_id="7f3a9b", turn_id=2, caller=caller, **kwargs)
    trace.agent_loop_started(agent_mode="thinking")
    trace.iteration_prepared(
        iteration=1, purpose="answer", agent_mode="thinking", prompt_build_ms=0, system_prompt_chars=0,
        sliding_window_applied=False, llm_message_count=2, llm_input_chars=100, tools_count=0,
    )
    return trace


def _model_call(trace):
    trace.llm_started(iteration=1, messages=[], tools=None, model="model-demo")
    trace.llm_finished(
        iteration=1, usage=USAGE, prompt_text="", completion_text="", model="model-demo", model_provider="openai",
    )


def _finish(writer, recorder, run_id, status="completed"):
    recorder.run_ended(run_id=run_id, status=status)
    assert wait_until_idle(writer)


def test_model_calls_of_subagents_tools_and_reasoning_summaries_count_toward_the_run(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-callers")
    main = _loop(observer, "run-callers", "main")
    subagent = _loop(observer, "run-callers", "subagent", lineage={"subagent_id": "sub-1"})
    # Graph search runs its own model loop inside the business_data_search tool.
    graph = _loop(observer, "run-callers", "graph:0a1b2c3d4e")
    for trace in (main, subagent, graph):
        _model_call(trace)
    summary_trace = LLMRuntimeTrace(
        observer=observer, run_id="run-callers", session_id="7f3a9b", turn_id=2,
        span_key="reasoning_summary:block-1", parent_key=main.iteration_span_key(1),
        request_label=RuntimeRequestLabel.REASONING_SUMMARY,
    )
    summary_trace.started(model="model-demo")
    summary_trace.finished(usage=USAGE, prompt_text="", completion_text="")
    for trace in (graph, subagent, main):
        trace.agent_loop_finished()
    _finish(writer, recorder, "run-callers")

    callers = sorted(r["attrs"]["caller"] for r in _read(tmp_path, "events") if r["event"] == FactEvent.LLM_ENDED)
    [summary] = _read(tmp_path, "runs")
    assert callers == ["auxiliary", "main", "subagent", "tool"]
    assert summary["llm"]["calls"] == 4
    assert (summary["llm"]["tokens_input"], summary["llm"]["tokens_output"]) == (400, 40)


def test_tools_of_an_indexed_batch_belong_to_their_iteration(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-batches")
    main = _loop(observer, "run-batches", "main")
    _model_call(main)
    tools = ToolRuntimeTrace(observer=observer, run_id="run-batches", session_id="7f3a9b", turn_id=2)
    # Concurrent tool calls carry their batch index; no batch.started announces the key.
    keys = ToolSpanKeys.of(caller="main", iteration=1, batch_index=0)
    span_key = keys.tool_key("web_search", "call-a")
    tools.started(span_key=span_key, parent_key=keys.batch_key, payload={"tool_name": "web_search"})
    tools.finished(span_key=span_key, parent_key=keys.batch_key,
                   payload={"tool_name": "web_search", "status": "completed", "elapsed_ms": 5})
    main.agent_loop_finished()
    _finish(writer, recorder, "run-batches")

    events = _read(tmp_path, "events")
    # The model call hangs under the iteration span; the tool must join it.
    [llm] = [r for r in events if r["event"] == FactEvent.LLM_ENDED]
    [tool] = [r for r in events if r["event"] == FactEvent.TOOL_ENDED]
    assert (tool["parent_span_id"], tool["iteration"]) == (llm["parent_span_id"], 1)


def test_a_cancelled_model_call_is_cancelled_not_failed(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-llm-cancel")
    main = _loop(observer, "run-llm-cancel", "main")
    main.llm_started(iteration=1, messages=[], tools=None, model="model-demo")
    main.llm_failed(iteration=1, status=RuntimeStatus.ERROR, error_type="WorkflowCancelledError")
    main.agent_loop_finished(RuntimeStatus.CANCELLED)
    recorder.run_ended(run_id="run-llm-cancel", status="cancelled", cancel_reason="user_requested")
    assert wait_until_idle(writer)

    [llm] = [r for r in _read(tmp_path, "events") if r["event"] == FactEvent.LLM_ENDED]
    [summary] = _read(tmp_path, "runs")
    assert llm["status"] == "cancelled"
    assert "failure_category" not in llm
    assert (summary["status"], summary["failure_category"]) == ("cancelled", FailureCategory.USER_CANCEL)


def test_a_loop_that_fails_without_a_failed_unit_is_an_internal_failure(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-loop-error")
    main = _loop(observer, "run-loop-error", "main")
    _model_call(main)
    main.agent_loop_finished(RuntimeStatus.ERROR)
    _finish(writer, recorder, "run-loop-error", status="failed")

    [loop] = [r for r in _read(tmp_path, "events") if r["event"] == FactEvent.LOOP_ENDED]
    [summary] = _read(tmp_path, "runs")
    assert (loop["status"], loop["failure_category"]) == ("error", FailureCategory.INTERNAL)
    assert (summary["status"], summary["failure_category"]) == ("error", FailureCategory.INTERNAL)


def test_a_model_call_cut_by_a_timeout_keeps_its_time_and_iteration(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-cut")
    main = _loop(observer, "run-cut", "main")
    # The run times out while the model is still answering: no end event comes.
    main.llm_started(iteration=1, messages=[], tools=None, model="model-demo")
    end_ms = int(time.time() * 1000) + 50
    recorder.run_ended(run_id="run-cut", status="cancelled", cancel_reason="timeout", end_ms=end_ms)
    assert wait_until_idle(writer)

    events = _read(tmp_path, "events")
    [summary] = _read(tmp_path, "runs")
    [llm] = [r for r in events if r["event"] == FactEvent.LLM_ENDED]
    assert (llm["status"], llm["attrs"]["model"], llm["end_ms"]) == ("cancelled", "model-demo", end_ms)
    assert summary["llm"]["calls"] == 1
    assert summary["breakdown"]["llm_ms"] > 0
    assert summary["iterations"] == 1
    assert [r["event"] for r in events].count(FactEvent.LOOP_ENDED) == 1
    assert (summary["status"], summary["failure_category"]) == ("cancelled", FailureCategory.RUN_TIMEOUT)


def test_only_the_main_agent_iterations_count_toward_the_run(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-iterations")
    main = _loop(observer, "run-iterations", "main")
    subagent = _loop(observer, "run-iterations", "subagent", lineage={"subagent_id": "sub-1"})
    for trace in (subagent, main):
        _model_call(trace)
        trace.iteration_finished(
            iteration=1, status="success", prompt_build_ms=0, llm_stream_ms=0, llm_wall_ms=0, tools_window_ms=0,
            tools_overlap_llm_ms=0, tools_after_llm_ms=0, tool_calls_count=0, tool_names=[], total_ms=0,
        )
        trace.agent_loop_finished()
    _finish(writer, recorder, "run-iterations")

    [summary] = _read(tmp_path, "runs")
    callers = sorted(r["attrs"]["caller"] for r in _read(tmp_path, "events") if r["event"] == FactEvent.ITERATION_ENDED)
    assert callers == ["main", "subagent"]
    assert summary["iterations"] == 1


def test_recovery_keeps_the_outcome_of_a_run_whose_end_is_on_disk(tmp_path):
    writer = _writer(summary_capacity=1)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-ended")
    recorder.run_ended(run_id="run-ended", status="completed", end_ms=T0 + 900)
    assert wait_until_idle(writer)
    # Lose the summary line, as a crash between the two writes would.
    for path in tmp_path.glob("runs-*"):
        path.unlink()

    written = []
    recover_interrupted_runs(
        log_dirs=[tmp_path], started_before_ms=T0 + 1, now_ms=T0 + 6000,
        write_summary=lambda log_dir, summary: written.append(summary),
    )

    [summary] = written
    assert (summary["status"], summary["end_ms"], summary["complete"]) == ("success", T0 + 900, False)
    assert "failure_category" not in summary


def test_a_cancelled_loop_ends_its_model_call_and_iteration_with_it(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-loop-cut")
    main = _loop(observer, "run-loop-cut", "main")
    main.llm_started(iteration=1, messages=[], tools=None, model="model-demo")
    time.sleep(0.02)
    # The engine reports only the loop's cancellation; the call and iteration stay open.
    main.agent_loop_finished(RuntimeStatus.CANCELLED)
    time.sleep(0.02)
    recorder.run_ended(run_id="run-loop-cut", status="cancelled", cancel_reason="user_stop")
    assert wait_until_idle(writer)

    events = _read(tmp_path, "events")
    [loop] = [r for r in events if r["event"] == FactEvent.LOOP_ENDED]
    [iteration] = [r for r in events if r["event"] == FactEvent.ITERATION_ENDED]
    [llm] = [r for r in events if r["event"] == FactEvent.LLM_ENDED]
    [summary] = _read(tmp_path, "runs")
    assert loop["attrs"]["iterations"] == 1
    assert llm["end_ms"] == iteration["end_ms"] == loop["end_ms"]
    assert (llm["status"], "failure_category" in llm) == ("cancelled", False)
    order = [r["event"] for r in events]
    assert order.index(FactEvent.LLM_ENDED) < order.index(FactEvent.LOOP_ENDED)
    assert summary["llm"]["failures"] == 0
    assert (summary["status"], summary["failure_category"]) == ("cancelled", FailureCategory.USER_CANCEL)


def test_events_arriving_after_the_run_closed_are_dropped(tmp_path):
    writer, recorder, observer = _facade_run(tmp_path, "run-late")
    main = _loop(observer, "run-late", "main")
    state = recorder._runs["run-late"]  # pylint: disable=protected-access
    _finish(writer, recorder, "run-late", status="failed")

    # Another thread picked the state before it was closed and emits now.
    with state.lock:
        assert state.closed is True
    main.agent_loop_finished(RuntimeStatus.ERROR)
    assert wait_until_idle(writer)

    events = [r["event"] for r in _read(tmp_path, "events")]
    assert events[-1] == FactEvent.RUN_ENDED
    assert events.count(FactEvent.LOOP_ENDED) == 1


def _reasoning_summary(observer, run_id, span_key):
    trace = LLMRuntimeTrace(
        observer=observer, run_id=run_id, session_id="7f3a9b", turn_id=2, span_key=span_key,
        parent_key="run:{}".format(run_id), request_label=RuntimeRequestLabel.REASONING_SUMMARY,
    )
    trace.started(model="model-demo")
    return trace


def test_a_model_call_that_outlives_its_run_counts_toward_process_metrics_only(tmp_path, monkeypatch):
    from integration.observability.facts import recorder as recorder_module

    metrics = []
    monkeypatch.setattr(
        recorder_module, "record_llm_metrics",
        lambda record, *, scope: metrics.append((scope, record["status"], record["attrs"].get("tokens_input"))),
    )
    writer, recorder, observer = _facade_run(tmp_path, "run-late")
    # The last round's reasoning summary is not awaited: the run ends first.
    late = _reasoning_summary(observer, "run-late", "reasoning_summary:last")
    _finish(writer, recorder, "run-late")
    late.finished(usage=USAGE, prompt_text="", completion_text="")
    late.finished(usage=USAGE, prompt_text="", completion_text="")  # a repeated end counts once

    [summary] = _read(tmp_path, "runs")
    assert summary["llm"]["calls"] == 0
    assert metrics == [("background", "success", USAGE["prompt_tokens"])]


def test_a_model_call_cut_by_its_run_is_counted_once(tmp_path, monkeypatch):
    from integration.observability.facts import recorder as recorder_module

    metrics = []
    monkeypatch.setattr(
        recorder_module, "record_llm_metrics", lambda record, *, scope: metrics.append((scope, record["status"])),
    )
    writer, recorder, observer = _facade_run(tmp_path, "run-cut")
    late = _reasoning_summary(observer, "run-cut", "reasoning_summary:cut")
    _finish(writer, recorder, "run-cut", status="cancelled")
    late.finished(usage=USAGE, prompt_text="", completion_text="")

    [summary] = _read(tmp_path, "runs")
    assert summary["llm"]["calls"] == 1
    assert metrics == [("run", "cancelled")]


def test_a_summary_whose_details_failed_to_reach_disk_is_incomplete(tmp_path, monkeypatch):
    from integration.observability.facts import writer as writer_module

    warnings = []
    monkeypatch.setattr(writer_module, "logger", SimpleNamespace(
        warning=lambda *args, **kwargs: warnings.append(args), debug=lambda *args, **kwargs: None,
    ))
    end_ms = 1760054400000
    # A directory in place of the day's detail file makes every detail write fail.
    (tmp_path / "events-2025-10-10.jsonl").mkdir()
    writer = _writer()
    for index in range(2):
        writer.submit(tmp_path, {"schema_version": 3, "record": "event", "run_id": "run-a", "end_ms": end_ms + index},
                      summary=False)
        assert wait_until_idle(writer)
    writer.submit(tmp_path, {"schema_version": 3, "record": "run", "run_id": "run-a", "end_ms": end_ms,
                             "complete": True}, summary=True)
    writer.submit(tmp_path, {"schema_version": 3, "record": "run", "run_id": "run-b", "end_ms": end_ms,
                             "complete": True}, summary=True)
    assert wait_until_idle(writer)
    writer.close()

    assert {summary["run_id"]: summary["complete"] for summary in _read(tmp_path, "runs")} == {
        "run-a": False, "run-b": True,
    }
    assert len(warnings) == 1, "repeated failures of one directory are reported once a minute"


def test_recovery_continues_past_a_workspace_it_cannot_write(tmp_path):
    directories = [tmp_path / "broken", tmp_path / "healthy"]
    for directory in directories:
        directory.mkdir()
        writer = _writer()
        recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace, directory=directory: directory)
        _start(recorder, "run-{}".format(directory.name))
        _emit_sample_run(recorder, "run-{}".format(directory.name))
        assert wait_until_idle(writer)

    written = []

    def write_summary(log_dir, summary):
        if log_dir == directories[0]:
            raise OSError(28, "No space left on device")
        written.append(summary["run_id"])

    recovered = recover_interrupted_runs(
        log_dirs=directories, started_before_ms=T0 + 1, now_ms=T0 + 6000, write_summary=write_summary,
    )

    assert (recovered, written) == (1, ["run-healthy"])


def test_a_direct_execution_preflight_failure_keeps_its_error_code(tmp_path):
    from integration.observability import DirectExecutionRuntimeTrace

    writer, recorder, observer = _facade_run(tmp_path, "run-preflight")
    trace = DirectExecutionRuntimeTrace(observer=observer, run_id="run-preflight", session_id="7f3a9b", turn_id=2)
    trace.start_loop(ontology_id="knowledge_package_demo", operation_key="run")
    trace.record_preflight_failure(message="script missing", error_code="SCRIPT_NOT_FOUND")
    _finish(writer, recorder, "run-preflight", status="failed")

    [tool] = [record for record in _read(tmp_path, "events") if record["event"] == FactEvent.TOOL_ENDED]
    assert (tool["status"], tool["attrs"]["error_code"]) == ("error", "SCRIPT_NOT_FOUND")


def test_identities_recreated_by_late_events_stay_bounded(monkeypatch):
    from integration.observability import identity

    monkeypatch.setattr(identity, "_MAX_LATE_IDENTITIES", 2)
    runs = ["run-late-{}".format(index) for index in range(3)]
    first = []
    for run_id in runs:
        bind_runtime_trace_identity(run_id, trace_id="4bf92f3577b34da6a3ce929d0e0e4736")
        clear_runtime_trace_identity(run_id)
        first.append(identity.resolve_runtime_identity(run_id, span_key="llm:late"))  # e.g. a reasoning summary

    # A run's late events keep sharing one identity; the oldest one beyond the
    # bound was dropped, so its next late event starts another trace.
    assert identity.resolve_runtime_identity(runs[2], span_key="llm:late") == first[2]
    assert identity.resolve_runtime_identity(runs[1], span_key="llm:late") == first[1]
    assert identity.resolve_runtime_identity(runs[0], span_key="llm:late")[0] != first[0][0]
    for run_id in runs:
        clear_runtime_trace_identity(run_id)


def test_recovery_skips_a_run_whose_lines_are_malformed(tmp_path):
    writer = _writer()
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: tmp_path)
    _start(recorder, "run-good")
    _emit_sample_run(recorder, "run-good")
    assert wait_until_idle(writer)
    [events_file] = tmp_path.glob("events-*.jsonl")
    with events_file.open("a", encoding="utf-8") as stream:
        stream.write(json.dumps({"schema_version": 3, "record": "event", "event": FactEvent.RUN_STARTED,
                                 "run_id": "run-damaged", "start_ms": "abc", "end_ms": T0}) + "\n")

    written = []
    recovered = recover_interrupted_runs(
        log_dirs=[tmp_path], started_before_ms=T0 + 1, now_ms=T0 + 6000,
        write_summary=lambda _log_dir, summary: written.append(summary["run_id"]),
    )

    assert (recovered, written) == (1, ["run-good"])
