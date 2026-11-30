# coding: utf-8
"""编排器侧确认载荷受理的判据（Feat-DFX-003b §4.6.1、§4.6.5、§2.3.1）。

判据对象：`ServeOrchestrator` 的受理件接线——构造形参 `confirmation_handoff`、
只读属性 `guardrail_enabled`、每轮入口一次 `apply` 的剥除与确认终局写回。

**期望值只从详设取**：§4.6.1 「非续接请求同样调用 `apply`，传 `is_resume=False`、
`pending={}`：只剥除，一律不受理」；§4.6.5 「受理成功时把确认终局作为恢复输入的
待决确认传给框架」；§2.3.1 「`guardrail_enabled` 等于其受理件的 `accepting`」。

**这组判据必须能红**：把入口那次 `apply` 删掉（载荷原样进执行链）、把
`guardrail_enabled` 写成恒真或恒假、把 `permission_pending` 漏传给 `for_resume`，
对应判据立刻失败。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
    PermissionConfirmAcceptor,
)
from agent_runtime.application.guardrail_confirmation import (
    GuardrailConfirmationHandoff,
    HandoffOutcome,
)
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.message_part import KIND_DATA, MessagePart
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.tests.doubles import ConformingHandler


class _RecordingHandler(ConformingHandler):
    """记下每一轮收到的请求，便于断言剥除与确认终局都到位。"""

    agent_id = "stub"
    priority = 0

    def __init__(self, results=()):
        super().__init__()
        self.received: list[ServeRequest] = []
        self._results = list(results)

    def is_healthy(self):
        return True

    async def stream_query(self, ctx):
        self.received.append(ctx)
        for r in self._results:
            yield r

    async def start(self):
        return None

    async def stop(self):
        return None


def _confirm_part(confirm):
    return MessagePart(kind=KIND_DATA, data={"guardrail_confirm": confirm})


def _text_part(text):
    return MessagePart(text=text)


def _consume(agen):
    async def _drain():
        return [chunk async for chunk in agen]

    return asyncio.run(_drain())


def _accepting_handoff():
    return GuardrailConfirmationHandoff(acceptor=PermissionConfirmAcceptor())


# ── 只读属性 guardrail_enabled ──────────────────────────────────────────


def test_guardrail_enabled_follows_the_handoff_accepting_flag():
    """未注入 → 自建「仅剥除」实例，属性为假；注入带受理实现的 → 为真（§2.3.1）。"""
    plain = ServeOrchestrator(_RecordingHandler())
    enabled = ServeOrchestrator(_RecordingHandler(), confirmation_handoff=_accepting_handoff())

    assert plain.guardrail_enabled is False
    assert enabled.guardrail_enabled is True


# ── 每轮入口剥除（非续接请求：只剥除、一律不受理）─────────────────────


def test_non_resume_request_is_stripped_but_never_accepted():
    """非续接请求：确认数据片段被剥掉、正文原样、不受理（§4.6.1）。"""
    handler = _RecordingHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=_accepting_handoff())
    request = ServeRequest.of_parts(
        "随便问问",
        parts=(
            _text_part("随便问问"),
            _confirm_part({"action": "allow", "tool_call_id": "call-1"}),
        ),
    )

    _consume(orchestrator.stream_query(request))

    received = handler.received[0]
    assert [part.kind for part in received.last_user_parts()] == ["text"], "确认片段必须被剥除"
    assert received.resume_confirmations == {}, "非续接请求一律不受理"


def test_stripping_happens_even_when_guardrail_is_not_enabled():
    """未启用护栏（缺省「仅剥除」实例）时同样剥除——剥除无条件，与是否启用无关（§4.6.1）。"""
    handler = _RecordingHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler)
    request = ServeRequest.of_parts(
        "随便问问",
        parts=(
            _text_part("随便问问"),
            _confirm_part({"action": "allow", "tool_call_id": "call-1"}),
        ),
    )

    _consume(orchestrator.stream_query(request))

    received = handler.received[0]
    assert [part.kind for part in received.last_user_parts()] == ["text"]
    assert received.resume_confirmations == {}


# ── 续接请求受理：确认终局写进续接块 ───────────────────────────────────


def test_accepted_confirmation_reaches_the_handler_as_resume_confirmations():
    """续接请求、待决种类为权限确认 → 受理，确认终局写进续接块交给处理器（§4.6.5）。"""
    handler = _RecordingHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=_accepting_handoff())
    request = ServeRequest.of_text("占位", conversation_id="conv-1").for_resume(
        user_supplement="占位",
        permission_pending={"call-1": "tool_permission_ask"},
    )
    payload = {"action": "allow", "tool_call_id": "call-1"}
    request = request.with_last_message_content(
        content="占位",
        parts=[_text_part("占位"), _confirm_part(payload)],
    )

    _consume(orchestrator.stream_query(request))

    received = handler.received[0]
    assert received.resume_confirmations == {
        "call-1": {"approved": True, "feedback": "", "cancel": False}
    }, received.resume_confirmations
    assert [part.kind for part in received.last_user_parts()] == ["text"]


def test_resume_query_forwards_the_pending_species_into_the_request():
    """`resume_query` 必须把 `permission_pending` 投影进续接块（§4.6.2 校验 b 的事实来源）。

    漏传它，「挂起的须是权限确认」这条校验恒取空映射，受理永远不成立——而现场表现
    只是「确认没生效」，无从看出是编排层丢了字段。
    """
    handler = _RecordingHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=_accepting_handoff())

    _consume(
        orchestrator.resume_query(
            ServeRequest.of_text("占位", conversation_id="conv-1"),
            ResumeInput(
                user_supplement="占位",
                permission_pending={"call-1": "tool_permission_ask"},
            ),
        )
    )

    assert handler.received[0].resume_permission_pending == {
        "call-1": "tool_permission_ask"
    }


def test_rejection_text_channel_is_closed_too():
    """受理结局为 NONE 时仍是「剥除照做」：`apply` 的 outcome 可辨认，请求照常执行。"""
    handoff = _accepting_handoff()
    result = handoff.apply(
        text="随便问问",
        parts=(
            {"kind": "text", "text": "随便问问"},
            {"kind": "data", "data": {"guardrail_confirm": {"action": "allow", "tool_call_id": "x"}}},
        ),
        is_resume=False,
        pending={},
    )

    assert result.outcome is HandoffOutcome.NONE
    assert [part["kind"] for part in result.parts] == ["text"], "剥除不受受理结局影响"
