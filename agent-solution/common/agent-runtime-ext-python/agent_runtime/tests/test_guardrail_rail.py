# coding: utf-8

"""带护栏 Rail 判据（Feat-DFX-003b §4.5 / D1 / §4.5.5 / §4.5.7 / §12 的 T34 / T46 / T47 / T55）。

## 判什么

- **T34 失败关闭（C19）**：父类判定抛普通异常（非 AbortError）→ rail 转拒绝（文本
  ``[PERMISSION_DENIED] Guardrail evaluation failed``）+ 审计记 ``error_deny``；
  ``AbortError``（中断机制本身）原样上抛。
- **T46/T47/T55 确认中断成形（C09）**：父类返回「请求确认」（InterruptResult）→ rail
  就地补 ``metadata["_interrupt_kind"]`` + ``metadata["guardrail_ask"]``（含 6 字段）+
  ``message``（只点名工具）；不改判定（ASK 结论与父类一致）。
- **审计取回（§4.5.6）**：放行/拒绝/请求确认各交一条 ``GuardrailDecision``（结论种类
  与父类一致，命中串取捕获引擎结果）。

## 期望值来源

§4.5.5（失败关闭文本 + AbortError 原样上抛）、§4.5.7（中断成形 3 键 + message 形）、
§4.5.6（审计种类）。父类判定结论由框架给出（非我方断言）；本件只断言 rail 的三件事
不改有结论的判定。
"""

from __future__ import annotations

from types import SimpleNamespace
from typing import Any

import pytest
from openjiuwen.core.runner.callback.errors import AbortError
from openjiuwen.core.single_agent.interrupt.response import InterruptRequest
from openjiuwen.harness.rails.interrupt.interrupt_base import (
    ApproveResult,
    InterruptResult,
    RejectResult,
)
from openjiuwen.harness.rails.security.tool_security_rail import PermissionInterruptRail
from openjiuwen.harness.security.models import PermissionLevel, PermissionResult

from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (
    _LAST_PERMISSION_RESULT,
    GUARDRAIL_EVALUATION_FAILED_TEXT,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.rail import (
    _INTERRUPT_KIND_TOOL_PERMISSION_ASK,
    GuardedPermissionRail,
)
from agent_runtime.ports.guardrail import GuardrailDecision, GuardrailDecisionKind


class _FakeAudit:
    def __init__(self) -> None:
        self.decisions: list[GuardrailDecision] = []

    def on_decision(self, decision: GuardrailDecision) -> None:
        self.decisions.append(decision)


def _make_rail(audit: _FakeAudit, *, engine_config: dict | None = None) -> GuardedPermissionRail:
    from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (
        CapturingPermissionEngine,
    )

    config = engine_config or {
        "enabled": True,
        "schema": "tiered_policy",
        "permission_mode": "normal",
        "defaults": {"*": "allow"},
    }
    engine = CapturingPermissionEngine(config=config)
    return GuardedPermissionRail(config=config, engine=engine, audit=audit)


def _tool_call(name: str = "bash", args: dict | None = None, call_id: str = "t1") -> SimpleNamespace:
    return SimpleNamespace(name=name, id=call_id, arguments=(args or {}), args=(args or {}))


def _ctx(tool_call: SimpleNamespace) -> SimpleNamespace:
    inputs = SimpleNamespace(
        tool_call=tool_call,
        tool_name=tool_call.name,
        tool_args=getattr(tool_call, "arguments", {}),
    )
    return SimpleNamespace(inputs=inputs)


def test_t34_fail_closed_converts_exception_to_deny(monkeypatch):
    # 父类判定抛普通异常 → rail 转拒绝（失败关闭文本 + tool_message 同时置）+ 审计 error_deny
    # + 捕获已清（§4.5.5）。
    audit = _FakeAudit()
    rail = _make_rail(audit)

    async def _boom(self, **kwargs):
        raise ValueError("engine exploded")

    monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _boom)
    tc = _tool_call("bash", {"command": "ls"}, call_id="t1")
    decision = _run(rail.resolve_interrupt(_ctx(tc), tc, None, None))
    assert isinstance(decision, RejectResult), f"失败关闭应转拒绝，实际 {type(decision)}"
    assert decision.tool_result == GUARDRAIL_EVALUATION_FAILED_TEXT
    assert decision.tool_message is not None, "失败关闭必须同时置 tool_message（§4.5.5）"
    assert decision.tool_message.content == GUARDRAIL_EVALUATION_FAILED_TEXT
    assert decision.tool_message.tool_call_id == "t1"
    assert _LAST_PERMISSION_RESULT.get() is None, "失败关闭后捕获应已清"
    assert len(audit.decisions) == 1
    assert audit.decisions[0].kind == GuardrailDecisionKind.ERROR_DENY
    assert audit.decisions[0].origin == "evaluation"


def test_the_whitelist_flag_is_per_call_not_per_task(monkeypatch):
    """同一任务里连续两次判定：第一次白名单短路、第二次引擎拒绝 → 第二条必须是 `DENY`。

    标记若只在钩子里置真而没有逐次调用复位，第一次之后同任务内所有拒绝都会被误标成
    `SHORT_CIRCUIT_DENY`（命中串还会被盖成 `allowed_tools`），审计就分不清两种拒绝。
    这条判据把两次判定放在**同一个任务**里跑——真循环里两次工具调用各自在子任务里，
    泄漏未必发生，所以那里测不出这个洞。
    """
    from agent_runtime.adapters.outbound.agentcore.guardrail.engine import set_whitelist_rejected

    audit = _FakeAudit()
    rail = _make_rail(audit)
    calls = {"n": 0}

    async def _first_short_circuit_then_deny(self, **kwargs):
        calls["n"] += 1
        if calls["n"] == 1:
            set_whitelist_rejected(True)  # 等价于场景钩子拒绝并置标记
            return RejectResult(tool_result="[PERMISSION_DENIED] whitelist")
        return RejectResult(tool_result="[PERMISSION_DENIED] rule no_ls")

    monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _first_short_circuit_then_deny)
    tc = _tool_call("execute_cmd", {"command": "ls -l"})

    async def _two_calls() -> None:
        await rail.resolve_interrupt(_ctx(tc), tc, None, None)
        await rail.resolve_interrupt(_ctx(tc), tc, None, None)

    _run(_two_calls())

    kinds = [d.kind for d in audit.decisions]
    assert kinds == [GuardrailDecisionKind.SHORT_CIRCUIT_DENY, GuardrailDecisionKind.DENY], (
        f"第二次引擎拒绝被误标成白名单拒绝了：{kinds}"
    )
    assert audit.decisions[1].matched_rule != "allowed_tools", (
        f"引擎拒绝的命中串被上一格的白名单标记盖掉了：{audit.decisions[1].matched_rule!r}"
    )


def test_whitelist_rejection_is_short_circuit_deny(monkeypatch):
    # 白名单短路拒绝（同任务标记，§4.5.4/§4.5.6）→ 审计 SHORT_CIRCUIT_DENY（非引擎 DENY）。
    audit = _FakeAudit()
    rail = _make_rail(audit)
    # M3b-2 修正 ②：白名单拒绝不经引擎，用同任务 ContextVar 标记判定（非引擎命中串）。
    # **标记在本次调用内由场景钩子置真**（真实路径就是父类的解析流程里调钩子），
    # 不是在调用之前预设——rail 现在每次调用入口复位该标记，预设会被复位掉。
    from agent_runtime.adapters.outbound.agentcore.guardrail.engine import set_whitelist_rejected

    async def _deny(self, **kwargs):
        set_whitelist_rejected(True)  # 等价于场景钩子在父类解析路径里拒绝并置标记
        return RejectResult(tool_result="[PERMISSION_DENIED] not in allowed-tools")

    monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _deny)
    tc = _tool_call("mcp_free_search", {"query": "x"})
    decision = _run(rail.resolve_interrupt(_ctx(tc), tc, None, None))
    assert isinstance(decision, RejectResult)
    assert len(audit.decisions) == 1
    assert audit.decisions[0].kind == GuardrailDecisionKind.SHORT_CIRCUIT_DENY, (
        f"白名单拒绝应 SHORT_CIRCUIT_DENY，实际 {audit.decisions[0].kind}"
    )
    assert audit.decisions[0].matched_rule == "allowed_tools", (
        f"短路拒绝的命中串应是 allowed_tools：{audit.decisions[0].matched_rule!r}"
    )


def test_whitelist_no_marker_is_deny(monkeypatch):
    # 无白名单标记的拒绝 → 引擎 DENY（非 SHORT_CIRCUIT_DENY）。
    audit = _FakeAudit()
    rail = _make_rail(audit)

    async def _deny(self, **kwargs):
        return RejectResult(tool_result="[PERMISSION_DENIED] denied")

    monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _deny)
    tc = _tool_call("bash", {"command": "ls"})
    decision = _run(rail.resolve_interrupt(_ctx(tc), tc, None, None))
    assert isinstance(decision, RejectResult)
    assert len(audit.decisions) == 1
    assert audit.decisions[0].kind == GuardrailDecisionKind.DENY, f"无标记拒绝应 DENY，实际 {audit.decisions[0].kind}"


def test_abort_error_re_raised_not_deny(monkeypatch):
    # AbortError（中断机制本身）原样上抛，不转拒绝、不记审计。
    audit = _FakeAudit()
    rail = _make_rail(audit)

    async def _abort(self, **kwargs):
        raise AbortError("user aborted")

    monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _abort)
    tc = _tool_call("bash", {"command": "ls"})
    with pytest.raises(AbortError):
        _run(rail.resolve_interrupt(_ctx(tc), tc, None, None))
    assert audit.decisions == [], "AbortError 不应记审计"


def test_interrupt_forming_adds_metadata_and_message(monkeypatch):
    # 父类返回 InterruptResult（请求确认）→ rail 就地补 3 键 + message，不改 ASK 结论。
    audit = _FakeAudit()
    rail = _make_rail(audit)

    request = InterruptRequest(message="")
    parent_decision = InterruptResult(request=request)

    async def _ask(self, **kwargs):
        # M3b-2 修正 ①：clear-capture-pre 在 super() 前清，故 captured 须在 super() 内写
        # （模拟引擎 check_permission 写捕获）。
        asked = PermissionResult(
            permission=PermissionLevel.ASK, matched_rule="tiered_policy:rules:ask:rules[no_ls]"
        )
        _LAST_PERMISSION_RESULT.set(("bash", asked))
        return parent_decision

    monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _ask)
    tc = _tool_call("bash", {"command": "ls"})
    decision = _run(rail.resolve_interrupt(_ctx(tc), tc, None, None))
    assert isinstance(decision, InterruptResult), f"ASK 结论应与父类一致，实际 {type(decision)}"
    # 确认中断成形（§4.5.7）：3 键 + message 就地补，不改 ASK 结论。
    assert decision.request.metadata["_interrupt_kind"] == _INTERRUPT_KIND_TOOL_PERMISSION_ASK
    assert decision.request.metadata["guardrail_ask"]["decision"] == "ask"
    assert decision.request.message == "工具 bash 请求确认"
    # 审计记 ASK（与父类一致）。
    assert len(audit.decisions) == 1
    assert audit.decisions[0].kind == GuardrailDecisionKind.ASK
    # matched_rules 投影由 ask_shape 单测 + 引擎捕获路径覆盖（ContextVar 不跨协程传播，
    # 此处 monkeypatch 父类不经引擎，matched_rule 为空是预期，非缺陷）。
    _LAST_PERMISSION_RESULT.set(None)


def test_audit_kind_matches_parent_decision(monkeypatch):
    # 放行/拒绝各交一条审计（结论种类与父类一致）。
    for parent_kind, expected in (
        (ApproveResult(), GuardrailDecisionKind.ALLOW),
        (RejectResult(tool_result="[PERMISSION_DENIED] x"), GuardrailDecisionKind.DENY),
    ):
        audit = _FakeAudit()
        rail = _make_rail(audit)

        async def _ret(self, _d=parent_kind, **kwargs):
            return _d

        monkeypatch.setattr(PermissionInterruptRail, "resolve_interrupt", _ret)
        tc = _tool_call("bash", {"command": "ls"})
        decision = _run(rail.resolve_interrupt(_ctx(tc), tc, None, None))
        assert type(decision) is type(parent_kind), f"结论应与父类一致，实际 {type(decision)}"
        assert len(audit.decisions) == 1
        assert audit.decisions[0].kind == expected
        _LAST_PERMISSION_RESULT.set(None)


def _run(coro) -> Any:
    import asyncio

    return asyncio.run(coro)


# ── T50：确认终局的审计经适配子类走真恢复分支（§4.5.1 恢复分支状态表、§4.5.9） ─────────
#
# 父类、捕获型引擎都是真件：首判走引擎得「请求确认」，再以恢复输入走父类的真恢复分支。
# 期望值取自详设：终局记 `allow`／`deny`、`origin=confirmation`、每个终局恰一条、调用标识与
# 请求确认那条一致、`matched_rule` 用引擎纯函数再评估取回非空；命中串 `tools.<名>` 的形态取自
# §4.5.7 来源前缀表（`tools.` 开头为工具级规则）。

_ALLOW_INPUT = {"approved": True, "feedback": "", "cancel": False}
_REJECT_INPUT = {"approved": False, "feedback": "不行", "cancel": False}
_CANCEL_INPUT = {"approved": False, "feedback": "停下", "cancel": True}
_RESUME_INPUTS = (
    (_ALLOW_INPUT, GuardrailDecisionKind.ALLOW, ApproveResult),
    (_REJECT_INPUT, GuardrailDecisionKind.DENY, RejectResult),
    (_CANCEL_INPUT, GuardrailDecisionKind.DENY, RejectResult),
)


def _ask_config(tool_name: str) -> dict:
    """引擎原生配置：只对一个工具请求确认（无默认档，其余不设限）。"""
    return {
        "enabled": True,
        "schema": "tiered_policy",
        "permission_mode": "normal",
        "approval_overrides": [],
        "tools": {tool_name: "ask"},
    }


def _resume_ctx() -> SimpleNamespace:
    """父类真恢复分支读写的回调上下文：会话状态（自动确认记账）与 `extra`。"""
    state: dict = {}
    session = SimpleNamespace(get_state=state.get, update_state=state.update)
    return SimpleNamespace(session=session, extra={}, inputs=SimpleNamespace())


def _ask_then_resume(tool_name: str, engine_tool_name: str, user_input: dict) -> tuple:
    """首判请求确认，再以恢复输入恢复；返回（两次决策, 审计记录）。"""
    audit = _FakeAudit()
    rail = _make_rail(audit, engine_config=_ask_config(engine_tool_name))
    call = _tool_call(tool_name, {"command": "ls /tmp"}, call_id="call-1")
    ctx = _resume_ctx()

    async def _two_passes() -> tuple:
        first = await rail.resolve_interrupt(ctx, call, None, None)
        second = await rail.resolve_interrupt(ctx, call, user_input, None)
        return first, second

    decisions = _run(_two_passes())
    _LAST_PERMISSION_RESULT.set(None)
    return decisions, audit.decisions


@pytest.mark.parametrize(
    ("user_input", "expected_kind", "expected_type"),
    _RESUME_INPUTS,
    ids=["allow", "reject", "cancel"],
)
def test_t50_a_confirmation_terminal_is_audited_once_as_confirmation(
    user_input, expected_kind, expected_type
):
    """允许、拒绝、取消三种终局各恰一条 `origin=confirmation` 记录，命中串经再评估取回。

    怎样才会失败：恢复分支照首判那样记 `origin=evaluation`，或命中串留空串（恢复分支不跑引擎，
    不再评估就取不到）。
    """
    (first, second), records = _ask_then_resume("read_file", "read_file", user_input)

    assert isinstance(first, InterruptResult), f"首判应请求确认，实际 {type(first)}"
    assert isinstance(second, expected_type), f"终局结论应与父类一致，实际 {type(second)}"
    assert len(records) == 2, f"请求确认一条加终局一条，实际 {records}"
    ask, terminal = records[0], records[1]
    assert ask.kind == GuardrailDecisionKind.ASK and ask.origin == "evaluation"
    assert terminal.kind == expected_kind
    assert terminal.origin == "confirmation", f"终局记录的来源应为确认，实际 {terminal.origin!r}"
    assert terminal.tool_call_id == ask.tool_call_id == "call-1"
    assert terminal.matched_rule == "tools.read_file", f"命中串未取回：{terminal.matched_rule!r}"


def test_t50_a_shell_confirmation_terminal_matches_the_ask_record_rule():
    """`execute_cmd` 的终局记录与请求确认那条命中串一致（再评估走同一条工具名归一）。

    怎样才会失败：再评估直接拿模型调用的原名 `execute_cmd` 去评估——引擎不认识它，
    命中串落成 `default`，与请求确认那条 `tools.mcp_exec_command` 对不上。
    """
    (first, second), records = _ask_then_resume("execute_cmd", "mcp_exec_command", _ALLOW_INPUT)

    assert isinstance(first, InterruptResult) and isinstance(second, ApproveResult)
    ask, terminal = records[0], records[1]
    assert ask.matched_rule == "tools.mcp_exec_command", ask.matched_rule
    assert terminal.origin == "confirmation"
    assert terminal.matched_rule == ask.matched_rule, (ask.matched_rule, terminal.matched_rule)
