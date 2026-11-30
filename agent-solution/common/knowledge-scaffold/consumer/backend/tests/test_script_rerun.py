# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic rerun, persistence, isolation and recovery acceptance tests."""

import asyncio
import copy
import json
from dataclasses import replace
from types import SimpleNamespace

import pytest

from internal_access import internal

from agent.argument_continuation import ArgumentContinuation, continuation_request
from agent.runtime.contracts import RuntimeInvocationContext, RuntimeResult
from agent.runtime.service import AsyncExecutionService
from persistence.execution_store import ExecutionStore, InteractionCheckpointError
from agent.tools.request_user_interaction import RequestUserInteractionTool
from test_script_argument_evidence import bound_script as _bound_script_fixture
from test_script_argument_continuation_acceptance import Harness, DEVICE, OTHER, PACKAGE, SESSION, GENERATED


@pytest.fixture
def harness(bound_script, tmp_path, monkeypatch):
    return Harness(bound_script, tmp_path, monkeypatch)


def finish(h, *, failed=False):
    h.fixture.context.argument_continuation.close()
    h.store.set_llm_context(SESSION, h.messages)
    if failed:
        h.store.fail_turn(SESSION, h.turn["turn_id"], error="synthetic failure", run_id=h.turn["run_id"])
    else:
        h.store.complete_turn(
            SESSION,
            h.turn["turn_id"],
            final_output={"text": "synthetic success"},
            summary=None,
            run_id=h.turn["run_id"],
        )


_EXPLICIT_PREVIOUS = object()


def next_turn(h, query="按相同参数重新计算", *, hint=_EXPLICIT_PREVIOUS, scope=None, mode="all"):
    """Exercise the retained explicit HTTP continuation contract."""
    if hint is _EXPLICIT_PREVIOUS:
        hint = {"mode": "rerun", "source_run_id": h.turn["run_id"]}
    h.turn, created = h.store.create_turn_for_run(
        session_id=SESSION, user_request=query, continuation=hint, ontology_version="1.0.0",
    )
    assert created
    recorder = h.store.prepare_argument_continuation(
        SESSION, h.turn["turn_id"], run_id=h.turn["run_id"], scope=scope or h.scope, mode=mode,
    )
    h.fixture.context = replace(h.fixture.context, run_id=h.turn["run_id"], turn_id=h.turn["turn_id"],
                                messages=[*h.messages, {"role": "user", "content": query}],
                                argument_continuation=recorder)
    return recorder


@pytest.mark.parametrize("query", [
    "按相同参数重新计算", "按相同参数重新计算。", "使用相同参数再算一次", "Rerun with the same parameters.",
])
def test_explicit_rerun_executes_again_without_interaction(harness, query):
    h = harness
    original = h.prepare()
    finish(h)
    recorder = next_turn(h, query)
    assert recorder.error is None
    assert recorder.reference["mode"] == "rerun"
    result, _, _ = h.call(original)
    assert result["observed"] == "success"
    assert len(h.fixture.executions) == 2
    assert recorder.target_succeeded()


@pytest.mark.parametrize("query", [
    "不要按相同参数重新计算", "解释为什么按相同参数重新计算失败", "按相同参数重新计算？",
    '引用“按相同参数重新计算”', "继续", "显示上次结果", "开始新任务", "按相同参数重新计算但数量改为9",
])
def test_nonexecution_text_does_not_open_history(harness, query):
    h = harness
    original = h.prepare()
    finish(h)
    recorder = next_turn(h, query, hint=None)
    assert recorder.reference is None
    result, _, _ = h.call(original)
    assert result["observed"] == "rejected"
    assert len(h.fixture.executions) == 1


@pytest.mark.parametrize("change", [
    {"scope": "modified"}, {"quantity": 8}, {"device_id": OTHER}, {"quantity": "7"},
    {"quantity": True}, {"scope": None}, {"new_field": 1},
])
def test_rerun_rejects_drift_in_every_business_parameter(harness, change):
    h = harness
    h.start(f"设备 {DEVICE} 数量 7。")
    record = {"device_id": DEVICE, "quantity": 7, "scope": "initial"}
    h.call(record, require_success=True)
    finish(h)
    next_turn(h)
    result, _, _ = h.call({**record, **change})
    assert result["issues"] == [{"code": "continuation_argument_mismatch", "path": "arguments"}]
    assert len(h.fixture.executions) == 1


def test_numerical_identity_is_preserved(harness):
    h = harness
    h.start("处理合成票据 901，数量 7。")
    record = {"ticket_no": 901, "quantity": 7}
    h.call(record, require_success=True)
    finish(h)
    recorder = next_turn(h)
    assert recorder.snapshot()["fixed_arguments"]["record_json"]["ticket_no"] == 901
    h.call(record, require_success=True)


def test_consecutive_reruns_each_launch_once_and_keep_same_turn_guard(harness):
    h = harness
    record = h.prepare()
    for _ in range(3):
        finish(h)
        next_turn(h)
        h.call(record, require_success=True)
        before = len(h.fixture.executions)
        _, outcome, _ = h.call(record)
        assert "already succeeded" in outcome.content
        assert len(h.fixture.executions) == before
    assert len(h.fixture.executions) == 4


def test_multiple_source_calls_require_explicit_selection(harness):
    h = harness
    record = h.prepare()
    h.call({**record, "scope": "all"}, require_success=True)
    source_run = h.turn["run_id"]
    source_call = h.fixture.context.argument_continuation.snapshot()["calls"][0]["tool_call_id"]
    finish(h)
    recorder = next_turn(h)
    assert recorder.error == "continuation_source_ambiguous"
    result, _, _ = h.call(record)
    assert result["new_script_launches"] == 0
    finish(h, failed=True)
    recorder = next_turn(h, hint={"mode": "rerun", "source_run_id": source_run, "source_tool_call_id": source_call})
    assert recorder.error is None
    h.call(record, require_success=True)


@pytest.mark.parametrize("key,value", [
    ("workspace_id", "workspace_other"), ("user_id", "operator_b"), ("session_id", "session_other"),
    ("ontology_id", "knowledge_package_other"), ("ontology_version", "2.0.0"),
    ("content_revision", "sha256:" + "1" * 64), ("config_generation", 2),
])
def test_scope_or_revision_change_invalidates_source(harness, key, value):
    h = harness
    record = h.prepare()
    finish(h)
    recorder = next_turn(h, scope={**h.scope, key: value})
    assert recorder.error == "continuation_source_changed"
    assert h.call(record)[0]["new_script_launches"] == 0


def test_same_version_script_change_is_rejected_at_execution(harness):
    h = harness
    record = h.prepare()
    finish(h)
    next_turn(h)
    h.set_echo(True)
    result, _, _ = h.call(record)
    assert result["issues"] == [{"code": "continuation_source_changed", "path": "arguments"}]
    assert len(h.fixture.executions) == 1


def test_generated_result_identifier_is_new_and_fixed_per_run(harness):
    h = harness
    h.start(f"设备 {DEVICE}。")
    h.call({"device_id": DEVICE, "calculation_result_id": GENERATED}, require_success=True)
    finish(h)
    recorder = next_turn(h)
    fixed = recorder.snapshot()["fixed_arguments"]["record_json"]
    assert fixed["device_id"] == DEVICE
    assert fixed["calculation_result_id"] != GENERATED
    h.call(fixed, require_success=True)
    restored = h.store.prepare_argument_continuation(SESSION, h.turn["turn_id"], run_id=h.turn["run_id"], scope=h.scope)
    assert restored.snapshot()["fixed_arguments"] == recorder.snapshot()["fixed_arguments"]


def test_persisted_state_survives_store_reload(harness):
    h = harness
    record = h.prepare()
    finish(h)
    h.store = ExecutionStore(str(h.root / "executions"))
    next_turn(h)
    h.call(record, require_success=True)


def test_failed_or_old_unrecorded_call_is_not_a_success_source(harness):
    h = harness
    h.start()
    h.call({"device_id": "device_unverified"})
    finish(h, failed=True)
    recorder = next_turn(h)
    assert recorder.error == "continuation_source_missing"
    assert h.call({"device_id": DEVICE})[0]["new_script_launches"] == 0


def test_rerun_binding_cannot_be_used_for_another_operation(harness):
    h = harness
    h.prepare()
    finish(h)
    next_turn(h)
    result, _, _ = h.call({"scope": "lookup"}, operation="lookup_device")
    assert result["issues"][0]["code"] == "continuation_argument_mismatch"
    assert len(h.fixture.executions) == 1


def test_recovery_reuses_completed_step_without_launch(harness):
    h = harness
    record = h.prepare()
    source = h.turn["run_id"]
    finish(h, failed=True)
    recorder = next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    assert recorder.error is None
    _, outcome, _ = h.call(record)
    assert json.loads(outcome.content)["ok"] is True
    assert len(h.fixture.executions) == 1
    repeated, created = h.store.create_turn_for_run(
        session_id=SESSION, user_request="继续执行", continuation={"mode": "recover", "source_run_id": source},
        idempotency_key_hash="another_request", request_fingerprint="synthetic_fingerprint",
    )
    assert created is False
    assert repeated["run_id"] == h.turn["run_id"]


def test_unknown_execution_blocks_automatic_recovery(harness):
    h = harness
    h.start()
    recorder = h.fixture.context.argument_continuation
    recorder.begin(call_id="call_unknown", operation="create_result", arguments={"record_json": {"device_id": DEVICE}},
                   binding="synthetic_binding", generated={})
    source = h.turn["run_id"]
    finish(h, failed=True)
    recorder = next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    assert recorder.error == "continuation_execution_unknown"
    assert h.call({"device_id": DEVICE})[0]["new_script_launches"] == 0


def test_recovery_executes_only_a_not_started_step(harness):
    h = harness
    record = h.prepare()
    source = h.turn["run_id"]
    finish(h, failed=True)
    next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    assert h.call(record)[0]["new_script_launches"] == 0
    remaining = {**record, "scope": "all"}
    assert h.call(remaining)[0]["new_script_launches"] == 1
    assert len(h.fixture.executions) == 2


def test_failed_recovery_consumption_does_not_publish_a_successor(harness, monkeypatch):
    h = harness
    h.prepare()
    source = h.turn["run_id"]
    finish(h, failed=True)
    original_save = internal(h.store).save_session

    def fail_save(*_args, **_kwargs):
        raise OSError("synthetic storage failure")

    monkeypatch.setattr(h.store, "_save_session", fail_save)
    hint = {"mode": "recover", "source_run_id": source}
    with pytest.raises(OSError):
        h.store.create_turn_for_run(session_id=SESSION, user_request="继续执行", continuation=hint)
    assert h.store.lookup_recovery_turn(SESSION, source) is None
    monkeypatch.setattr(h.store, "_save_session", original_save)
    turn, created = h.store.create_turn_for_run(session_id=SESSION, user_request="继续执行", continuation=hint)
    assert created
    assert h.store.lookup_recovery_turn(SESSION, source)["run_id"] == turn["run_id"]


def test_deleted_session_cannot_be_resurrected_by_a_recorder(harness):
    from persistence.execution_store import TurnOwnershipError

    h = harness
    h.start()
    recorder = h.fixture.context.argument_continuation
    h.store.delete_session(SESSION)
    with pytest.raises(TurnOwnershipError):
        recorder.record_query([{"device_id": DEVICE}])
    assert not (h.root / "executions" / SESSION / "execution.json").exists()


def test_many_turns_bound_checkpoint_count(harness):
    h = harness
    h.start()
    for _ in range(35):
        finish(h)
        next_turn(h, "新的合成任务", hint=None)
    history = h.store.get_session_history(SESSION)
    checkpoints = [turn["argument_checkpoint"] for turn in history["turns"] if turn.get("argument_checkpoint")]
    assert len(checkpoints) == 32
    assert sum(len(json.dumps(item, ensure_ascii=False).encode()) for item in checkpoints) < 1024 * 1024


def test_record_write_failure_prevents_launch(harness, monkeypatch):
    h = harness
    h.start()

    def fail_save(*args, **kwargs):
        raise OSError("synthetic disk failure")
    monkeypatch.setattr(h.store, "save_argument_checkpoint", fail_save)
    with pytest.raises(OSError):
        h.call({"device_id": DEVICE})
    assert h.fixture.executions == []


def test_late_result_cannot_complete_a_closed_recorder(harness):
    h = harness
    h.start()
    recorder = h.fixture.context.argument_continuation
    recorder.begin(call_id="late", operation="create_result", arguments={}, binding="synthetic_binding", generated={})
    recorder.close()
    recorder.finish("late", content='{"ok": true}', failed=False, records=[])
    assert recorder.snapshot()["calls"][0]["state"] == "unknown"


def test_false_model_completion_is_projected_as_failure(harness):
    h = harness
    h.prepare()
    finish(h)
    recorder = next_turn(h)
    context = RuntimeInvocationContext(run_id=h.turn["run_id"], session_id=SESSION, turn_id=h.turn["turn_id"],
                                       workspace_id="workspace_demo", username="operator_a", query="按相同参数重新计算",
                                       argument_continuation=recorder)
    result = asyncio.run(
        internal(AsyncExecutionService(runtime=None)).finalize(
            context,
            RuntimeResult(status="completed", content="已重新计算成功"),
        )
    )
    assert result.status == "failed"
    assert result.error.error_code == "SCRIPT_RECALCULATION_INCOMPLETE"
    assert "未完成" in result.content


@pytest.mark.parametrize("value", [
    {"mode": "rerun", "source_run_id": "run_demo", "trusted_evidence": {}},
    {"mode": "invalid", "source_run_id": "run_demo"},
    {"mode": "recover", "source_run_id": "../other"}, [], "rerun",
])
def test_client_cannot_inject_internal_provenance(value):
    with pytest.raises(ValueError):
        continuation_request(value)


@pytest.mark.parametrize("mutation,expected", [
    ({"expires_at": 1}, "continuation_source_expired"),
    ({"unavailable": True}, "continuation_source_missing"),
    ({"schema_version": 999}, "continuation_source_missing"),
    ({"evidence": {}}, "continuation_source_missing"),
])
def test_unusable_source_requires_fresh_input(harness, mutation, expected):
    h = harness
    record = h.prepare()
    checkpoint = h.fixture.context.argument_continuation.snapshot()
    checkpoint.update(mutation)
    finish(h)
    # Simulate an older or expired durable source without fabricating success.
    path = h.root / "executions" / SESSION / "execution.json"
    data = json.loads(path.read_text())
    data["turns"][0]["argument_checkpoint"] = checkpoint
    path.write_text(json.dumps(data))
    h.store = ExecutionStore(str(h.root / "executions"))
    assert next_turn(h).error == expected
    assert h.call(record)[0]["new_script_launches"] == 0


@pytest.mark.parametrize("mode", ["off", "interaction"])
def test_feature_rollout_does_not_relax_current_turn_rules(harness, mode):
    h = harness
    record = h.prepare()
    finish(h)
    recorder = next_turn(h, mode=mode)
    assert recorder is None or recorder.reference is None
    assert h.call(record)[0]["new_script_launches"] == 0


def ask_explicit(h, args):
    outcome = RequestUserInteractionTool().execute(
        args=args, context=h.fixture.context, tool_call_id="confirm_synthetic"
    )
    assert outcome.terminal
    h.interaction = outcome.state_updates["pending_user_interaction"]
    h.fixture.context.argument_continuation.close()
    h.store.set_llm_context(SESSION, h.messages)
    h.store.await_turn(
        SESSION, h.turn["turn_id"], final_output=outcome.state_updates["final_output"], run_id=h.turn["run_id"]
    )
    return outcome


def test_visible_input_confirmation_can_reestablish_missing_provenance(harness):
    h = harness
    h.start("确认一个新的合成任务。")
    record = {"device_id": DEVICE, "quantity": 7}
    outcome = ask_explicit(h, {
        "type": "approval", "prompt": "是否执行？", "continuation_target": "create_result",
        "continuation_arguments": {"record_json": record},
    })
    assert DEVICE in outcome.state_updates["final_output"]["text"]
    assert h.fixture.executions == []
    h.resume()
    h.call(record, require_success=True)
    assert len(h.fixture.executions) == 1


def test_ambiguous_rerun_resolves_through_confirmed_selection(harness):
    h = harness
    record = h.prepare()
    h.call({**record, "scope": "all"}, require_success=True)
    selected = h.fixture.context.argument_continuation.snapshot()["calls"][1]
    finish(h)
    recorder = next_turn(h)
    assert recorder.error == "continuation_source_ambiguous"
    ask_explicit(h, {"type": "single_choice", "prompt": "选择哪次计算？", "options": [
        {"id": "selected", "label": "第二次计算", "value": {"source_tool_call_id": selected["tool_call_id"]}},
    ]})
    h.resume()
    assert h.fixture.context.argument_continuation.reference["mode"] == "rerun"
    assert h.fixture.context.argument_continuation.error is None
    h.call({**record, "scope": "all"}, require_success=True)
    assert len(h.fixture.executions) == 3


def test_declined_confirmation_never_executes(harness):
    h = harness
    record = h.prepare()
    h.ask()
    option = h.interaction["options"][1]
    h.consume(
        {
            "interaction_id": h.interaction["id"],
            "type": "approval",
            "option_id": option["id"],
            "value": option["value"],
        },
        "停止",
    )
    result, _, _ = h.call(record)
    assert result["issues"][0]["code"] == "continuation_cancelled"
    assert len(h.fixture.executions) == 1


def test_result_write_failure_cannot_be_published_as_success(harness, monkeypatch):
    h = harness
    h.start()
    original = h.store.save_argument_checkpoint

    def fail_terminal(*args, **kwargs):
        if any(c["state"] == "succeeded" for c in kwargs["checkpoint"]["calls"]):
            raise OSError("synthetic terminal write failure")
        return original(*args, **kwargs)
    monkeypatch.setattr(h.store, "save_argument_checkpoint", fail_terminal)
    with pytest.raises(OSError):
        h.call({"device_id": DEVICE})
    assert len(h.fixture.executions) == 1
    assert h.fixture.context.argument_continuation.snapshot()["calls"][0]["state"] == "unknown"


def test_oversized_sources_do_not_expand_storage_without_bound(harness):
    h = harness
    h.start()
    recorder = h.fixture.context.argument_continuation
    recorder.record_query([{"synthetic_note": "x" * (300 * 1024)}])
    snapshot = recorder.snapshot()
    assert snapshot["unavailable"]
    assert len(json.dumps(snapshot)) < 4096


def test_sensitive_argument_fields_are_not_persisted_as_reusable_inputs(harness):
    h = harness
    h.start()
    recorder = h.fixture.context.argument_continuation
    recorder.begin(call_id="sensitive", operation="create_result", binding="synthetic_binding", generated={},
                   arguments={"record_json": json.dumps({"api_key": "your-api-key-here"})})
    snapshot = recorder.snapshot()
    assert snapshot["unavailable"]
    assert "your-api-key-here" not in json.dumps(snapshot)
