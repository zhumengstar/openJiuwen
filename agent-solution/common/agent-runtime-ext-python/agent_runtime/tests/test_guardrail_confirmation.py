# coding: utf-8

"""``application/guardrail_confirmation.py`` 的确认手剥与受理（Feat-DFX-003b，M1，§4.6）。

覆盖 T56（多份确认载荷剥除全部、不遇首份即停）、T57（清洗落点：数据片段剥除
+ 文本占位清除）、T62（来路校验③：标识不在待决清单）、T64（来路校验②：待决
种类非权限确认）、T91（占位文本受理成功后清除）、T98（缺受理件只剥除不受理）、
§4.6.6（文本通道显式封堵）。期望值取自详设 §4.6，不由实现推出。
"""
from __future__ import annotations

from dataclasses import asdict

from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
    PermissionConfirmAcceptor,
)
from agent_runtime.application.guardrail_confirmation import (
    GuardrailConfirmationHandoff,
    HandoffOutcome,
)

ACCEPTOR = PermissionConfirmAcceptor()


def _data_part(confirm):
    return {"kind": "data", "data": {"guardrail_confirm": confirm}}


def _text_part(text):
    return {"kind": "text", "text": text}


def _handoff(acceptor=ACCEPTOR, close_text_channel=True):
    return GuardrailConfirmationHandoff(
        acceptor=acceptor, close_text_channel=close_text_channel
    )


def test_strips_all_guardrail_confirm_parts_not_just_first():
    # T56：剥除所有找到的 guardrail_confirm 片段（不遇首份即停）。
    parts = [
        _text_part("allow"),
        _data_part({"action": "allow", "tool_call_id": "t1"}),
        _data_part({"action": "reject", "tool_call_id": "t2"}),
        _text_part("hi"),
    ]
    result = _handoff().apply(
        text="allow", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    # 两份数据片段都被剥除（不遇首份即停）；多份不受理 → 占位文本 "allow" 保留；
    # 普通文本 "hi" 保留。
    assert result.parts == (_text_part("allow"), _text_part("hi"))
    # 多份载荷 → 一律不受理（只剥除）。
    assert result.outcome is HandoffOutcome.NONE
    assert result.confirmations == {}


def test_single_payload_accepted_and_placeholder_cleared():
    # T91：受理成功时，占位文本片段（动作名）与 guardrail_confirm 数据片段一并清除。
    parts = [_text_part("allow"), _data_part({"action": "allow", "tool_call_id": "t1"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    assert result.outcome is HandoffOutcome.RESUMED
    assert result.parts == ()
    assert "t1" in result.confirmations
    assert result.confirmations["t1"]["approved"] is True


def test_cancel_payload_gives_cancelled_outcome():
    parts = [_text_part("cancel"), _data_part({"action": "cancel", "tool_call_id": "t1"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    assert result.outcome is HandoffOutcome.CANCELLED
    assert result.parts == ()
    assert result.confirmations["t1"]["cancel"] is True


def test_validation_c_tool_call_id_not_in_pending():
    # T62：待决清单里没有这个标识 → 不受理，只剥除并记警告。
    parts = [_data_part({"action": "allow", "tool_call_id": "t9"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    assert result.outcome is HandoffOutcome.NONE
    assert result.confirmations == {}
    # 仍剥除该数据片段。
    assert result.parts == ()


def test_validation_b_pending_kind_not_permission_ask():
    # T64：待决种类不是权限确认（如其它中断）→ 不受理。
    parts = [_data_part({"action": "allow", "tool_call_id": "t1"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "other_interrupt_kind"}
    )
    assert result.outcome is HandoffOutcome.NONE
    assert result.confirmations == {}


def test_non_resume_request_is_strip_only():
    # §4.6.1：非续接请求（stream_query）只剥除，一律不受理。
    parts = [_data_part({"action": "allow", "tool_call_id": "t1"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=False, pending={"t1": "tool_permission_ask"}
    )
    assert result.outcome is HandoffOutcome.NONE
    assert result.confirmations == {}
    assert result.parts == ()


def test_missing_acceptor_strips_but_does_not_accept():
    # T98 的受理件侧：缺受理件时只剥除、不受理（发现载荷记警告，不含载荷内容）。
    handoff = _handoff(acceptor=None)
    assert handoff.accepting is False
    parts = [_data_part({"action": "allow", "tool_call_id": "t1"})]
    result = handoff.apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    assert result.outcome is HandoffOutcome.NONE
    assert result.confirmations == {}
    assert result.parts == ()
    # 挂了受理件才受理。
    assert _handoff().accepting is True


def test_text_channel_closure_nuls_confirm_like_json():
    # §4.6.6：整段恰为确认 JSON 对象 → 置空并记警告（仅护栏启用时 close=True）。
    json_text = '{"approved": true, "tool_call_id": "t1"}'
    result = _handoff(close_text_channel=True).apply(
        text=json_text, parts=[], is_resume=True, pending={}
    )
    assert result.text == ""
    # close=False 时不封堵（未启用护栏的零开销路径）。
    result = _handoff(close_text_channel=False).apply(
        text=json_text, parts=[], is_resume=True, pending={}
    )
    assert result.text == json_text
    # 非 JSON 对象文本不被封堵。
    result = _handoff(close_text_channel=True).apply(
        text="please allow", parts=[], is_resume=True, pending={}
    )
    assert result.text == "please allow"


def test_text_channel_closure_requires_any_confirm_key():
    # 恰为 JSON 对象但无确认键 → 不封堵。
    result = _handoff(close_text_channel=True).apply(
        text='{"foo": "bar"}', parts=[], is_resume=True, pending={}
    )
    assert result.text == '{"foo": "bar"}'


def test_placeholder_not_cleared_when_not_accepted():
    # 占位清除只在受理成功时；不受理时占位文本片段保留（只剥除数据片段）。
    parts = [_text_part("allow"), _data_part({"action": "allow", "tool_call_id": "t9"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    # t9 不在待决清单 → 不受理 → 占位 "allow" 文本片段保留。
    assert result.outcome is HandoffOutcome.NONE
    assert result.parts == (_text_part("allow"),)


def test_multiple_payloads_do_not_accept_even_if_valid():
    # 两份有效载荷仍不受理（多份即非法输入）。
    parts = [
        _data_part({"action": "allow", "tool_call_id": "t1"}),
        _data_part({"action": "reject", "tool_call_id": "t1"}),
    ]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    assert result.outcome is HandoffOutcome.NONE
    assert result.confirmations == {}
    assert result.parts == ()


def test_apply_is_pure_and_does_not_mutate_inputs():
    # 纯函数：不修改入参 parts / pending。
    data_part = _data_part({"action": "allow", "tool_call_id": "t1"})
    parts = [_text_part("allow"), data_part]
    pending = {"t1": "tool_permission_ask"}
    _handoff().apply(text="", parts=parts, is_resume=True, pending=pending)
    assert len(parts) == 2  # 入参未被修改
    assert "guardrail_confirm" in parts[1]["data"]
    assert pending == {"t1": "tool_permission_ask"}


def test_result_parts_is_tuple_preserving_order():
    # 清洗后的片段是元组、顺序不变。
    parts = [
        _text_part("a"),
        _data_part({"action": "allow", "tool_call_id": "t1"}),
        _text_part("b"),
    ]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"t1": "tool_permission_ask"}
    )
    assert result.parts == (_text_part("a"), _text_part("b"))

# ── T64：校验不过时警告写明是哪一条、不含载荷内容 ────────────────


def test_t64_warning_names_the_failed_check_and_omits_payload(caplog):
    """T64：任一校验不过 → 警告含「哪一条」与调用标识，**不含载荷内容**。

    权威：§4.6.2/§4.6.4。期望值取自详设，不由实现推出：
    - 触发校验①（不是续接请求）与校验②（待决种类非权限确认）各一次；
    - 两次警告正文里都不得出现载荷里的可识别内容（这里用 `SECRET_VALUE` 标记）。
    """
    import logging

    secret = "SECRET_VALUE_9f3a"
    payload = {"action": "allow", "tool_call_id": "call-1", "note": secret}
    parts = [_data_part(payload)]

    with caplog.at_level(logging.WARNING, logger="agent_runtime.application.guardrail_confirmation"):
        # 校验①：非续接请求
        first = _handoff().apply(
            text="", parts=parts, is_resume=False, pending={"call-1": "tool_permission_ask"}
        )
        # 校验②：待决种类不是权限确认
        second = _handoff().apply(
            text="", parts=parts, is_resume=True, pending={"call-1": "client_tool"}
        )

    assert first.outcome is HandoffOutcome.NONE
    assert second.outcome is HandoffOutcome.NONE

    logged = " ".join(r.getMessage() for r in caplog.records)
    assert logged, "校验不过必须记警告（不抛错、不静默）"
    assert "call-1" in logged, f"警告要点名调用标识：{logged}"
    assert secret not in logged, f"警告不得含载荷内容：{logged}"


# ── T98：护栏未启用时已产生的挂起，之后启用 → 不受理 ──────────────


def test_t98_pending_without_kind_marker_is_not_accepted():
    """T98：中断项没有 `_interrupt_kind` 标记（护栏未启用时产生）→ 不受理。

    第二条来路校验不过：剥除照做、记警告、按普通中断恢复处理（§11.2）。
    期望值取自详设：不受理（outcome NONE）且数据片段仍被剥除。
    """
    parts = [_data_part({"action": "allow", "tool_call_id": "call-1"})]
    result = _handoff().apply(
        text="", parts=parts, is_resume=True, pending={"call-1": ""}
    )
    assert result.outcome is HandoffOutcome.NONE, "种类标记缺失时不得受理"
    assert result.confirmations == {}
    assert result.parts == (), "剥除照做：确认数据片段不留在请求里"


# ── T59：应答里的 auto_confirm / persist_allow 被忽略 ────────────


def test_t59_auto_confirm_and_persist_allow_are_ignored():
    """T59：应答带 `auto_confirm`、`persist_allow` → 被忽略。

    权威：§4.7.2（受理件输出只有三键：approved/feedback/cancel），
    两者恒为默认假、不进结果，因此「同会话再次调用同一工具仍请求确认」
    在结构上成立（没有可持久化的放行状态）。
    """
    payload = {
        "action": "allow",
        "tool_call_id": "call-1",
        "auto_confirm": True,
        "persist_allow": True,
    }
    accepted = ACCEPTOR.accept(payload)
    assert accepted, "合法动作应受理"
    (confirmation,) = accepted.values()
    assert confirmation.approved is True
    result = asdict(confirmation)
    assert set(result) == {"approved", "feedback", "cancel"}, f"输出只许三键：{sorted(result)}"
    assert "auto_confirm" not in result and "persist_allow" not in result
