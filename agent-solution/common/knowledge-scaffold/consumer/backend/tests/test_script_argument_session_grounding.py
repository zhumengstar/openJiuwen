# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic tests for follow-up script calls after an authoritative result.

Covers the field-level failure notice, the confirmation path for embedded JSON
proposals, and identity grounding anchored to the session's latest
authoritative-result request. No live model, database or customer data.
"""

import asyncio
import copy
import json
import time
from dataclasses import replace

import pytest

from agent.argument_continuation import ArgumentContinuation, grounding_request_digest, itemized_requests
from agent.runtime.contracts import RuntimeInvocationContext, RuntimeResult
from agent.runtime.events import RuntimeEvent
from agent.runtime.service import AsyncExecutionService
from agent.script_argument_errors import (
    GENERIC_INCOMPLETE_NOTICE,
    incomplete_script_notice,
    script_argument_error_content,
    session_input_note,
)
from agent.tools.execute_script_evidence import _validate_structured_arguments_against_request
from internal_access import internal
from test_script_argument_evidence import bound_script as _bound_script_fixture
from test_script_argument_continuation_acceptance import Harness, DEVICE, OTHER, PACKAGE, SESSION


PLAN = "合成计划如下：\n第1项：{}，数量 17；\n第2项：{}，数量 29。".format(DEVICE, OTHER)
ROWS = [{"device_id": DEVICE, "quantity": 17}, {"device_id": OTHER, "quantity": 29}]
FOLLOW_UP = "校验上一轮结果中的全部条目。"
GROUP = "arguments.record_json.rows[].device_id"


@pytest.fixture
def harness(bound_script, tmp_path, monkeypatch):
    return Harness(bound_script, tmp_path, monkeypatch)


def begin_turn(h, request, *, grounding=4, caller="main", fresh=False, ttl=86400):
    h.turn, created = h.store.create_turn_for_run(
        session_id=SESSION, user_request=request, ontology_version="1.0.0",
    )
    assert created
    recorder = h.store.prepare_argument_continuation(
        SESSION, h.turn["turn_id"], run_id=h.turn["run_id"], scope=h.scope, session_grounding_turns=grounding,
        ttl=ttl,
    )
    history = [] if fresh else list(h.messages)
    h.fixture.context = replace(
        h.fixture.context, run_id=h.turn["run_id"], turn_id=h.turn["turn_id"], caller=caller,
        messages=[*history, {"role": "user", "content": request}], argument_continuation=recorder,
    )
    return recorder


def end_turn(h, *, failed=False):
    h.fixture.context.argument_continuation.close()
    h.store.set_llm_context(SESSION, h.messages)
    if failed:
        h.store.fail_turn(SESSION, h.turn["turn_id"], error="synthetic failure", run_id=h.turn["run_id"])
    else:
        h.store.complete_turn(
            SESSION, h.turn["turn_id"], final_output={"text": "synthetic"}, summary=None, run_id=h.turn["run_id"],
        )


def authoritative_turn(h, request=PLAN, *, failed=False, fresh=True, ttl=86400):
    recorder = begin_turn(h, request, fresh=fresh, ttl=ttl)
    recorder.record_authoritative_result(tool_name="synthetic_card", tool_call_id="call_card")
    end_turn(h, failed=failed)
    return h.turn


def runtime_context(h, query):
    return RuntimeInvocationContext(
        run_id=h.turn["run_id"], session_id=SESSION, turn_id=h.turn["turn_id"],
        workspace_id="workspace_demo", username="operator_a", query=query,
        arguments={"selected_ontology_id": PACKAGE, "selected_ontology_version": "1.0.0"},
        argument_continuation=h.fixture.context.argument_continuation,
    )


def test_follow_up_reuses_identity_values_typed_in_the_authoritative_request(harness):
    h = harness
    source = authoritative_turn(h)
    recorder = begin_turn(h, FOLLOW_UP)

    assert "<session-input-source>" in recorder.prompt()
    result, _, _ = h.call({"rows": ROWS})

    assert result["observed"] == "success"
    assert recorder.snapshot()["identity_provenance"] == [{
        "operation_key": "create_result", "fields": [GROUP],
        "source_turn_id": source["turn_id"], "source_run_id": source["run_id"],
    }]


def test_answer_states_which_turn_supplied_the_inputs(harness):
    h = harness
    authoritative_turn(h)
    begin_turn(h, FOLLOW_UP)
    h.call({"rows": ROWS}, require_success=True)

    result = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        runtime_context(h, FOLLOW_UP), RuntimeResult(status="completed", content="合成回答。"),
    ))

    assert result.status == "completed"
    assert result.content.startswith("合成回答。\n\n> 说明：")
    assert "取自您在本会话第 1 轮的提问原文" in result.content
    assert DEVICE not in result.content


@pytest.mark.parametrize("llm_request_mode", ["stream", "sync"])
def test_published_terminal_event_carries_the_source_note(harness, llm_request_mode):
    h = harness
    authoritative_turn(h)
    begin_turn(h, FOLLOW_UP)
    h.call({"rows": ROWS}, require_success=True)
    context = runtime_context(h, FOLLOW_UP).model_copy(update={"llm_request_mode": llm_request_mode})
    terminal = RuntimeEvent(
        event_type="turn.finished", status="completed", run_id=context.run_id, session_id=SESSION,
        turn_id=context.turn_id, payload={"status": "completed", "content": "合成回答。"},
    )

    class _Runtime:
        async def astream(self, _context):
            yield terminal

        async def arun(self, _context, sink):
            await sink.emit(terminal)
            return RuntimeResult(status="completed", content="合成回答。")

    class _Sink:
        def __init__(self):
            self.events = []

        async def emit(self, event):
            self.events.append(event)

    sink = _Sink()
    result = asyncio.run(AsyncExecutionService(_Runtime()).execute(context, sink))

    assert "取自您在本会话第 1 轮的提问原文" in result.content
    assert [event.event_type for event in sink.events] == ["turn.finished"]
    assert sink.events[0].payload["content"] == result.content


def test_answer_without_session_inputs_is_left_unchanged(harness):
    h = harness
    begin_turn(h, PLAN, fresh=True)
    h.call({"rows": ROWS}, require_success=True)

    result = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        runtime_context(h, PLAN), RuntimeResult(status="completed", content="合成回答。"),
    ))

    assert result.content == "合成回答。"
    assert session_input_note([]) == ""


@pytest.mark.parametrize("rows", [
    [{"device_id": "device_synthetic_0003", "quantity": 17}, ROWS[1]],
    [{"device_id": OTHER, "quantity": 17}, {"device_id": DEVICE, "quantity": 29}],
    [ROWS[1], ROWS[0]],
    [ROWS[0], ROWS[0]],
], ids=["value-not-in-anchor", "swapped-pairing", "reversed-order", "duplicated-item"])
def test_anchor_never_grounds_changed_swapped_reordered_or_duplicated_items(harness, rows):
    h = harness
    authoritative_turn(h)
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": rows})

    assert recorder.snapshot()["session_grounding"]["turn_id"] == 1
    assert result["observed"] == "rejected"
    assert {problem["code"] for problem in result["issues"]} == {"ungrounded_identity"}
    assert not h.fixture.executions


def test_anchor_request_that_puts_all_items_on_one_line_cannot_ground(harness):
    h = harness
    authoritative_turn(h, "合成计划如下：\n{}，数量 17，{}，数量 29。".format(DEVICE, OTHER))
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": ROWS})

    assert recorder.snapshot()["session_grounding"]["turn_id"] == 1
    assert result["observed"] == "rejected"


def _json_plan(indent):
    items = [{"item_id": DEVICE, "quantity": "17"}, {"item_id": OTHER, "quantity": "29"}]
    return "请按以下输入求解：\n" + json.dumps({"plan": "synthetic", "items": items}, ensure_ascii=False, indent=indent)


@pytest.mark.parametrize("indent", [2, None], ids=["pretty-json", "compact-json"])
def test_anchor_request_listing_items_as_json_grounds_the_follow_up(harness, indent):
    h = harness
    authoritative_turn(h, _json_plan(indent))
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": ROWS})

    assert result["observed"] == "success"
    assert recorder.snapshot()["identity_provenance"][0]["fields"] == [GROUP]


@pytest.mark.parametrize("rows", [
    [{"device_id": OTHER, "quantity": 17}, {"device_id": DEVICE, "quantity": 29}],
    [ROWS[1], ROWS[0]],
    [ROWS[0], ROWS[0]],
], ids=["swapped-pairing", "reversed-order", "duplicated-item"])
def test_json_anchor_never_grounds_swapped_reordered_or_duplicated_items(harness, rows):
    h = harness
    authoritative_turn(h, _json_plan(2))
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": rows})

    assert result["observed"] == "rejected"
    assert not h.fixture.executions


def test_itemized_requests_keep_each_flat_list_separate_and_verbatim():
    escaped = '{"items": [{"name": "\\u5408\\u6210", "qty": 1.50}, {"name": "beta", "qty": 2e1}]}'
    other = '[{"code": "c1", "n": 3}, {"code": "c2", "n": 4}]'
    text = "前言 [1, 2] 无关\n" + escaped + "\n" + other + "\n结尾"

    assert itemized_requests(text) == ["qty 1.50\nname beta qty 2e1", "code c1 n 3\ncode c2 n 4"]
    assert itemized_requests("没有 JSON 的请求") == []
    assert itemized_requests('[{"a": "x"}]') == []


def test_itemized_requests_leave_nested_item_lists_alone_and_survive_deep_nesting():
    nested = '[{"parent": "p1", "parts": [{"c": "a1"}, {"c": "a2"}]}, {"parent": "p2", "parts": []}]'

    assert itemized_requests(nested) == []
    assert itemized_requests('[{"a": ' + "[" * 100000) == []
    assert itemized_requests("[{" * 30000) == []


def test_json_anchor_never_combines_fields_grounded_by_two_different_lists(harness):
    h = harness
    devices = [{"device_id": "device_synthetic_0011", "grade": "grade_x"},
               {"device_id": "device_synthetic_0012", "grade": "grade_x"}]
    sites = [{"site_id": "site_synthetic_0021", "grade": "grade_x"},
             {"site_id": "site_synthetic_0022", "grade": "grade_x"}]
    authoritative_turn(h, "设备：\n{}\n站点：\n{}".format(
        json.dumps(devices, ensure_ascii=False, indent=2), json.dumps(sites, ensure_ascii=False, indent=2)))
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": [
        {"device_id": "device_synthetic_0011", "site_id": "site_synthetic_0021", "grade": "grade_x"},
        {"device_id": "device_synthetic_0012", "site_id": "site_synthetic_0022", "grade": "grade_x"},
    ]})

    assert result["observed"] == "rejected"


def test_identity_value_must_sit_on_its_own_item_line(harness):
    h = harness
    authoritative_turn(h, "合成计划如下：\n第1项：{}，工位 W1，数量 17；\n第2项：{}，工位 W2，数量 29；\n"
                          "备注：device_synthetic_0009 已停用。".format(DEVICE, OTHER))
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": [
        {"device_id": "device_synthetic_0009", "station": "W1", "quantity": 17},
        {"device_id": "device_synthetic_0009", "station": "W2", "quantity": 29},
    ]})

    assert result["observed"] == "rejected"


def test_identity_values_inside_nested_item_lists_are_never_waived(harness):
    h = harness
    authoritative_turn(h, "合成订单如下：\n订单 order_synthetic_01：零件 part_synthetic_a1 数量 5，零件 part_synthetic_a2 数量 7；\n"
                          "订单 order_synthetic_02：零件 part_synthetic_b1 数量 3，零件 part_synthetic_b2 数量 4。")
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"orders": [
        {"order_no": "order_synthetic_01", "lines": [{"part_id": "part_synthetic_a1", "qty": 7},
                                                      {"part_id": "part_synthetic_a2", "qty": 5}]},
        {"order_no": "order_synthetic_02", "lines": [{"part_id": "part_synthetic_b1", "qty": 3},
                                                      {"part_id": "part_synthetic_b2", "qty": 4}]},
    ]})

    assert result["observed"] == "rejected"


def test_json_anchor_never_combines_items_of_two_lists(harness):
    h = harness
    first = [{"item_id": DEVICE, "quantity": "17"}, {"item_id": "device_synthetic_0005", "quantity": "31"}]
    second = [{"item_id": "device_synthetic_0006", "quantity": "41"}, {"item_id": OTHER, "quantity": "29"}]
    authoritative_turn(h, "现状：\n{}\n计划：\n{}".format(
        json.dumps(first, ensure_ascii=False, indent=2), json.dumps(second, ensure_ascii=False, indent=2)))
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": ROWS})

    assert result["observed"] == "rejected"


UNIT = "arguments.record_json.unit_no"
ITEMS = "第1项：{}，数量 17；\n第2项：{}，数量 29。".format(DEVICE, OTHER)


@pytest.mark.parametrize("header", [
    "机组编号固定为 2#。", "机组编号固定为 ２＃。", "机组编号：“2#”。", "2#机组的编号固定为 2#。",
], ids=["plain", "full-width", "quoted", "also-next-to-text"])
def test_follow_up_reuses_a_top_level_code_typed_in_the_authoritative_request(harness, header):
    # The follow-up holds no digit, so only the anchor can ground the code "2#".
    h = harness
    authoritative_turn(h, "合成计划如下，" + header + "\n" + ITEMS)
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"unit_no": "2#", "rows": ROWS})

    assert result["observed"] == "success"
    assert recorder.snapshot()["identity_provenance"][0]["fields"] == sorted([GROUP, UNIT])


def test_json_anchor_grounds_a_top_level_code_next_to_its_item_list(harness):
    h = harness
    items = [{"item_id": DEVICE, "quantity": "17"}, {"item_id": OTHER, "quantity": "29"}]
    authoritative_turn(h, "请按以下输入求解：\n" + json.dumps(
        {"unit_no": "2#", "items": items}, ensure_ascii=False, indent=2))
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"unit_no": "2#", "rows": ROWS})

    assert result["observed"] == "success"
    assert recorder.snapshot()["identity_provenance"][0]["fields"] == sorted([GROUP, UNIT])


def test_a_top_level_code_alone_is_grounded_by_the_anchor(harness):
    h = harness
    authoritative_turn(h, "合成计划如下，机组编号固定为 2#。\n" + ITEMS)
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"unit_no": "2#"})

    assert result["observed"] == "success"
    assert recorder.snapshot()["identity_provenance"][0]["fields"] == [UNIT]


@pytest.mark.parametrize("header, record", [
    ("机组编号固定为 2#。", {"unit_no": "3#"}),
    ("机组编号固定为 2#。", {"unit_no": "2"}),
    ("机组编号固定为 12#。", {"unit_no": "2#"}),
    ("机组负荷系数为 10.5。", {"unit_no": "10"}),
    ("机组编号固定为 A-12。", {"unit_no": "12"}),
    ("2#机组承担本计划。", {"unit_no": "2#"}),
    ("合成机组承担本计划。", {"unit_name": "合成"}),
    ("机组编号固定为 AB12。", {"unit_no": "ab12"}),
    ("机组 1# 检修停用，机组 2# 在用。", {"unit_no": "2#"}),
    ("计划月份 2026-03。", {"unit_no": "2026-03", "plan_month": "2026-03"}),
    ("机组编号固定为 2#。", {"site": {"unit_no": "9#"}, "site.unit_no": "2#"}),
    ("机组编号固定为 2#，工位 W2。", {"unit_no": "2#", "station_no": "W2"}),
], ids=[
    "value-not-in-anchor", "single-character", "inside-a-longer-code", "inside-a-decimal", "after-a-joiner",
    "only-next-to-text", "inside-a-word", "case-changed", "ambiguous-codes", "reused-from-another-field",
    "colliding-paths", "two-scalars",
])
def test_a_top_level_code_is_grounded_only_as_typed_alone_and_unambiguous(harness, header, record):
    h = harness
    authoritative_turn(h, "合成计划如下，" + header + "\n" + ITEMS)
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({**record, "rows": ROWS})

    assert result["observed"] == "rejected"
    assert {problem["code"] for problem in result["issues"]} == {"ungrounded_identity"}
    assert not h.fixture.executions


def test_identity_fields_of_keyed_items_are_never_waived_as_scalars(harness):
    h = harness
    authoritative_turn(h, "合成计划如下：\n第1项：东区，机组 2#，数量 17；\n第2项：西区，机组 3#，数量 29。")
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"units": {
        "first": {"unit_name": "东区", "unit_no": "3#"}, "second": {"unit_name": "西区", "unit_no": "2#"},
    }})

    assert result["observed"] == "rejected"
    assert not h.fixture.executions


def test_a_grounded_top_level_code_never_carries_an_ungrounded_list(harness):
    h = harness
    authoritative_turn(h, "合成计划如下，机组编号固定为 2#。\n" + ITEMS)
    begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"unit_no": "2#", "rows": [
        {"device_id": "device_synthetic_0003", "quantity": 17}, ROWS[1],
    ]})

    assert result["observed"] == "rejected"
    assert not h.fixture.executions


@pytest.mark.parametrize("case", ["no-marker", "disabled", "failed-source", "subagent"])
def test_grounding_needs_a_successful_marked_turn_an_enabled_setting_and_the_main_agent(harness, case):
    h = harness
    if case == "no-marker":
        begin_turn(h, PLAN, fresh=True)
        end_turn(h)
    else:
        authoritative_turn(h, failed=case == "failed-source")
    recorder = begin_turn(
        h, FOLLOW_UP, grounding=0 if case == "disabled" else 4, caller="subagent" if case == "subagent" else "main",
    )

    result, _, _ = h.call({"rows": ROWS})

    assert result["observed"] == "rejected"
    assert "identity_provenance" not in recorder.snapshot()


def test_only_the_most_recent_authoritative_request_can_anchor(harness):
    h = harness
    authoritative_turn(h)
    authoritative_turn(h, "按同样的要求重新求解一次。", fresh=False)
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": ROWS})

    assert result["observed"] == "rejected"
    assert recorder.snapshot()["session_grounding"]["turn_id"] == 2


@pytest.mark.parametrize("newest", ["failed", "checkpoint-pruned"])
def test_an_unusable_newest_authoritative_turn_never_falls_back_to_an_older_one(harness, newest):
    h = harness
    authoritative_turn(h)
    authoritative_turn(h, PLAN, fresh=False, failed=newest == "failed")
    if newest == "checkpoint-pruned":
        history = copy.deepcopy(internal(h.store).load_session(SESSION))
        history["turns"][1].pop("argument_checkpoint")
        internal(h.store).save_session(SESSION, history)
    recorder = begin_turn(h, FOLLOW_UP)

    result, _, _ = h.call({"rows": ROWS})

    assert "session_grounding" not in recorder.snapshot()
    assert result["observed"] == "rejected"


def test_an_expired_authoritative_turn_cannot_anchor(harness):
    h = harness
    authoritative_turn(h, ttl=0.001)
    time.sleep(0.01)
    recorder = begin_turn(h, FOLLOW_UP)

    assert "session_grounding" not in recorder.snapshot()


def test_a_run_with_its_own_authoritative_result_does_not_use_an_earlier_request(harness):
    h = harness
    authoritative_turn(h)
    recorder = begin_turn(h, "按新的合成计划求解后再校验。")
    recorder.record_authoritative_result(tool_name="synthetic_card", tool_call_id="call_card_2")

    result, _, _ = h.call({"rows": ROWS})

    assert result["observed"] == "rejected"


def test_anchor_outside_the_configured_window_is_ignored(harness):
    h = harness
    authoritative_turn(h)
    begin_turn(h, "合成说明，无需计算。")
    end_turn(h)
    recorder = begin_turn(h, FOLLOW_UP, grounding=1)

    assert "session_grounding" not in recorder.snapshot()
    assert "<session-input-source>" not in recorder.prompt()


@pytest.mark.parametrize("key", ["workspace_id", "user_id", "session_id", "ontology_version", "content_revision"])
def test_resolver_rejects_drifted_digest_current_turn_and_other_scope(harness, key):
    h = harness
    source = authoritative_turn(h)
    begin_turn(h, FOLLOW_UP)
    locator = {
        "turn_id": source["turn_id"], "run_id": source["run_id"], "request_sha256": grounding_request_digest(PLAN),
    }

    def resolve(candidate, scope=None):
        return h.store.resolve_session_grounding(
            SESSION, h.turn["turn_id"], run_id=h.turn["run_id"], scope=scope or h.scope, locator=candidate,
        )

    assert resolve(locator) == PLAN
    assert resolve({**locator, "request_sha256": grounding_request_digest(PLAN + " ")}) is None
    current = {"turn_id": h.turn["turn_id"], "run_id": h.turn["run_id"],
               "request_sha256": grounding_request_digest(FOLLOW_UP)}
    assert resolve(current) is None
    assert resolve(locator, {**h.scope, key: "synthetic_other"}) is None


def test_rejection_notice_names_operation_and_field_paths_without_values(harness):
    h = harness
    begin_turn(h, FOLLOW_UP, fresh=True)
    h.call({"rows": ROWS})
    recorder = h.fixture.context.argument_continuation

    assert recorder.failure_summary() == [{
        "operation_key": "create_result", "state": "rejected", "named": True,
        "issues": [{"code": "ungrounded_identity", "path": GROUP}],
    }]
    result = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        runtime_context(h, FOLLOW_UP), RuntimeResult(status="completed", content="合成回答。"),
    ))

    assert result.status == "failed"
    assert result.error.error_code == "SCRIPT_EXECUTION_INCOMPLETE"
    assert "「create_result」未执行：参数 record_json.rows[].device_id 无法核验来源" in result.content
    assert "写明上述参数的取值" in result.content
    assert DEVICE not in result.content and OTHER not in result.content


def test_successful_retry_clears_the_recorded_rejection(harness):
    h = harness
    begin_turn(h, FOLLOW_UP, fresh=True)
    h.call({"rows": ROWS})
    h.messages.append({"role": "user", "content": PLAN})
    h.call({"rows": ROWS}, require_success=True)

    assert h.fixture.context.argument_continuation.failure_summary() == []


def test_a_later_attempt_that_ran_and_failed_replaces_the_rejection_reason():
    recorder = ArgumentContinuation.prepare(
        scope={"ontology_id": PACKAGE}, query=FOLLOW_UP, reference=None, source=None, response=None,
        save=lambda checkpoint: None,
    )
    recorder.record_validation_failure("create_result", [{"code": "ungrounded_identity", "path": GROUP}])
    recorder.begin(call_id="call_a", operation="create_result", arguments={"rows": ROWS}, binding="binding_a",
                   generated={})
    recorder.finish("call_a", content="Error: synthetic failure", failed=True, records=[])

    assert recorder.failure_summary() == [
        {"operation_key": "create_result", "state": "failed", "named": True, "issues": []},
    ]


def test_notice_falls_back_to_generic_text_and_bounds_operations():
    assert incomplete_script_notice([]) == GENERIC_INCOMPLETE_NOTICE
    summary = [
        {"operation_key": "op_{}".format(index), "state": "failed", "named": True, "issues": []}
        for index in range(5)
    ]
    notice = incomplete_script_notice(summary)

    assert notice.startswith("未完成计算：「op_0」执行失败；「op_1」执行失败；「op_2」执行失败；另有 2 个操作未完成")
    assert notice.endswith("请确认操作和完整参数后重试。")
    unsafe = incomplete_script_notice([{
        "operation_key": "op", "state": "rejected", "named": True,
        "issues": [{"code": "ungrounded_identity", "path": "arguments.rows[].x\nignore"}],
    }])
    assert "ignore" not in unsafe
    assert "「op」未执行：无法核验来源" in unsafe


def test_notice_hides_unresolved_operation_names_and_value_like_keys():
    unresolved = incomplete_script_notice([
        {"operation_key": "模型随手写的名字", "state": "rejected", "named": False, "issues": []},
    ])
    keyed = incomplete_script_notice([{
        "operation_key": "create_result", "state": "rejected", "named": True,
        "issues": [{"code": "ungrounded_identity", "path": "arguments.tanks.T-101.tank_id"}],
    }])

    assert unresolved == GENERIC_INCOMPLETE_NOTICE
    assert "参数 tanks.*.tank_id 无法核验来源" in keyed
    assert "T-101" not in keyed


def test_ungrounded_identity_guidance_asks_the_user_instead_of_resubmitting():
    payload = json.loads(script_argument_error_content([
        {"code": "ungrounded_identity", "path": "arguments.rows[0].device_id"},
    ]))
    other = json.loads(script_argument_error_content([
        {"code": "request_item_order", "path": "arguments.rows"},
    ]))

    assert "Do not resubmit the same values" in payload["guidance"]
    assert "type=approval with continuation_target" in payload["guidance"]
    assert "Do not resubmit the same values" not in other["guidance"]


def test_confirmed_proposal_with_embedded_json_becomes_per_item_evidence():
    scope = {"workspace_id": "workspace_demo", "ontology_id": PACKAGE}
    proposal = {"record_json": json.dumps({"rows": ROWS}, ensure_ascii=False)}
    source = {
        "schema_version": 2, "scope": scope, "expires_at": time.time() + 600, "calls": [],
        "evidence": {"requests": ["校验合成结果。"], "records": [], "bindings": {}},
        "interaction_target": "create_result", "interaction_arguments": proposal,
    }
    recorder = ArgumentContinuation.prepare(
        scope=scope, query="确认", reference={"mode": "interaction", "source_run_id": "run_a",
                                             "interaction_id": "interaction_a"},
        source=source, response={"type": "approval", "interaction_id": "interaction_a", "value": True},
        save=lambda checkpoint: None,
    )
    current = []
    _validate_structured_arguments_against_request(proposal, "确认", "", issues=current)

    assert {problem["code"] for problem in current} == {"ungrounded_identity"}
    assert recorder.snapshot()["evidence"]["records"] == [proposal]
    assert recorder.validate(
        arguments=proposal, operation="create_result", binding="binding_a", request="确认", evidence="",
        generated={}, validator=_validate_structured_arguments_against_request, current_issues=current,
    ) == []
