# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""End-to-end continuation coverage for bound business-data operations."""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass, field
from typing import Any, Dict, Optional, Set

import pytest

from agent.argument_continuation import ArgumentContinuation
from agent.runtime.contracts import RuntimeInvocationContext, RuntimeResult
from agent.runtime.service import AsyncExecutionService
from agent.script_execution_references import refresh_reference_index
from agent.tools.base import ToolCaller, ToolContext, ToolInvocation, ToolOutcome
from agent.tools.executor import aexecute_tool_batch
from agent.tools.request_user_interaction import RequestUserInteractionTool
from config import AgentConfig
from internal_access import internal


ONTOLOGY_ID = "knowledge_package_demo"
OPERATION = "business_data_search.query"
LOOKUP_OPERATION = "business_data_search.lookup_values"
SCOPE = {
    "workspace_id": "workspace_demo",
    "user_id": "operator_a",
    "session_id": "session_demo",
    "ontology_id": ONTOLOGY_ID,
    "ontology_version": "1.0.0",
    "content_revision": "sha256:" + "0" * 64,
}
QUERY_ARGS = {
    "ontology_id": ONTOLOGY_ID,
    "entity": "synthetic_entity",
    "action": "query",
    "query": "Return the synthetic record.",
}
_DEFAULT_QUERY_ARGUMENTS = object()


def _recorder(*, reference=None, source=None, response=None):
    saved = []
    recorder = ArgumentContinuation.prepare(
        scope=SCOPE,
        query="继续" if reference else "查询合成记录前请确认",
        reference=reference,
        source=source,
        response=response,
        response_label="继续" if reference else None,
        save=lambda value: saved.append(value),
    )
    return recorder, saved


def _context(recorder, *, bindings=None):
    return ToolContext(
        memory_manager=None,
        messages=[{"role": "user", "content": "查询合成记录"}],
        run_id="run_demo",
        session_id="session_demo",
        turn_id=1,
        agent_config=AgentConfig(
            llm_connection_max_retries=3,
            main_agent_max_iterations=50,
            sub_agent_max_iterations=5,
            sub_agent_max_concurrency=4,
            sub_agent_max_depth=2,
            parallel_default_max_workers=10,
            context_max_rounds=10,
        ),
        caller="main",
        workspace_id="workspace_demo",
        user_id="operator_a",
        selected_ontology_id=ONTOLOGY_ID,
        selected_ontology_version="1.0.0",
        argument_continuation=recorder,
        preflight_ontology_operation_bindings=bindings if bindings is not None else {
            OPERATION: {"kind": "tool", "tool_name": "business_data_search", "action": "query"},
            LOOKUP_OPERATION: {
                "kind": "tool", "tool_name": "business_data_search", "action": "lookup_values",
            },
        },
    )


def _confirmed_recorder(*, target=OPERATION, proposed_arguments=_DEFAULT_QUERY_ARGUMENTS):
    source, _saved = _recorder()
    args = {
        "type": "approval",
        "prompt": "是否继续查询？",
        "continuation_target": target,
    }
    if proposed_arguments is _DEFAULT_QUERY_ARGUMENTS:
        proposed_arguments = QUERY_ARGS
    if proposed_arguments is not None:
        args["continuation_arguments"] = proposed_arguments
    outcome = RequestUserInteractionTool().execute(
        args=args,
        context=_context(source),
        tool_call_id="interaction_call",
    )
    assert outcome.terminal is True
    source.close()
    resumed, _saved = _recorder(
        reference={"mode": "interaction", "source_run_id": "source_run"},
        source=source.snapshot(),
        response={"type": "approval", "value": True},
    )
    assert resumed.snapshot()["required_operations"] == [target]
    return resumed


@dataclass(frozen=True)
class _BusinessTool:
    content: str
    calls: list = field(default_factory=list)
    name: str = "business_data_search"
    schema: Dict[str, Any] = field(default_factory=lambda: {
        "type": "function",
        "function": {
            "name": "business_data_search",
            "description": "Synthetic business query.",
            "parameters": {
                "type": "object",
                "additionalProperties": False,
                "required": ["ontology_id", "entity", "query"],
                "properties": {
                    "ontology_id": {"type": "string"},
                    "entity": {"type": "string"},
                    "action": {"type": "string", "enum": ["query", "lookup_values"]},
                    "query": {"type": "string"},
                    "value_inputs": {"type": "array"},
                },
            },
        },
    })
    allowed_callers: Set[ToolCaller] = field(default_factory=lambda: {"main"})
    concurrency_safe: bool = True
    max_parallelism: Optional[int] = 1
    category: str = "business_data_search"

    async def aexecute(self, *, args, context, tool_call_id=None, event_emitter=None):
        del context, event_emitter
        self.calls.append({"args": dict(args), "tool_call_id": tool_call_id})
        return ToolOutcome(content=self.content)


def _execute(monkeypatch, recorder, content, *, args=None):
    from agent.tools import registry

    tool = _BusinessTool(content=content)
    monkeypatch.setitem(registry.TOOL_SPECS, "business_data_search", tool)
    context = _context(recorder)
    result = asyncio.run(aexecute_tool_batch([
        ToolInvocation(id="query_call", name="business_data_search", arguments=dict(args or QUERY_ARGS)),
    ], context))
    return result, tool


@pytest.mark.parametrize(
    ("provider", "expected_operations"),
    [
        ("api_gateway", {OPERATION, LOOKUP_OPERATION}),
        ("nl2sql_http", {OPERATION, LOOKUP_OPERATION}),
        ("nl2sql_template", {OPERATION, LOOKUP_OPERATION}),
        ("mindsdb", {OPERATION, LOOKUP_OPERATION}),
        ("dataagent", {OPERATION, LOOKUP_OPERATION}),
        ("neo4j", {OPERATION}),
        ("hugegraph", {OPERATION}),
    ],
)
def test_preflight_registers_provider_supported_business_operations(
    monkeypatch, provider, expected_operations
):
    import agent.runtime.preflight as preflight

    monkeypatch.setattr(
        "agent.tools.business_data.ontology_sources_store.get_ontology_data_source_binding_summary",
        lambda *_args, **_kwargs: {"mode": "direct_provider", "provider": provider},
    )
    bindings = internal(preflight).operation_bindings(
        workspace_id="workspace_demo",
        ontology_id=ONTOLOGY_ID,
        script_bindings={"calculate": {}},
    )
    assert bindings["calculate"]["kind"] == "script"
    assert set(bindings) == {"calculate", *expected_operations}
    for operation in expected_operations:
        assert bindings[operation] == {
            "kind": "tool",
            "tool_name": "business_data_search",
            "action": operation.rsplit(".", 1)[-1],
        }


def test_preflight_without_data_source_preserves_script_bindings(monkeypatch):
    import agent.runtime.preflight as preflight

    monkeypatch.setattr(
        "agent.tools.business_data.ontology_sources_store.get_ontology_data_source_binding_summary",
        lambda *_args, **_kwargs: {},
    )
    bindings = internal(preflight).operation_bindings(
        workspace_id="workspace_demo",
        ontology_id=ONTOLOGY_ID,
        script_bindings={"calculate": {}},
    )
    assert bindings == {
        "calculate": {
            "kind": "script",
            "tool_name": "execute_script",
            "operation_key": "calculate",
        }
    }


def test_invalid_target_is_rejected_before_interaction_is_persisted():
    recorder, _saved = _recorder()
    outcome = RequestUserInteractionTool().execute(
        args={"type": "approval", "prompt": "是否继续？", "continuation_target": "invented_query"},
        context=_context(recorder, bindings={}),
        tool_call_id="interaction_call",
    )
    assert outcome.terminal is False
    assert "INVALID_CONTINUATION_TARGET" in outcome.content
    assert "interaction_id" not in recorder.snapshot()


def test_preflight_data_source_failure_does_not_block_script_bindings(monkeypatch):
    import agent.runtime.preflight as preflight

    def fail_summary(*_args, **_kwargs):
        raise RuntimeError("synthetic decryption failure")

    monkeypatch.setattr(
        "agent.tools.business_data.ontology_sources_store.get_ontology_data_source_binding_summary",
        fail_summary,
    )
    bindings = internal(preflight).operation_bindings(
        workspace_id="workspace_demo",
        ontology_id=ONTOLOGY_ID,
        script_bindings={"calculate": {}},
    )
    assert set(bindings) == {"calculate"}


def test_single_script_target_is_inferred_when_business_operations_are_also_bound():
    recorder, _saved = _recorder()
    bindings = {
        "calculate": {"kind": "script", "tool_name": "execute_script"},
        OPERATION: {"kind": "tool", "tool_name": "business_data_search", "action": "query"},
        LOOKUP_OPERATION: {
            "kind": "tool", "tool_name": "business_data_search", "action": "lookup_values",
        },
    }
    outcome = RequestUserInteractionTool().execute(
        args={"type": "approval", "prompt": "Confirm the calculation."},
        context=_context(recorder, bindings=bindings),
        tool_call_id="interaction_call",
    )
    assert outcome.terminal is True
    assert recorder.snapshot()["interaction_target"] == "calculate"


@pytest.mark.parametrize("interaction_type", ["approval", "single_choice"])
@pytest.mark.parametrize("bindings", [{}, {
    OPERATION: {"kind": "tool", "tool_name": "business_data_search", "action": "query"},
    LOOKUP_OPERATION: {
        "kind": "tool", "tool_name": "business_data_search", "action": "lookup_values",
    },
}])
def test_execution_confirmation_without_unambiguous_target_is_rejected(
    interaction_type, bindings
):
    recorder, _saved = _recorder()
    args = {"type": interaction_type, "prompt": "是否继续？"}
    if interaction_type == "single_choice":
        args["options"] = [{"id": "recent", "label": "最近记录", "value": "recent"}]
    outcome = RequestUserInteractionTool().execute(
        args=args,
        context=_context(recorder, bindings=bindings),
        tool_call_id="interaction_call",
    )
    assert outcome.terminal is False
    assert "MISSING_CONTINUATION_TARGET" in outcome.content
    assert "interaction_id" not in recorder.snapshot()


def test_tool_confirmation_without_arguments_is_rejected_before_persistence():
    recorder, _saved = _recorder()
    outcome = RequestUserInteractionTool().execute(
        args={
            "type": "approval",
            "prompt": "Confirm the query.",
            "continuation_target": OPERATION,
        },
        context=_context(recorder),
        tool_call_id="interaction_call",
    )
    assert outcome.terminal is False
    assert "MISSING_CONTINUATION_ARGUMENTS" in outcome.content
    assert "interaction_id" not in recorder.snapshot()


def test_graph_provider_does_not_offer_unsupported_value_lookup_target(monkeypatch):
    import agent.runtime.preflight as preflight

    monkeypatch.setattr(
        "agent.tools.business_data.ontology_sources_store.get_ontology_data_source_binding_summary",
        lambda *_args, **_kwargs: {"mode": "direct_provider", "provider": "neo4j"},
    )
    bindings = internal(preflight).operation_bindings(
        workspace_id="workspace_demo",
        ontology_id=ONTOLOGY_ID,
        script_bindings={},
    )
    recorder, _saved = _recorder()
    outcome = RequestUserInteractionTool().execute(
        args={
            "type": "approval",
            "prompt": "是否继续？",
            "continuation_target": LOOKUP_OPERATION,
        },
        context=_context(recorder, bindings=bindings),
        tool_call_id="interaction_call",
    )
    assert outcome.terminal is False
    assert "INVALID_CONTINUATION_TARGET" in outcome.content
    assert LOOKUP_OPERATION not in bindings
    assert "interaction_id" not in recorder.snapshot()


def test_confirmed_business_query_succeeds_and_satisfies_required_operation(monkeypatch):
    recorder = _confirmed_recorder()
    result, tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"success": True, "records": [{"synthetic_id": "item_0001"}]}),
    )
    call = recorder.snapshot()["calls"][0]
    assert result.messages[0]["name"] == "business_data_search"
    assert len(tool.calls) == 1
    assert call["operation_key"] == OPERATION
    assert call["operation_kind"] == "tool"
    assert call["state"] == "succeeded"
    evidence_records = recorder.snapshot()["evidence"]["records"]
    assert evidence_records.count({"synthetic_id": "item0001"}) == 1
    assert recorder.has_pending_execution() is False

    finalized = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        RuntimeInvocationContext(
            run_id="run_demo", session_id="session_demo", turn_id=2,
            workspace_id="workspace_demo", username="operator_a", query="继续",
            argument_continuation=recorder,
        ),
        RuntimeResult(status="completed", content="查询完成"),
    ))
    assert finalized.status == "completed"


def test_repeated_confirmed_business_query_reuses_success_without_provider_call(monkeypatch):
    recorder = _confirmed_recorder()
    _first, first_tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"success": True, "records": [{"synthetic_id": "item_0001"}]}),
    )
    assert len(first_tool.calls) == 1
    evidence_before_replay = recorder.snapshot()["evidence"]["records"]

    second, second_tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"success": True, "records": [{"synthetic_id": "unexpected"}]}),
    )
    assert second.messages[0]["name"] == "business_data_search"
    assert second_tool.calls == []
    assert len(recorder.snapshot()["calls"]) == 1
    assert recorder.snapshot()["calls"][0]["state"] == "succeeded"
    assert recorder.snapshot()["evidence"]["records"] == evidence_before_replay


def test_large_confirmed_query_result_keeps_checkpoint_available(monkeypatch):
    recorder = _confirmed_recorder()
    records = [
        {"synthetic_id": "item_{}".format(index), "value": "x" * 4096}
        for index in range(100)
    ]
    _result, tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"success": True, "records": records}),
    )
    snapshot = recorder.snapshot()
    assert len(tool.calls) == 1
    assert snapshot["calls"][0]["state"] == "succeeded"
    assert "result" not in snapshot["calls"][0]
    assert snapshot.get("unavailable") is not True
    assert snapshot.get("error") != "continuation_source_missing"
    assert len(json.dumps(snapshot).encode("utf-8")) < 256 * 1024


def test_succeeded_business_operation_does_not_mask_later_script_failure(monkeypatch):
    recorder = _confirmed_recorder()
    _execute(monkeypatch, recorder, json.dumps({"success": True, "records": []}))
    recorder.record_validation_failure("calculate", [{"code": "required", "path": "arguments.value"}])

    finalized = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        RuntimeInvocationContext(
            run_id="run_demo", session_id="session_demo", turn_id=2,
            workspace_id="workspace_demo", username="operator_a", query="continue",
            argument_continuation=recorder,
        ),
        RuntimeResult(status="completed", content="incorrectly claimed success"),
    ))
    assert finalized.status == "failed"
    assert finalized.error.error_code == "SCRIPT_CONTINUATION_INCOMPLETE"


def test_confirmed_value_lookup_succeeds_and_satisfies_required_operation(monkeypatch):
    lookup_args = {
        **QUERY_ARGS,
        "action": "lookup_values",
        "value_inputs": [{"field_key": "status", "values": ["synthetic"]}],
    }
    recorder = _confirmed_recorder(
        target=LOOKUP_OPERATION,
        proposed_arguments=lookup_args,
    )
    _result, tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({
            "status": "completed",
            "value_results": [{"field_key": "status", "values": ["synthetic"]}],
            "errors": [],
        }),
        args=lookup_args,
    )
    call = recorder.snapshot()["calls"][0]
    assert len(tool.calls) == 1
    assert call["operation_key"] == LOOKUP_OPERATION
    assert call["operation_kind"] == "tool"
    assert call["state"] == "succeeded"
    assert recorder.has_pending_execution() is False


def test_unconfirmed_business_query_keeps_existing_evidence_only_behavior(monkeypatch):
    recorder, _saved = _recorder()
    _result, tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"success": True, "records": [{"synthetic_id": "item_0001"}]}),
    )
    snapshot = recorder.snapshot()
    assert len(tool.calls) == 1
    assert snapshot["calls"] == []
    assert snapshot["evidence"]["records"]
    assert recorder.has_pending_execution() is False


@pytest.mark.parametrize("content", [
    json.dumps({"status": "failed", "errors": [{"code": "SYNTHETIC_FAILURE"}]}),
    json.dumps({"status": "partial", "value_results": [{}], "errors": [{}]}),
])
def test_failed_or_partial_query_does_not_satisfy_required_operation(monkeypatch, content):
    recorder = _confirmed_recorder()
    _result, tool = _execute(monkeypatch, recorder, content)
    assert len(tool.calls) == 1
    assert recorder.snapshot()["calls"][0]["state"] == "failed"
    assert recorder.has_pending_execution() is True

    finalized = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        RuntimeInvocationContext(
            run_id="run_demo", session_id="session_demo", turn_id=2,
            workspace_id="workspace_demo", username="operator_a", query="继续",
            argument_continuation=recorder,
        ),
        RuntimeResult(status="completed", content="错误地声称查询完成"),
    ))
    assert finalized.status == "failed"
    assert finalized.error.error_code == "OPERATION_CONTINUATION_INCOMPLETE"
    assert finalized.content.startswith("未完成操作：")
    assert "目标脚本" not in finalized.content


def test_confirmed_query_rejects_another_action_without_invoking_provider(monkeypatch):
    recorder = _confirmed_recorder()
    lookup_args = {
        **QUERY_ARGS,
        "action": "lookup_values",
        "value_inputs": [{"field_key": "status", "values": ["synthetic"]}],
    }
    result, tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"status": "completed"}),
        args=lookup_args,
    )
    assert "CONFIRMED_OPERATION_MISMATCH" in result.messages[0]["content"]
    assert tool.calls == []
    assert recorder.snapshot()["calls"] == []
    assert recorder.has_pending_execution() is True


def test_another_query_cannot_satisfy_confirmed_operation(monkeypatch):
    recorder = _confirmed_recorder()
    changed = {**QUERY_ARGS, "query": "Return a different synthetic record."}
    result, tool = _execute(
        monkeypatch,
        recorder,
        json.dumps({"success": True, "records": []}),
        args=changed,
    )
    assert "confirmed operation arguments do not match" in result.messages[0]["content"]
    assert tool.calls == []
    assert recorder.has_pending_execution() is True


def test_confirmed_query_timeout_is_recorded_as_unknown(monkeypatch):
    import agent.tools.executor as executor

    recorder = _confirmed_recorder()

    async def timeout(*_args, **_kwargs):
        raise TimeoutError("synthetic timeout")

    monkeypatch.setattr(executor, "_ainvoke_tool", timeout)
    result, tool = _execute(monkeypatch, recorder, json.dumps({"success": True}))
    assert tool.calls == []
    assert result.messages[0]["content"]
    assert recorder.snapshot()["calls"][0]["state"] == "unknown"
    assert recorder.has_pending_execution() is True


def test_confirmed_query_capacity_failure_is_recorded_as_failed_without_provider_call(monkeypatch):
    import agent.tools.executor as executor
    from agent.tools.base import ToolCapacityExhausted

    recorder = _confirmed_recorder()

    def capacity_exhausted(_policy):
        raise ToolCapacityExhausted("synthetic capacity limit")

    monkeypatch.setattr(executor, "acquire_tool_permit", capacity_exhausted)
    result, tool = _execute(monkeypatch, recorder, json.dumps({"success": True}))
    assert tool.calls == []
    assert result.messages[0]["content"]
    assert recorder.snapshot()["calls"][0]["state"] == "failed"
    assert recorder.has_pending_execution() is True


def test_confirmed_query_provider_exception_is_recorded_as_failed(monkeypatch):
    import agent.tools.executor as executor

    recorder = _confirmed_recorder()

    async def provider_failure(*_args, **_kwargs):
        raise RuntimeError("synthetic provider failure")

    monkeypatch.setattr(executor, "_ainvoke_tool", provider_failure)
    result, tool = _execute(monkeypatch, recorder, json.dumps({"success": True}))
    assert tool.calls == []
    assert result.messages[0]["content"]
    assert recorder.snapshot()["calls"][0]["state"] == "failed"
    assert recorder.has_pending_execution() is True


def test_business_operation_is_not_added_to_script_rerun_catalog():
    recorder = _confirmed_recorder()
    recorder.begin_bound_tool_operation(
        call_id="query_call",
        operation=OPERATION,
        arguments=QUERY_ARGS,
        binding="tool:business_data_search:query",
    )
    recorder.finish(
        "query_call",
        content=json.dumps({"success": True, "records": []}),
        failed=False,
        records=[],
    )
    source = recorder.snapshot()
    history = {
        "turns": [{
            "run_id": "run_demo",
            "turn_id": 1,
            "argument_checkpoint": source,
        }]
    }
    assert refresh_reference_index(history) == {}
