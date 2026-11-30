# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic execution-reference contracts; real language routing is evaluated separately."""

import asyncio
import copy
import json
import time
from dataclasses import replace

import pytest

from internal_access import internal

from agent.argument_continuation import select_reference
from agent.tools.base import ToolInvocation
from agent.tools.executor import aexecute_tool_batch
from agent.tools.rerun_script import RerunScriptTool
from agent.tools.script_execution_context import ScriptExecutionContextTool
from agent.tools.execute_script_evidence import _current_turn_business_data_evidence
from agent.tools.registry import get_tools_schema
from persistence.execution_store import ExecutionStore
from test_script_argument_evidence import bound_script as _bound_script_fixture
from test_script_argument_continuation_acceptance import Harness, SESSION, DEVICE, OTHER, GENERATED, PACKAGE
from test_script_rerun import finish, next_turn
from test_continuation_context_loss import replace_history
from test_continuation_recovery_regressions import finalize


@pytest.fixture
def harness(bound_script, tmp_path, monkeypatch):
    return Harness(bound_script, tmp_path, monkeypatch)


def start_reference_turn(h, query="按相同的参数重算"):
    return next_turn(h, query, hint=None)


def rerun(h, ref=None, *, extra=None):
    recorder = h.fixture.context.argument_continuation
    ref = ref if ref is not None else next(iter(recorder.execution_references.catalog))
    h.sequence += 1
    call_id = f"rerun_synthetic_{h.sequence}"
    args = {"execution_ref": ref, **(extra or {})}
    h.messages.append({"role": "assistant", "tool_calls": [{"id": call_id, "function": {
        "name": "rerun_script", "arguments": json.dumps(args),
    }}]})
    outcome = RerunScriptTool().execute(args=args, context=h.fixture.context, tool_call_id=call_id)
    h.messages.append({"role": "tool", "name": "rerun_script", "tool_call_id": call_id, "content": outcome.content})
    return json.loads(outcome.content)


@pytest.mark.parametrize("query", [
    "按相同的参数重算", "参数不变，再算一次", "照刚才的输入再跑一遍", "Run it again with the same inputs.",
    "不要重算", "显示上次结果", "为什么重算失败", "数量改为9", "如果需要就重算", "取消", "开始新任务",
])
def test_text_never_creates_whole_run_authority(harness, query):
    h = harness
    record = h.prepare()
    finish(h)
    recorder = start_reference_turn(h, query)
    assert select_reference([], query) is None
    assert recorder.reference is None
    assert recorder.execution_references.list()["items"]
    # Having a catalog (including on a negative request) does not authorize
    # copying old identity arguments through the ordinary script tool.
    assert h.call(record)[0]["new_script_launches"] == 0
    assert len(h.fixture.executions) == 1


@pytest.mark.parametrize("history_mode", [None, "empty", "summary", "wrong_summary"])
def test_server_reference_survives_history_loss_and_restores_numeric_type(harness, history_mode):
    h = harness
    h.start("计算合成票据 901，数量 7。")
    record = {"ticket_no": 901, "quantity": 7}
    h.call(record, require_success=True)
    finish(h)
    if history_mode:
        replace_history(h, history_mode)
    recorder = start_reference_turn(h)
    assert "rerun_script" in recorder.prompt()
    result = rerun(h)
    assert result["ok"] is True, result
    assert result["execution"]["new_execution"] is True
    assert result["execution"]["resolved_arguments"] == {"record_json": record}
    assert type(result["execution"]["resolved_arguments"]["record_json"]["ticket_no"]) is int
    assert len(h.fixture.executions) == 2
    assert finalize(h).status == "completed"


def test_repeated_calls_and_new_requests_have_different_execution_semantics(harness):
    h = harness
    h.prepare()
    finish(h)
    start_reference_turn(h)
    assert rerun(h)["execution"]["new_execution"] is True
    repeated = rerun(h)
    assert repeated["ok"] is True
    assert repeated["execution"]["new_execution"] is False
    assert len(h.fixture.executions) == 2
    finish(h)
    start_reference_turn(h)
    assert rerun(h)["execution"]["new_execution"] is True
    assert len(h.fixture.executions) == 3


def test_generated_identifiers_are_new_per_run_and_cannot_bypass_deduplication(harness):
    h = harness
    h.start(f"计算设备 {DEVICE}，数量 7。")
    h.call({"device_id": DEVICE, "quantity": 7, "calculation_result_id": GENERATED}, require_success=True)
    finish(h)
    for expected in (2, 3):
        recorder = start_reference_turn(h)
        result = rerun(h)
        generated = result["execution"]["resolved_arguments"]["record_json"]["calculation_result_id"]
        assert generated != GENERATED
        # Distinct prior executions with the same business inputs share one
        # generated binding within this Run.
        for ref in recorder.execution_references.catalog:
            again = rerun(h, ref)
            assert again["ok"] is True, again
            assert again["execution"]["resolved_arguments"]["record_json"]["calculation_result_id"] == generated
        assert len(h.fixture.executions) == expected
        finish(h)


def test_forty_reruns_survive_ancestor_pruning_without_renewing_expiry(harness):
    h = harness
    h.prepare()
    original = h.turn["run_id"]
    expiry = h.fixture.context.argument_continuation.snapshot()["expires_at"]
    original_ref = next(iter(h.store.get_session_history(SESSION)['script_execution_references']))
    finish(h)
    for index in range(40):
        replace_history(h, "empty")
        recorder = start_reference_turn(h)
        if index >= 31:
            for ref in recorder.execution_references.catalog:
                recorder.execution_references.resolve(ref)
        if index == 39:
            rejected = rerun(h, original_ref)
            assert rejected['ok'] is False
            assert rejected['retained_candidates'][0]['can_rerun'] is True
            assert original_ref not in recorder.execution_references.catalog
        result = rerun(h)
        assert result["ok"] is True, result
        assert recorder.snapshot()["calls"][0]["expires_at"] == expiry
        if index == 39:
            assert finalize(h).status == 'completed'
        finish(h)
    history = h.store.get_session_history(SESSION)
    assert len(h.fixture.executions) == 41
    assert "argument_checkpoint" not in next(t for t in history["turns"] if t["run_id"] == original)
    assert sum(bool(t.get("argument_checkpoint")) for t in history["turns"]) <= 32


@pytest.mark.parametrize("misses", [1, 3])
def test_actual_source_remains_available_after_unexecuted_historical_rejections(harness, misses):
    h = harness
    record = h.prepare()
    source = h.turn["run_id"]
    finish(h)
    for _ in range(misses):
        start_reference_turn(h)
        assert h.call(record)[0]["new_script_launches"] == 0
        finish(h, failed=True)
    recorder = start_reference_turn(h)
    assert next(iter(recorder.execution_references.catalog.values()))["source_run_id"] == source
    assert rerun(h)["ok"] is True


@pytest.mark.parametrize("state", ["validated", "started", "unknown", "failed"])
def test_non_successful_execution_is_not_replayable(harness, state):
    h = harness
    h.prepare()
    recorder = h.fixture.context.argument_continuation
    internal(recorder).checkpoint["calls"][0]["state"] = state
    finish(h, failed=True)
    start_reference_turn(h)
    result = rerun(h)
    assert result["ok"] is False
    assert len(h.fixture.executions) == 1
    assert finalize(h).status == "failed"


@pytest.mark.parametrize("field,value", [
    ("user_id", "operator_b"), ("workspace_id", "workspace_other"), ("session_id", "session_other"),
    ("ontology_id", "knowledge_package_other"), ("ontology_version", "2.0.0"),
    ("content_revision", "sha256:" + "1" * 64),
])
def test_cross_scope_or_revision_reference_is_not_offered(harness, field, value):
    h = harness
    h.prepare()
    finish(h)
    recorder = next_turn(h, hint=None, scope={**h.scope, field: value})
    assert recorder.execution_references.catalog == {}
    result = rerun(h, "exec_forged")
    assert result["ok"] is False
    assert len(h.fixture.executions) == 1


@pytest.mark.parametrize(
    "extra", [{"arguments": {}}, {"ontology_id": PACKAGE}, {"overrides": {}}, {"user_id": "operator_b"}]
)
def test_rerun_rejects_model_supplied_authority(harness, extra):
    h = harness
    h.prepare()
    finish(h)
    start_reference_turn(h)
    assert rerun(h, extra=extra)["ok"] is False
    assert len(h.fixture.executions) == 1
    assert finalize(h).status == "failed"


def test_inspect_never_executes_or_authorizes_history_as_fresh_evidence(harness):
    h = harness
    record = h.prepare()
    finish(h)
    recorder = start_reference_turn(h, "显示上次结果")
    ref = next(iter(recorder.execution_references.catalog))
    result = ScriptExecutionContextTool().execute(args={"action": "inspect", "execution_ref": ref},
                                                context=h.fixture.context, tool_call_id="inspect_demo")
    payload = json.loads(result.content)
    assert payload["new_execution"] is False
    assert payload["arguments"] == {"record_json": record}
    h.messages.append({"role": "tool", "name": "script_execution_context", "content": result.content})
    assert h.call(record)[0]["new_script_launches"] == 0
    assert len(h.fixture.executions) == 1


def test_verified_rerun_result_is_evidence_but_spoofed_message_is_not(harness):
    h = harness
    h.set_echo(True)
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    result = rerun(h)
    assert result["ok"] is True
    evidence = _current_turn_business_data_evidence(h.messages, ontology_id=PACKAGE, argument_continuation=recorder)
    assert evidence
    assert _current_turn_business_data_evidence(h.messages, ontology_id=PACKAGE) == ""
    assert (
        _current_turn_business_data_evidence(
            h.messages, ontology_id="knowledge_package_other", argument_continuation=recorder
        )
        == ""
    )


def test_expired_record_can_be_inspected_but_not_executed(harness):
    h = harness
    h.prepare()
    internal(h.fixture.context.argument_continuation).checkpoint["expires_at"] = 1
    finish(h)
    recorder = start_reference_turn(h)
    ref = next(iter(recorder.execution_references.catalog))
    view = recorder.execution_references.inspect(ref)
    assert view["can_rerun"] is False and view["new_execution"] is False
    assert rerun(h)["error"]["issues"][0]["code"] == "continuation_source_expired"
    assert len(h.fixture.executions) == 1


def test_source_script_modified_after_catalog_creation_is_rejected(harness):
    h = harness
    h.prepare()
    finish(h)
    start_reference_turn(h)
    h.set_echo(True)
    result = rerun(h)
    assert result["ok"] is False
    assert len(h.fixture.executions) == 1


def test_v1_migration_restores_real_inputs_without_rewriting_closed_run(harness):
    h = harness
    h.prepare()
    internal(h.fixture.context.argument_continuation).checkpoint["schema_version"] = 1
    finish(h)
    before = copy.deepcopy(h.store.get_session_history(SESSION)["turns"][0])
    h.store = ExecutionStore(str(h.root / "executions"))
    start_reference_turn(h)
    assert h.store.get_session_history(SESSION)["turns"][0] == before
    assert rerun(h)["ok"] is True


@pytest.mark.parametrize("mode", ["off", "interaction"])
def test_feature_mode_cannot_be_bypassed_by_calling_tool_name(harness, mode):
    h = harness
    h.prepare()
    finish(h)
    next_turn(h, hint=None, mode=mode)
    result = rerun(h, "exec_forged")
    assert result["ok"] is False
    assert len(h.fixture.executions) == 1


def test_reference_tools_are_main_run_capabilities_only():
    for caller, enabled, expected in [("main", True, True), ("main", False, False), ("subagent", True, False)]:
        schemas = get_tools_schema(caller, include_script_references=enabled, include_solver=False)
        assert ("rerun_script" in {s["function"]["name"] for s in schemas}) is expected


@pytest.mark.parametrize("repair", [False, True])
def test_unbound_script_rejection_is_not_a_successful_run(harness, repair):
    h = harness
    h.start("计算合成票据 901，数量 7。")
    assert h.call({"ticket_no": 902, "quantity": 7})[0]["new_script_launches"] == 0
    if repair:
        h.call({"ticket_no": 901, "quantity": 7}, require_success=True)
    assert finalize(h).status == ("completed" if repair else "failed")


def test_nonexecution_task_can_complete_without_continuation(harness):
    h = harness
    h.start("解释合成数据的用途，不执行计算。")
    assert finalize(h).status == "completed"


@pytest.mark.parametrize('kind', ['approval', 'single_choice'])
@pytest.mark.parametrize('cancel', [False, True])
def test_structured_confirmation_selects_source_without_parsing_button_text(harness, kind, cancel):
    from test_script_rerun import ask_explicit
    h = harness
    original = h.prepare()
    finish(h)
    recorder = start_reference_turn(h, '同参数重算，但先确认')
    ref = next(iter(recorder.execution_references.catalog))
    args = {'type': kind, 'prompt': '确认这次执行', 'continuation_kind': 'rerun'}
    if kind == 'approval':
        args['continuation_execution_ref'] = ref
    else:
        args['options'] = [{'id': 'chosen', 'label': '使用此记录', 'value': ref}]
    ask_explicit(h, args)
    if cancel:
        # Cancellation is verified by the persisted interaction, never inferred
        # as approval from the words "continue" or "rerun" in model history.
        h.store.cancel_pending_interaction(SESSION, interaction_id=h.interaction['id'])
        assert len(h.fixture.executions) == 1
        return
    h.resume()
    current = h.fixture.context.argument_continuation
    assert current.reference['mode'] == 'rerun'
    assert current.snapshot()['fixed_arguments'] == {'record_json': original}
    h.call(original, require_success=True)
    assert len(h.fixture.executions) == 2


def test_schema_failure_prevents_false_completed_run(harness):
    h = harness
    h.prepare()
    finish(h)
    start_reference_turn(h)
    h.fixture.context.agent_config.parallel_default_max_workers = 1
    asyncio.run(
        aexecute_tool_batch([ToolInvocation(id="bad_schema", name="rerun_script", arguments={})], h.fixture.context)
    )
    assert len(h.fixture.executions) == 1
    assert finalize(h).status == 'failed'


def test_source_expires_between_binding_and_execution(harness, monkeypatch):
    h = harness
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    ref = next(iter(recorder.execution_references.catalog))
    cap = recorder.execution_references.bind(ref, 'expiry_demo')
    monkeypatch.setattr('agent.script_execution_references.time.time', lambda: cap.binding['expires_at'] + 1)
    assert cap.validate(arguments=cap.binding['arguments'], operation=cap.binding['operation_key'],
                        binding=cap.binding['binding'], current_issues=[])[0]['code'] == 'continuation_source_expired'
    assert len(h.fixture.executions) == 1


def test_failed_save_before_binding_cannot_launch_script(harness, monkeypatch):
    h = harness
    h.prepare()
    finish(h)
    start_reference_turn(h)

    def fail(*args, **kwargs):
        raise OSError('synthetic persistence failure')
    monkeypatch.setattr(h.store, 'save_argument_checkpoint', fail)
    with pytest.raises(OSError):
        rerun(h)
    assert len(h.fixture.executions) == 1


def test_two_distinct_sources_can_run_without_granting_global_history_authority(harness):
    h = harness
    record = h.prepare()
    h.call({**record, 'scope': 'all'}, require_success=True)
    finish(h)
    recorder = start_reference_turn(h, '分别重算这两种范围')
    refs = list(recorder.execution_references.catalog)
    assert len(refs) == 2
    assert all(rerun(h, ref)['ok'] for ref in refs)
    assert len(h.fixture.executions) == 4
    assert recorder.reference is None
    assert h.call({'device_id': OTHER})[0]['new_script_launches'] == 0


def test_older_success_cannot_bypass_a_newer_uncertain_execution(harness):
    h = harness
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    original_ref = next(iter(recorder.execution_references.catalog))
    assert rerun(h)['ok'] is True
    internal(recorder).checkpoint["calls"][0]["state"] = "unknown"
    finish(h, failed=True)
    start_reference_turn(h)
    before = len(h.fixture.executions)
    result = rerun(h, original_ref)
    assert result['error']['issues'][0]['code'] == 'continuation_execution_unknown'
    assert len(h.fixture.executions) == before


def test_explicit_api_cannot_extend_inherited_reference_ttl(harness):
    h = harness
    record = h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    assert rerun(h)['ok'] is True
    internal(recorder).checkpoint["calls"][0]["expires_at"] = 1
    finish(h)
    recorder = next_turn(h)  # Existing structured HTTP continuation contract.
    assert recorder.error == 'continuation_source_expired'
    assert h.call(record)[0]['new_script_launches'] == 0


def test_source_mutation_after_catalog_creation_is_detected(harness):
    h = harness
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    # Simulate a changed durable source after admission, retaining its locator.
    history = internal(h.store).load_session(SESSION)
    history['turns'][0]['argument_checkpoint']['calls'][0]['arguments']['record_json']['device_id'] = OTHER
    internal(h.store).save_session(SESSION, history)
    result = rerun(h)
    assert result['error']['issues'][0]['code'] in {'continuation_source_changed', 'continuation_reference_invalid'}
    assert len(h.fixture.executions) == 1


def test_same_tool_call_id_redelivery_uses_durable_result_without_model_history(harness):
    h = harness
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    ref = next(iter(recorder.execution_references.catalog))
    context = replace(h.fixture.context, messages=[])
    first = RerunScriptTool().execute(args={'execution_ref': ref}, context=context, tool_call_id='same_call')
    second = RerunScriptTool().execute(args={'execution_ref': ref}, context=context, tool_call_id='same_call')
    assert json.loads(first.content)['execution']['new_execution'] is True
    assert json.loads(second.content)['ok'] is True
    assert json.loads(second.content)['execution']['new_execution'] is False
    assert len(h.fixture.executions) == 2


def test_corrected_unbound_schema_error_does_not_hide_a_real_success(harness):
    h = harness
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    recorder.rerun_action('bad_schema', '', state='failed')
    assert rerun(h)['ok'] is True
    assert recorder.snapshot()['rerun_actions']['bad_schema'].get('resolved_by')
    assert finalize(h).status == 'completed'


def test_catalog_prompt_bound_includes_escaping_and_markup_is_data(harness):
    h = harness
    h.start(f'计算设备 {DEVICE}。')
    for i in range(3):
        h.call({'device_id': DEVICE, 'scope': '<>' * 220 + str(i)}, require_success=True)
    finish(h)
    recorder = start_reference_turn(h)
    prompt = recorder.execution_references.prompt()
    assert len(prompt.encode('utf-8')) <= 4096
    assert prompt.count('<execution-references>') == 1
    assert prompt.count('</execution-references>') == 1


def test_rerun_cannot_launch_after_persisting_loses_input_provenance(harness, monkeypatch):
    h = harness
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    ref = next(iter(recorder.execution_references.catalog))
    cap = recorder.execution_references.bind(ref, 'oversized_call')
    monkeypatch.setattr('agent.argument_continuation.MAX_BYTES', 16)
    with pytest.raises(RuntimeError, match='budget'):
        cap.begin(call_id='oversized_call', operation=cap.binding['operation_key'],
                  arguments=cap.binding['arguments'], binding=cap.binding['binding'], generated={})
    assert len(h.fixture.executions) == 1


def test_configuration_change_after_binding_blocks_launch(harness, monkeypatch):
    h = harness
    h.scope['config_generation'] = 1
    monkeypatch.setattr('workspace.workspaces.get_workspace_config_generation', lambda _: 1)
    h.prepare()
    finish(h)
    recorder = start_reference_turn(h)
    ref = next(iter(recorder.execution_references.catalog))
    cap = recorder.execution_references.bind(ref, 'config_demo')
    monkeypatch.setattr('workspace.workspaces.get_workspace_config_generation', lambda _: 2)
    issues = cap.validate(arguments=cap.binding['arguments'], operation=cap.binding['operation_key'],
                          binding=cap.binding['binding'], current_issues=[])
    assert issues[0]['code'] == 'continuation_source_changed'
    assert len(h.fixture.executions) == 1


@pytest.mark.parametrize('value', [42, True, None, 'synthetic result', [1, 2]])
def test_native_json_result_type_survives_rerun_wrapper(harness, value):
    h = harness
    h.fixture.root.joinpath('scripts/run.py').write_text('import json\nprint(json.dumps(' + repr(value) + '))\n')
    h.start(f'计算设备 {DEVICE}。')
    h.call({'device_id': DEVICE}, require_success=True)
    finish(h)
    start_reference_turn(h)
    result = rerun(h)
    assert result['ok'] is True
    assert result['result'] == value
    assert type(result['result']) is type(value)


def test_legacy_confirmation_can_select_a_reference_without_text_classification(harness):
    h = harness
    h.prepare()
    h.ask(scope='initial', label='确认执行并查看最新结果')
    h.resume(query='确认执行并查看最新结果')
    assert h.fixture.context.argument_continuation.reference['mode'] == 'interaction'
    assert rerun(h)['ok'] is True
    assert len(h.fixture.executions) == 2


def test_reference_cannot_ignore_typed_interaction_modifications(harness):
    h = harness
    h.prepare()
    h.ask(kind='input')
    h.resume(value={"scope": "all"})
    result = rerun(h)
    assert result['ok'] is False
    assert len(h.fixture.executions) == 1


def test_interaction_from_recovery_cannot_start_a_new_rerun(harness):
    h = harness
    h.prepare()
    h.ask(scope='initial')
    h.resume()
    recorder = h.fixture.context.argument_continuation
    internal(recorder).checkpoint["recovery_context"] = True
    assert rerun(h)['ok'] is False
    assert len(h.fixture.executions) == 1


def test_legacy_interaction_expiry_limits_reference_binding(harness):
    h = harness
    h.prepare()
    h.ask(scope='initial')
    h.resume()
    recorder = h.fixture.context.argument_continuation
    expiry = time.time() - 1
    internal(recorder).checkpoint["expires_at"] = expiry
    assert rerun(h)['ok'] is False
    assert len(h.fixture.executions) == 1


def test_rejected_historical_arguments_offer_reference_without_launching(harness):
    h = harness
    record = h.prepare()
    finish(h)
    start_reference_turn(h)
    attempt, outcome, _ = h.call(record)
    payload = json.loads(outcome.content)
    ref = payload['same_input_execution_ref']
    assert attempt['new_script_launches'] == 0
    assert payload['error']['code'] == 'SCRIPT_ARGUMENT_VALIDATION_FAILED'
    assert rerun(h, ref)['ok'] is True
    assert len(h.fixture.executions) == 2
    assert finalize(h).status == 'completed'


def test_changed_input_rejection_does_not_offer_unchanged_rerun(harness):
    h = harness
    record = h.prepare()
    finish(h)
    start_reference_turn(h, '数量改成 9 再算。')
    attempt, outcome, _ = h.call({**record, 'quantity': 9})
    payload = json.loads(outcome.content)
    assert attempt['new_script_launches'] == 0
    assert 'same_input_execution_ref' not in payload
    assert 'request_user_interaction' in payload['guidance']
