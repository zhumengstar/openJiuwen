# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic regressions for default UI package selection and option labels."""

import asyncio
from contextlib import nullcontext
from types import SimpleNamespace

import pytest

from agent.core.shared.tool_context import build_tool_context
from agent.runtime.contracts import RuntimeInvocationContext, RuntimeResult
from agent.runtime.jiuwen import JiuwenAsyncAgentRuntime
from agent.runtime.service import AsyncExecutionService, OrchestratorSessionAdapter
from internal_access import internal
from persistence.chat_store import ChatStore
from test_script_argument_evidence import bound_script as _bound_script_fixture
from test_script_argument_continuation_acceptance import Harness, DEVICE, PACKAGE, SESSION


@pytest.mark.parametrize("label", ["是，按相同参数重新计算", "确认执行并查看最新结果"])
def test_durable_option_label_keeps_original_evidence(bound_script, tmp_path, monkeypatch, label):
    h = Harness(bound_script, tmp_path, monkeypatch)
    record = h.prepare()
    h.ask(label=label)
    h.resume(query=label)
    result, _, _ = h.call(record)
    assert result["observed"] == "success"
    assert len(bound_script.executions) == 2


def test_auto_selected_package_creates_provenance_without_locking_selection(bound_script, tmp_path, monkeypatch):
    from agent.core.shared import ontology_context
    from ontology import ontologies

    h = Harness(bound_script, tmp_path, monkeypatch)
    chat = ChatStore(str(tmp_path / "chats"))
    manifest = SimpleNamespace(id=PACKAGE, version="1.0.0", name="Synthetic package", enabled=True,
                               ontology_dir=str(bound_script.root))
    monkeypatch.setattr(ontologies, "get_sole_enabled_ontology_id", lambda *_: PACKAGE)
    monkeypatch.setattr(ontologies, "get_runtime_ontology_manifest", lambda *_, **__: manifest)
    monkeypatch.setattr(ontology_context, "get_sole_enabled_ontology_id", lambda *_: PACKAGE)
    monkeypatch.setattr(ontology_context, "get_active_ontology_version", lambda *_: "1.0.0")
    monkeypatch.setattr("agent.runtime.service._workspace_context", lambda *_: nullcontext())
    orchestrator = SimpleNamespace(_get_stores=lambda *_: (chat, h.store))
    adapter = OrchestratorSessionAdapter(lambda: orchestrator)
    context = RuntimeInvocationContext(run_id="run_auto", session_id=SESSION, turn_id=1,
                                       workspace_id="workspace_demo", username="operator_a",
                                       query=f"处理设备 {DEVICE}", agent_mode="quick")
    prepared = asyncio.run(adapter.prepare(context))
    assert prepared.argument_continuation is not None
    assert not (prepared.arguments or {}).get("selected_ontology_id")
    assert not (chat.get_session_metadata(SESSION) or {}).get("selected_ontology_id")
    state = internal(JiuwenAsyncAgentRuntime).build_engine_state(prepared)
    tool_context = build_tool_context(state, memory_manager=None, agent_config=bound_script.context.agent_config,
                                      caller="main", agent_iteration=1, workspace_id="workspace_demo",
                                      project_root=str(tmp_path))
    assert tool_context.selected_ontology_is_explicit is False
    assert tool_context.argument_continuation is prepared.argument_continuation
    assert tool_context.argument_continuation.matches_scope(
        workspace_id=tool_context.workspace_id, user_id=tool_context.user_id, session_id=SESSION,
        ontology_id=tool_context.selected_ontology_id, ontology_version=tool_context.selected_ontology_version,
    )
    persisted = h.store.get_turn(SESSION, 1, run_id="run_auto")
    assert persisted["argument_checkpoint"]["scope"]["ontology_id"] == PACKAGE


def test_option_label_does_not_override_a_fresh_object_request(bound_script, tmp_path, monkeypatch):
    h = Harness(bound_script, tmp_path, monkeypatch)
    record = h.prepare()
    h.ask(label="确认执行并查看最新结果")
    h.resume(query="改为处理 device_synthetic_0002")
    assert h.call(record)[0]["observed"] == "rejected"
    assert h.call({**record, "device_id": "device_synthetic_0002"})[0]["observed"] == "success"
    assert not h.fixture.context.argument_continuation.has_failed_script_attempts()


def test_confirmed_exact_rerun_also_pins_nonidentity_fields(bound_script, tmp_path, monkeypatch):
    from test_script_rerun import finish, next_turn, ask_explicit
    h = Harness(bound_script, tmp_path, monkeypatch)
    record = h.prepare()
    finish(h)
    recorder = next_turn(h, "先确认再重算", hint=None)
    ref = next(iter(recorder.execution_references.catalog))
    ask_explicit(h, {"type": "approval", "prompt": "是否重新执行原输入？", "continuation_kind": "rerun",
                     "continuation_execution_ref": ref})
    h.resume()
    result, _, _ = h.call({**record, "scope": "all"})
    assert result["observed"] == "rejected"
    assert result["issues"][0]["code"] == "continuation_argument_mismatch"
    assert len(bound_script.executions) == 1


def test_rejected_interaction_script_cannot_finish_as_success(bound_script, tmp_path, monkeypatch):
    h = Harness(bound_script, tmp_path, monkeypatch)
    h.prepare()
    h.ask(label="确认执行并查看最新结果")
    h.resume(query="确认执行并查看最新结果")
    assert h.call({"device_id": "device_unverified"})[0]["observed"] == "rejected"
    context = RuntimeInvocationContext(run_id=h.turn["run_id"], session_id=SESSION, turn_id=h.turn["turn_id"],
                                       workspace_id="workspace_demo", username="operator_a", query="确认",
                                       argument_continuation=h.fixture.context.argument_continuation)
    result = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        context, RuntimeResult(status="completed", content="已执行完成"),
    ))
    assert result.status == "failed"
    assert result.error.error_code == "SCRIPT_CONTINUATION_INCOMPLETE"
    assert len(bound_script.executions) == 1
