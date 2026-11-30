# coding: utf-8

"""``guardrail/acceptor.py`` 的确认受理件（Feat-DFX-003b，M1，§4.6.3）。

覆盖 T59（归一到 approved/feedback/cancel 三键）、T67（动作词表 allow/reject/
cancel，未知不适用）、T94（feedback 按 U+0020 字符集裁剪，全角空格保留）。期望值
取自上游 ``PermissionConfirmResume`` 与详设 §4.6.3，不由实现推出。
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
    CANCELLED_DEFAULT_TEXT,
    PermissionConfirmAcceptor,
)

ACCEPTOR = PermissionConfirmAcceptor()


def test_allow_normalizes_to_approved_true():
    # T59：allow → approved=True、cancel=False、feedback 去首尾空白。
    result = ACCEPTOR.accept({"action": "allow", "tool_call_id": "t1", "feedback": "  ok  "})
    assert result == {
        "t1": result["t1"]
    }
    conf = result["t1"]
    assert conf.approved is True
    assert conf.cancel is False
    assert conf.feedback == "ok"


def test_reject_normalizes_to_approved_false_feedback_empty_when_absent():
    # T59：reject → approved=False；未给原因 feedback 落空串（框架给缺省）。
    conf = ACCEPTOR.accept({"action": "reject", "tool_call_id": "t2"})["t2"]
    assert conf.approved is False
    assert conf.cancel is False
    assert conf.feedback == ""


def test_cancel_normalizes_to_approved_false_cancel_true():
    # T59：cancel → approved=False 且 cancel=True。
    conf = ACCEPTOR.accept({"action": "cancel", "tool_call_id": "t3"})["t3"]
    assert conf.approved is False
    assert conf.cancel is True
    assert conf.feedback == CANCELLED_DEFAULT_TEXT  # 未给原因 → 上游缺省话术


def test_output_has_exactly_the_three_keys():
    # T59：产出的恢复输入只含 approved/feedback/cancel（auto_confirm、
    # persist_allow 恒默认假、不进结果）。
    result = ACCEPTOR.accept({"action": "allow", "tool_call_id": "t1"})
    conf = result["t1"]
    assert set(vars(conf)) == {"approved", "feedback", "cancel"}
    # 即便载荷里带了 auto_confirm/persist_allow，也不进结果。
    result = ACCEPTOR.accept(
        {"action": "allow", "tool_call_id": "t1", "auto_confirm": True, "persist_allow": True}
    )
    assert set(vars(result["t1"])) == {"approved", "feedback", "cancel"}


def test_action_vocabulary_allows_the_three_and_rejects_unknown():
    # T67：动作去空白、小写化后须属于 allow/reject/cancel，否则不适用。
    for action in ("allow", "reject", "cancel", " ALLOW ", "Reject", "CANCEL\t"):
        assert ACCEPTOR.accept({"action": action, "tool_call_id": "t"}) is not None
    for action in ("approve", "deny", "ok", "true", "", "   ", None):
        assert ACCEPTOR.accept({"action": action, "tool_call_id": "t"}) is None


def test_missing_or_blank_tool_call_id_is_not_applicable():
    # T67：tool_call_id 去空白后须非空，否则不适用。
    assert ACCEPTOR.accept({"action": "allow", "tool_call_id": "   "}) is None
    assert ACCEPTOR.accept({"action": "allow"}) is None
    assert ACCEPTOR.accept({"action": "allow", "tool_call_id": None}) is None
    # 正常：去空白后非空即受理。
    assert ACCEPTOR.accept({"action": "allow", "tool_call_id": " t1 "}) is not None


def test_feedback_trim_uses_u0020_set_and_preserves_fullwidth_space():
    # T94：feedback 按 U+0020 字符集去首尾空白，不用默认 str.strip()（它还会去
    # 全角空格等 Unicode 空白）。
    # 全角空格（U+3000）不在 U+0020 集合内，被保留。
    conf = ACCEPTOR.accept(
        {"action": "reject", "tool_call_id": "t", "feedback": "\u3000理由\u3000"}
    )["t"]
    assert conf.feedback == "\u3000理由\u3000"
    # 换行/制表/空格（均 ≤ U+0020）被去除。
    conf = ACCEPTOR.accept(
        {"action": "reject", "tool_call_id": "t", "feedback": "\n\trx\t\n"}
    )["t"]
    assert conf.feedback == "rx"
    # 不截断（长文本原样保留）。
    long_text = "x" * 10_000
    conf = ACCEPTOR.accept(
        {"action": "reject", "tool_call_id": "t", "feedback": long_text}
    )["t"]
    assert conf.feedback == long_text


def test_all_whitespace_feedback_treated_as_absent():
    # T94：全空白视同未给——取消落上游缺省话术，拒绝与允许落空串。
    conf = ACCEPTOR.accept(
        {"action": "cancel", "tool_call_id": "t", "feedback": "   "}
    )["t"]
    assert conf.feedback == CANCELLED_DEFAULT_TEXT
    conf = ACCEPTOR.accept(
        {"action": "reject", "tool_call_id": "t", "feedback": "\t \n"}
    )["t"]
    assert conf.feedback == ""
    conf = ACCEPTOR.accept({"action": "allow", "tool_call_id": "t", "feedback": "  "})["t"]
    assert conf.feedback == ""


def test_cancel_with_real_reason_keeps_it():
    # 取消给了真实原因（trim 后非空）→ 原样保留，不落缺省话术。
    conf = ACCEPTOR.accept(
        {"action": "cancel", "tool_call_id": "t", "feedback": " 不放心 "},
    )["t"]
    assert conf.cancel is True
    assert conf.feedback == "不放心"


def test_non_mapping_payload_is_not_applicable():
    # 载荷不是映射 → 不适用（受理件只认中立映射）。
    assert ACCEPTOR.accept(None) is None  # type: ignore[arg-type]
    assert ACCEPTOR.accept("allow") is None  # type: ignore[arg-type]


def test_acceptor_is_stateless_and_reusable():
    # 无状态：同一受理件可被并发/重复调用，结果只取决于载荷。
    first = ACCEPTOR.accept({"action": "allow", "tool_call_id": "t"})
    second = ACCEPTOR.accept({"action": "allow", "tool_call_id": "t"})
    assert first == second
