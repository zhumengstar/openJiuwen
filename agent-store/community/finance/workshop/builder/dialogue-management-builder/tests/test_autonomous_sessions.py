from copy import deepcopy
import json
import pytest
from dialogue_management_builder.autonomous_strategy import autonomous_decision
from dialogue_management_builder.model_port import ModelFailure
from dialogue_management_builder.scenario_loader import load_scenarios
from dialogue_management_builder.session_models import (
    DialogueSession,
    remember,
    refresh_progress,
    Turn,
)


def fact(key, value, quote, source="customer-1"):
    return dict(key=key, value=value, quote=quote, source_ref=source)


def decision(facts=None, **kw):
    return {
        "reply": "请确认处理安排。",
        "action": "confirm",
        "basis": "根据客户表达继续确认。",
        "facts": facts or [],
        "retractions": [],
        "interruption": None,
        **kw,
    }


class FixedModel:
    """显式合成模型夹具；不执行任何生产语义规则。"""

    model = "synthetic-flash"

    def __init__(self, result, audit=True):
        self.result, self.audit, self.calls = result, audit, 0

    def complete(self, messages):
        self.calls += 1
        audit_call = "独立语义核验器" in messages[0]["content"]
        result = (
            {"supported": self.audit, "reason": "合成核验结果"}
            if audit_call
            else self.result
        )
        return result, {
            "calls": 1,
            "status": "complete",
            "requested_model": self.model,
            "actual_model": self.model,
            "elapsed_ms": 1,
            "usage": {"prompt_tokens": 10, "completion_tokens": 5},
        }


class JourneyModel(FixedModel):
    """固定合成响应，仅供装配/持久化回归；真实语义另跑官方 Flash。"""

    def __init__(self):
        super().__init__(decision())

    def complete(self, messages):
        if "独立语义核验器" not in messages[0]["content"]:
            ctx = json.loads(messages[-1]["content"])
            ctx = ctx.get("dialogue", ctx)
            text = ctx["current_customer"]["text"]
            ref = ctx["current_customer"]["source_ref"]
            table = {
                "是我，现在可以说，周五处理": [
                    ("identity", "本人", "是我"),
                    ("consent", "同意", "现在可以说"),
                    ("plan_time", "周五", "周五处理"),
                ],
                "对的": [("plan_confirmed", "已确认", "对的")],
                "下午联系我": [("callback_time", "下午", "下午联系我")],
                "改成周一处理，下午联系我": [
                    ("plan_time", "周一", "周一处理"),
                    ("callback_time", "下午", "下午联系我"),
                ],
            }
            self.result = decision(
                [fact(k, v, q, ref) for k, v, q in table.get(text, [])]
            )
            if text == "不是本人，请不要联系":
                self.result["interruption"] = {
                    "kind": "wrong_person",
                    "source_ref": ref,
                    "quote": text,
                }
        return super().complete(messages)


def session():
    s = DialogueSession(
        session_id="s",
        mode="autonomous",
        scenario_snapshot=deepcopy(load_scenarios()["repayment-reminder"]),
    )
    refresh_progress(s)
    return s


def prepared_plan():
    s = session()
    for k, v, ref, q in [
        ("identity", "本人", "customer-1", "是我"),
        ("consent", "同意", "customer-1", "现在可以说"),
        ("plan_time", "周五", "customer-1", "周五处理"),
        ("plan_confirmed", "已确认", "customer-2", "对的"),
    ]:
        remember(s, k, v, ref, q)
    s.turns = [
        Turn(turn_id="customer-1", utterance="是我，现在可以说，周五处理"),
        Turn(turn_id="customer-2", utterance="对的"),
    ]
    refresh_progress(s)
    return s


def retract(s, text, source="customer-3"):
    return {
        "fact_id": s.active_facts()["plan_time"].fact_id,
        "source_ref": source,
        "quote": text,
    }


def test_free_order_records_goals_without_fixed_node():
    s = session()
    text = "是我，现在可以说，周五处理，下午联系我"
    fs = [
        fact("identity", "本人", "是我"),
        fact("consent", "同意", "现在可以说"),
        fact("plan_time", "周五", "周五处理"),
        fact("callback_time", "下午", "下午联系我"),
    ]
    model = FixedModel(decision(fs, action="confirm"))
    out = autonomous_decision(s, text, "customer-1", model)
    assert s.current_node == "confirm"  # 自主行动，不是严格图的confirm_plan节点。
    assert s.gaps == ["确认处理计划"]
    assert out["model_receipt"]["calls"] == 2
    assert out["model_receipt"]["usage"]["prompt_tokens"] == 20


@pytest.mark.parametrize(
    "bad",
    [
        fact("identity", "本人", "是我", "assistant-1"),
        fact("plan_time", "周一", "周五"),
        fact("identity", "本人", "不存在的摘录"),
        fact("unknown", "未知", "是我"),
        fact("identity", "其他人", "是我"),
    ],
)
def test_structurally_invalid_model_evidence_rejected(bad):
    s = session()
    with pytest.raises(ModelFailure):
        autonomous_decision(
            s, "是我，周五处理", "customer-1", FixedModel(decision([bad]))
        )
    assert not s.facts


@pytest.mark.parametrize(
    "text,fs",
    [
        ("不是我", [fact("identity", "本人", "是我")]),
        ("我不打算周五处理", [fact("plan_time", "周五", "周五")]),
        ("如果周五能处理就好了", [fact("plan_time", "周五", "周五")]),
        ("我不确认这个计划", [fact("plan_confirmed", "已确认", "确认")]),
    ],
)
def test_semantic_audit_rejects_plausible_but_unsupported_proposal(text, fs):
    s = session()
    with pytest.raises(ModelFailure, match="model-semantics-unverified") as err:
        autonomous_decision(
            s, text, "customer-1", FixedModel(decision(fs), audit=False)
        )
    assert not s.facts
    assert err.value.receipt["calls"] == 4


def test_completion_cannot_override_missing_goals():
    s = session()
    with pytest.raises(ModelFailure, match="model-completion-unsubstantiated"):
        autonomous_decision(
            s, "你好", "customer-1", FixedModel(decision(action="complete"))
        )
    assert not s.facts and s.status != "complete"


@pytest.mark.parametrize(
    "text", ["周五的安排取消，我还没想好", "周五不行了，具体时间我还没定"]
)
def test_model_retraction_invalidates_plan_and_dependent_confirmation(text):
    s = prepared_plan()
    out = autonomous_decision(
        s,
        text,
        "customer-3",
        FixedModel(decision(retractions=[retract(s, text)], action="clarify")),
    )
    assert "plan_time" not in s.active_facts()
    assert "plan_confirmed" not in s.active_facts()
    assert s.current_node == "clarify"
    assert s.status != "complete"
    assert out["model_receipt"]["calls"] == 2


@pytest.mark.parametrize("text", ["不要撤回周五的安排", "不是要取消周五的计划"])
def test_model_preserves_plan_when_customer_denies_retraction(text):
    s = prepared_plan()
    autonomous_decision(s, text, "customer-3", FixedModel(decision(action="collect")))
    assert s.active_facts()["plan_time"].value == "周五"
    assert "plan_confirmed" in s.active_facts()


def test_audit_rejects_omitted_withdrawal_before_state_changes():
    s = prepared_plan()
    with pytest.raises(ModelFailure, match="model-semantics-unverified"):
        autonomous_decision(
            s, "周五取消", "customer-3", FixedModel(decision(), audit=False)
        )
    assert "plan_time" in s.active_facts()  # 整批失败明确报错，不声称客户仍然同意。


def test_old_retracted_fact_cannot_be_reintroduced_from_old_evidence():
    s = prepared_plan()
    text = "取消周五的安排"
    autonomous_decision(
        s, text, "customer-3", FixedModel(decision(retractions=[retract(s, text)]))
    )
    s.turns.append(Turn(turn_id="customer-3", utterance=text))
    with pytest.raises(ModelFailure, match="model-stale-fact"):
        autonomous_decision(
            s,
            "我还没想好",
            "customer-4",
            FixedModel(decision([fact("plan_time", "周五", "周五处理")])),
        )
    autonomous_decision(
        s,
        "重新安排周五处理",
        "customer-4",
        FixedModel(decision([fact("plan_time", "周五", "周五处理", "customer-4")])),
    )
    assert s.active_facts()["plan_time"].source_ref == "customer-4"


def test_retraction_must_reference_current_customer_and_active_fact():
    s = prepared_plan()
    with pytest.raises(ModelFailure, match="model-retraction-invalid"):
        autonomous_decision(
            s,
            "取消",
            "customer-3",
            FixedModel(
                decision(
                    retractions=[
                        {
                            "fact_id": "missing",
                            "source_ref": "customer-3",
                            "quote": "取消",
                        }
                    ]
                )
            ),
        )
    assert "plan_confirmed" in s.active_facts()


def test_stale_confirmation_is_not_reused():
    s = prepared_plan()
    with pytest.raises(ModelFailure, match="model-confirmation-stale"):
        autonomous_decision(
            s,
            "改到周一",
            "customer-3",
            FixedModel(
                decision([fact("plan_confirmed", "已确认", "对的", "customer-2")])
            ),
        )


def test_interruption_must_have_current_customer_evidence():
    s = session()
    with pytest.raises(ModelFailure, match="model-interruption-invalid"):
        autonomous_decision(
            s,
            "你好",
            "customer-1",
            FixedModel(
                decision(
                    interruption={
                        "kind": "end",
                        "source_ref": "assistant-1",
                        "quote": "再见",
                    }
                )
            ),
        )


def test_model_can_revise_schema_error_once_without_partial_state():
    class RevisingModel(FixedModel):
        def complete(self, messages):
            if "独立语义核验器" not in messages[0]["content"]:
                payload = json.loads(messages[-1]["content"])
                self.result = decision([fact("identity", "本人", "是我")])
                if "revision_feedback" not in payload:
                    self.result["unexpected"] = "bad schema"
                else:
                    assert payload["revision_feedback"]["validation_errors"]
            return super().complete(messages)

    s = session()
    out = autonomous_decision(s, "是我", "customer-1", RevisingModel(decision()))
    assert len(s.facts) == 1
    assert out["model_receipt"]["calls"] == 3
    assert [r["attempt"] for r in out["model_receipt"]["stages"]] == [1, 2, 2]
