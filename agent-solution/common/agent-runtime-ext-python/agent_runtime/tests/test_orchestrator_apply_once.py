# coding: utf-8

"""T101：受理件 `apply` 在首轮与续接轮各恰好一次（Feat-DFX-003b §12.2 的 T101 行）。

## 判据是什么

详设 T101 列写的预期是「`apply` 各恰好调一次（续接经 `resume_query` 受理后转调 `_stream`，
不再经 `stream_query` 受理一次）」。要判的事实只有一条：**每个请求恰好被受理件读一次**——
少一次等于载荷原样进执行链（剥除漏了），多一次等于同一份确认被消费两遍（第二次读到的
是已清空的待决清单，结局会被改判，且审计侧的「至多一次」被破坏）。

## 为什么用记录型受理件

受理次数是**调用计数**，不是可观测的业务输出：只能由站在受理件位置上的替身记下，
再断言计数。替身继承真受理件（`GuardrailConfirmationHandoff`）并委托给 `super().apply`，
所以计数之外的行为、以及「受理成功才写确认终局」这条链路都是真件的行为。

## 续接那一轮为什么必须走 `resume_query`

入站适配器按 Task 状态判可续接后调的是 `resume_query`（协议入口与自定义 REST 入口
两侧都是），不是自己再拼一次 `stream_query`。判据从这条真实入口进，才覆盖
「`resume_query` 转调 `stream_query` 时会不会第二次受理」这个真实风险
（`resume_query` 内部经 `ctx.for_resume(...)` 造续接请求后调 `stream_query`）。

## 这组判据必须能红

把入口那次 `apply` 删掉 → 两格都数到 0；在 `resume_query` 里也加一次 `apply`
（或在 `stream_query` 里对续接再受理一次）→ 续接格数到 2；把续接轮的 `is_resume`
写成假 → 续接格数到 1 但受理结局不对（本判据同时断言续接轮确实被当作续接）。
"""

from __future__ import annotations

import asyncio
from typing import Any

from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
    PermissionConfirmAcceptor,
)
from agent_runtime.application.guardrail_confirmation import (
    GuardrailConfirmationHandoff,
    HandoffResult,
)
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.message_part import KIND_DATA, MessagePart
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.tests.doubles import ConformingHandler

_TOOL_CALL_ID = "call-t101"


class _CountingHandoff(GuardrailConfirmationHandoff):
    """记录型受理件：每次 `apply` 记一条入参摘要，再委托真件。"""

    def __init__(self) -> None:
        super().__init__(acceptor=PermissionConfirmAcceptor())
        self.calls: list[dict[str, Any]] = []

    def apply(self, *, text: str, parts: Any, is_resume: bool, pending: Any) -> HandoffResult:
        self.calls.append(
            {"is_resume": is_resume, "pending": dict(pending or {}), "text": text}
        )
        return super().apply(text=text, parts=parts, is_resume=is_resume, pending=pending)


class _RecordingHandler(ConformingHandler):
    """记下每一轮收到的请求。"""

    agent_id = "stub-t101"
    priority = 0

    def __init__(self) -> None:
        super().__init__()
        self.received: list[ServeRequest] = []

    def is_healthy(self) -> bool:
        return True

    async def stream_query(self, ctx: ServeRequest):
        self.received.append(ctx)
        yield QueryChunk.of_final_answer("ok")

    async def start(self) -> None:
        return None

    async def stop(self) -> None:
        return None


def _confirm_part() -> MessagePart:
    return MessagePart(
        kind=KIND_DATA,
        data={"guardrail_confirm": {"action": "allow", "tool_call_id": _TOOL_CALL_ID}},
    )


def _drain(agen) -> list[QueryChunk]:  # noqa: ANN001
    async def _run() -> list[QueryChunk]:
        return [chunk async for chunk in agen]

    return asyncio.run(_run())


def _first_turn_request() -> ServeRequest:
    """首轮：普通请求，最后一条消息里夹一份确认片段（应被剥除、一律不受理）。"""
    return ServeRequest.of_parts(
        "第一轮",
        parts=(MessagePart(text="第一轮"), _confirm_part()),
    )


def _resume_request() -> ServeRequest:
    """续接那一轮的入站请求（`resume_query` 会经 `for_resume` 造出真正下发的请求）。"""
    return ServeRequest.of_text("第二轮", conversation_id="conv-t101")


def _resume_input() -> ResumeInput:
    """续接输入：待决清单里挂着一条权限确认，客户端交回一份合法确认。

    **确认片段必须放在续接轮的 `parts` 里**：`resume_query` 用 `ctx.for_resume(parts=...)`
    造续接请求，最后一条消息的片段来自这里，不是入站请求自带的那些。第一次写这格时
    只给了待决清单、没给片段，于是受理件读到的最后一条消息里没有任何确认——
    计数照样是 1、`is_resume` 照样为真，但**什么都没受理**。所以本文件另有一句
    「受理要落到确认终局」的断言，把「计一次」和「真的受理了」绑在一起。
    """
    return ResumeInput(
        user_supplement="第二轮",
        recovery_point_id="rp-t101",
        parts=(MessagePart(text="第二轮"), _confirm_part()),
        permission_pending={_TOOL_CALL_ID: "tool_permission_ask"},
    )


def test_the_acceptor_reads_a_first_turn_exactly_once() -> None:
    """首轮：`apply` 恰好一次，且这一次是「非续接」形态。"""
    handoff = _CountingHandoff()
    handler = _RecordingHandler()
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=handoff)

    _drain(orchestrator.stream_query(_first_turn_request()))

    assert len(handoff.calls) == 1, f"首轮受理次数不是一次：{len(handoff.calls)}"
    assert handoff.calls[0]["is_resume"] is False, handoff.calls[0]
    assert handoff.calls[0]["pending"] == {}, handoff.calls[0]
    assert len(handler.received) == 1, "首轮请求没有正好下发一次"


def test_the_acceptor_reads_a_resumed_turn_exactly_once() -> None:
    """续接轮（经 `resume_query`）：`apply` 恰好一次，不是两次。

    怎样才会失败：`resume_query` 自己先受理一次、转调 `stream_query` 时又受理一次——
    第二次读到的是已被本轮第一次消费的请求，确认会以空待决清单再被判一遍。
    """
    handoff = _CountingHandoff()
    handler = _RecordingHandler()
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=handoff)

    _drain(orchestrator.resume_query(_resume_request(), _resume_input()))

    assert len(handoff.calls) == 1, f"续接轮受理次数不是一次：{len(handoff.calls)}"
    call = handoff.calls[0]
    assert call["is_resume"] is True, call
    assert call["pending"] == {_TOOL_CALL_ID: "tool_permission_ask"}, call
    assert len(handler.received) == 1, "续接请求没有正好下发一次"
    # 「计一次」要与「这一次真的受理了」同时成立：只数次数的话，一次空受理（待决清单
    # 没带下来、校验不过）也会让计数为 1 而看起来正常。处理器收到的续接块里必须有
    # 确认终局——那是受理成功的唯一去向（§4.6.5）。
    confirmations = handler.received[0].resume_confirmations
    assert confirmations == {_TOOL_CALL_ID: {"approved": True, "feedback": "", "cancel": False}}, (
        f"续接轮受理没有落到确认终局：{confirmations}"
    )


def test_a_first_turn_and_a_resumed_turn_are_each_read_once() -> None:
    """同一次会话：首轮一次 + 续接一次，总数 2，且两轮各自只加一。"""
    handoff = _CountingHandoff()
    handler = _RecordingHandler()
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=handoff)

    _drain(orchestrator.stream_query(_first_turn_request()))
    after_first = len(handoff.calls)

    _drain(orchestrator.resume_query(_resume_request(), _resume_input()))
    after_resume = len(handoff.calls)

    assert (after_first, after_resume) == (1, 2), (after_first, after_resume)
    assert [call["is_resume"] for call in handoff.calls] == [False, True], handoff.calls
