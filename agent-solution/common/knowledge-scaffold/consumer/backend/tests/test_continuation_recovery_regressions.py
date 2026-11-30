# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic review probes: assertions describe required business behavior."""
import asyncio
import json

import pytest

from agent.runtime.contracts import RuntimeResult
from agent.runtime.service import AsyncExecutionService
from agent.tools.execute_script import ExecuteScriptTool
from internal_access import internal
from test_script_argument_evidence import bound_script as _bound_script_fixture
from test_script_argument_continuation_acceptance import Harness, DEVICE, OTHER, PACKAGE
from test_script_rerun import finish, next_turn, ask_explicit
from test_continuation_context_loss import runtime_context


@pytest.fixture
def harness(bound_script, tmp_path, monkeypatch):
    return Harness(bound_script, tmp_path, monkeypatch)


def finalize(h):
    return asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        runtime_context(h, "继续"), RuntimeResult(status="completed", content="合成任务已完成。"),
    ))


def test_second_recovery_must_not_execute_an_already_completed_step(harness):
    h = harness
    record = h.prepare()
    source = h.turn["run_id"]
    finish(h, failed=True)
    next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    assert h.call(record)[0]["new_script_launches"] == 0
    assert len(h.fixture.executions) == 1
    source = h.turn["run_id"]
    finish(h, failed=True)
    next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    result, _, _ = h.call(record)
    assert result["new_script_launches"] == 0, "Second recovery repeats the original successful script"
    assert len(h.fixture.executions) == 1


def test_explicit_object_replacement_must_override_fresh_query_rows(harness):
    h = harness
    record = h.prepare()
    h.ask(kind="input")
    h.resume(value={"device_id": OTHER, "scope": "all"})
    h.business_result({"rows": [{"device_id": DEVICE}, {"device_id": OTHER}]})
    result, _, _ = h.call({**record, "scope": "all"})
    assert result["new_script_launches"] == 0, "Fresh lookup permits the old device despite explicit replacement"


def test_single_choice_object_replacement_overrides_fresh_query_rows(harness):
    h = harness
    original = h.prepare()
    ask_explicit(h, {"type": "single_choice", "prompt": "选择下一步处理的合成设备。",
                     "continuation_target": "create_result", "options": [
                         {"id": "new_device", "label": "设备 B", "value": {"device_id": OTHER}},
                     ]})
    h.resume()
    h.business_result({"rows": [{"device_id": DEVICE}, {"device_id": OTHER}]})
    assert h.call(original)[0]["new_script_launches"] == 0
    h.call({**original, "device_id": OTHER}, require_success=True)
    assert finalize(h).status == "completed"


@pytest.mark.parametrize("failure", ["scope", "missing_argument"])
def test_pre_execution_error_must_not_finalize_as_completed(harness, failure):
    h = harness
    record = h.prepare()
    h.ask()
    h.resume()
    if failure == "scope":
        _, outcome, _ = h.call(record, extra={"ontology_id": "knowledge_package_other"})
        assert "continuation_source_changed" in outcome.content
    else:
        outcome = ExecuteScriptTool().execute(
            args={"ontology_id": PACKAGE, "operation_key": "create_result", "arguments": {}},
            context=h.fixture.context, tool_call_id="call_missing_synthetic",
        )
        assert "Missing required" in outcome.content
    assert len(h.fixture.executions) == 1
    result = finalize(h)
    assert result.status == "failed", f"Unrecorded {failure} rejection allowed completed status"


def test_successful_repair_must_clear_a_resolved_script_failure(harness):
    h = harness
    (h.fixture.root / "scripts" / "run.py").write_text(
        "import argparse,json\nfrom pathlib import Path\np=argparse.ArgumentParser()\n"
        "p.add_argument('--record-json')\nr=json.loads(p.parse_args().record_json)\n"
        "marker=Path(__file__).with_suffix('.counter')\n"
        "n=int(marker.read_text())+1 if marker.exists() else 1\nmarker.write_text(str(n))\n"
        "print(json.dumps({'ok':n>1}))\n",
        encoding="utf-8",
    )
    h.start()
    h.ask()
    h.resume()
    h.call({"device_id": DEVICE, "scope": "initial"})
    assert h.fixture.context.argument_continuation.snapshot()["calls"][-1]["state"] == "failed"
    h.call({"device_id": DEVICE, "scope": "initial"}, require_success=True)
    assert h.fixture.context.argument_continuation.snapshot()["calls"][-1]["state"] == "succeeded"
    result = finalize(h)
    assert result.status == "completed", "Earlier failed attempt remains unresolved after a successful repair"


def test_three_recoveries_preserve_original_and_new_completed_steps(harness):
    h = harness
    first = h.prepare()
    second = {**first, "scope": "all"}
    original_call = h.fixture.context.argument_continuation.snapshot()["calls"][0]["tool_call_id"]
    for index in range(3):
        source = h.turn["run_id"]
        finish(h, failed=True)
        recorder = next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
        assert h.call(first)[0]["new_script_launches"] == 0
        if index == 0:
            h.call(second, require_success=True)
        else:
            assert h.call(second)[0]["new_script_launches"] == 0
        assert len(h.fixture.executions) == 2
        assert len(recorder.snapshot()["inherited_calls"]) <= 2
        assert any(c["tool_call_id"] == original_call for c in recorder.snapshot()["inherited_calls"])
        assert recorder.snapshot()["reused_calls"][0]["source_run_id"] == "run_demo"


def test_confirmation_inside_recovery_preserves_completed_steps(harness):
    h = harness
    original = h.prepare()
    source = h.turn["run_id"]
    finish(h, failed=True)
    next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    h.ask()
    h.resume()
    assert h.call(original)[0]["new_script_launches"] == 0
    source = h.turn["run_id"]
    finish(h, failed=True)
    next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    assert h.call(original)[0]["new_script_launches"] == 0
    assert len(h.fixture.executions) == 1


def test_explicit_rerun_after_recovery_still_executes_again(harness):
    h = harness
    original = h.prepare()
    source = h.turn["run_id"]
    finish(h, failed=True)
    next_turn(h, "继续执行", hint={"mode": "recover", "source_run_id": source})
    assert h.call(original)[0]["new_script_launches"] == 0
    finish(h)
    recorder = next_turn(h, hint={"mode": "rerun", "source_run_id": source})
    assert not recorder.snapshot().get("recovery_context")
    h.call(original, require_success=True)
    assert len(h.fixture.executions) == 2


@pytest.mark.parametrize("value,wrong", [
    ({"record_json": {"device_id": OTHER}}, {"device_id": DEVICE, "scope": "all"}),
    ({"scope": "all"}, {"device_id": DEVICE, "scope": "initial"}),
    ({"quantity": 7}, {"device_id": DEVICE, "scope": "all", "quantity": "7"}),
    ({"rows": [{"device_id": OTHER}, {"device_id": DEVICE}]},
     {"rows": [{"device_id": DEVICE}, {"device_id": OTHER}], "scope": "all"}),
])
def test_structured_override_types_paths_and_array_order(harness, value, wrong):
    h = harness
    h.prepare()
    h.ask(kind="input")
    h.resume(value=value)
    h.business_result({"rows": [{"device_id": DEVICE}, {"device_id": OTHER}]})
    result, _, _ = h.call(wrong)
    assert result["new_script_launches"] == 0
    assert result["issues"][0]["code"] == "continuation_argument_mismatch"


def test_nested_override_survives_another_partial_confirmation(harness):
    h = harness
    h.prepare()
    h.ask(kind="input")
    h.resume(value={"record_json": {"device_id": OTHER}})
    h.ask(kind="input")
    h.resume(value={"record_json": {"scope": "all"}})
    h.business_result({"rows": [{"device_id": DEVICE}, {"device_id": OTHER}]})
    assert h.call({"device_id": DEVICE, "scope": "all"})[0]["new_script_launches"] == 0
    h.call({"device_id": OTHER, "scope": "all"}, require_success=True)
    assert finalize(h).status == "completed"


def test_correction_of_scope_error_clears_unresolved_rejection(harness):
    h = harness
    original = h.prepare()
    h.ask()
    h.resume()
    h.call(original, extra={"ontology_id": "knowledge_package_other"})
    h.call(original, require_success=True)
    assert finalize(h).status == "completed"


def test_failed_different_inputs_are_not_cleared_by_success(harness):
    h = harness
    (h.fixture.root / "scripts" / "run.py").write_text(
        "import argparse,json\np=argparse.ArgumentParser()\np.add_argument('--record-json')\n"
        "r=json.loads(p.parse_args().record_json)\nprint(json.dumps({'ok':r.get('scope')!='other'}))\n",
        encoding="utf-8",
    )
    h.start()
    h.ask()
    h.resume()
    h.call({"device_id": DEVICE, "scope": "other"})
    assert h.fixture.context.argument_continuation.snapshot()["calls"][-1]["state"] == "failed"
    h.call({"device_id": DEVICE, "scope": "all"}, require_success=True)
    assert finalize(h).status == "failed"


def test_explanation_only_confirmation_does_not_require_execution(harness):
    h = harness
    h.prepare()
    ask_explicit(h, {"type": "approval", "prompt": "是否解释当前结果？",
                     "continuation_target": "create_result", "continuation_requires_execution": False})
    h.resume()
    assert finalize(h).status == "completed"
    assert len(h.fixture.executions) == 1


def test_declined_continuation_does_not_require_execution(harness):
    h = harness
    h.prepare()
    h.ask()
    option = h.interaction["options"][1]
    h.consume({"interaction_id": h.interaction["id"], "type": "approval", "option_id": option["id"],
               "value": option["value"]}, "停止")
    assert finalize(h).status == "completed"
    assert "Do not execute" in h.fixture.context.argument_continuation.prompt()
    assert len(h.fixture.executions) == 1


def test_context_restoration_is_bounded_and_marks_omissions(harness):
    from agent.argument_continuation import MAX_PROMPT_BYTES
    h = harness
    h.prepare()
    h.business_result({"rows": [{"device_id": DEVICE, "note": "x" * 40000}]})
    h.ask()
    h.resume()
    prompt = h.fixture.context.argument_continuation.prompt()
    assert len(prompt.encode("utf-8")) <= MAX_PROMPT_BYTES
    data = json.loads(prompt.split("<continuation-data>\n", 1)[1].split("\n</continuation-data>", 1)[0])
    assert "successful_records" in data["omitted"]
    assert DEVICE in prompt


def test_completed_call_is_not_repeated_when_tool_history_is_removed(harness):
    h = harness
    original = h.prepare()
    h.fixture.context.messages = [{"role": "user", "content": h.request}]
    assert h.call(original)[0]["new_script_launches"] == 0
    assert len(h.fixture.executions) == 1


def test_unknown_current_attempt_is_not_replayed(harness):
    h = harness
    h.start()
    recorder = h.fixture.context.argument_continuation
    kwargs = {"operation": "create_result", "arguments": {"device_id": DEVICE},
              "binding": "synthetic_binding", "generated": {}}
    recorder.begin(call_id="first_synthetic", **kwargs)
    with pytest.raises(RuntimeError, match="not safe to replay"):
        recorder.begin(call_id="second_synthetic", **kwargs)
