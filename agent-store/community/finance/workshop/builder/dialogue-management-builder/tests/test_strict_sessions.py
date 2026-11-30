import pytest
from dialogue_management_builder.strict_strategy import strict_decision
from dialogue_management_builder.scenario_loader import approved_reply
from dialogue_management_builder.business_guard import validate_reply
from dialogue_management_builder.session_models import Turn
from test_autonomous_sessions import (
    FixedModel,
    decision,
    fact,
    session,
    prepared_plan,
    retract,
)


def step(s, text, ref, fs=None, **kw):
    out = strict_decision(s, text, ref, FixedModel(decision(fs, **kw)))
    s.turns.append(Turn(turn_id=ref, utterance=text))
    return out


def test_strict_model_semantics_with_explicit_state_nodes():
    s = session()
    s.mode = "strict"
    assert (
        step(s, "是我", "customer-1", [fact("identity", "本人", "是我")])["action"]
        == "consent"
    )
    assert (
        step(
            s,
            "现在可以说，周五处理",
            "customer-2",
            [
                fact("consent", "同意", "现在可以说", "customer-2"),
                fact("plan_time", "周五", "周五处理", "customer-2"),
            ],
        )["action"]
        == "confirm_plan"
    )
    assert (
        step(
            s,
            "对的",
            "customer-3",
            [fact("plan_confirmed", "已确认", "对的", "customer-3")],
        )["action"]
        == "contact"
    )
    assert (
        step(
            s,
            "下午联系我",
            "customer-4",
            [fact("callback_time", "下午", "下午联系我", "customer-4")],
        )["action"]
        == "complete"
    )


def test_model_cannot_jump_over_unmet_strict_condition():
    s = session()
    s.mode = "strict"
    out = step(
        s,
        "下午联系我",
        "customer-1",
        [fact("callback_time", "下午", "下午联系我")],
        action="complete",
    )
    assert out["action"] == "identity"
    assert s.status != "complete"


@pytest.mark.parametrize(
    "text", ["周五的安排取消，我还没想好", "周五不行了，具体时间我还没定"]
)
def test_strict_uses_model_withdrawal_to_reopen_plan(text):
    s = prepared_plan()
    s.mode = "strict"
    out = step(s, text, "customer-3", retractions=[retract(s, text)])
    assert out["action"] == "plan"
    assert "plan_confirmed" not in s.active_facts()


@pytest.mark.parametrize("text", ["不要撤回周五的安排", "不是要取消周五的计划"])
def test_no_keyword_withdrawal_when_model_interprets_continuation(text):
    s = prepared_plan()
    s.mode = "strict"
    assert step(s, text, "customer-3")["action"] == "contact"
    assert "plan_confirmed" in s.active_facts()


def test_changed_plan_needs_new_confirmation_and_callback_does_not_replace_plan():
    s = prepared_plan()
    s.mode = "strict"
    step(
        s,
        "改成周一处理，下午联系我",
        "customer-3",
        [
            fact("plan_time", "周一", "周一处理", "customer-3"),
            fact("callback_time", "下午", "下午联系我", "customer-3"),
        ],
    )
    assert s.current_node == "confirm_plan"
    step(
        s,
        "对的",
        "customer-4",
        [fact("plan_confirmed", "已确认", "对的", "customer-4")],
    )
    assert s.status == "complete"


@pytest.mark.parametrize(
    "text,event",
    [
        ("不是本人", "wrong_person"),
        ("我要投诉", "complaint"),
        ("不用再打了", "refused"),
        ("结束通话", "end"),
    ],
)
def test_model_interruption_has_priority(text, event):
    s = session()
    s.mode = "strict"
    out = step(
        s,
        text,
        "customer-1",
        interruption={"kind": event, "source_ref": "customer-1", "quote": text},
    )
    assert out["action"] == event and s.status == "ended"


@pytest.mark.parametrize(
    "text",
    [
        "如果不是本人，会怎么处理？",
        "我不是要投诉，只是想问还款日期",
        "我不想结束通话，还没说完",
    ],
)
def test_no_keyword_interruption(text):
    s = session()
    s.mode = "strict"
    out = step(s, text, "customer-1")
    assert s.status != "ended" and out["action"] == "identity"


def test_strict_reply_is_approved_asset_and_output_gate_still_applies():
    s = session()
    text, ref = approved_reply(s.scenario_snapshot, s.session_id, "identity")
    assert ref["script_id"] == "DUAL-identity"
    validate_reply(text, s.scenario_snapshot, False)
    with pytest.raises(ValueError):
        validate_reply("您的欠款是1200元", s.scenario_snapshot, False)
    with pytest.raises(ValueError):
        validate_reply("保证给您减免", s.scenario_snapshot, True)
    s.scenario_snapshot["utterances"]["identity"]["status"] = "draft"
    with pytest.raises(Exception):
        approved_reply(s.scenario_snapshot, s.session_id, "identity")
