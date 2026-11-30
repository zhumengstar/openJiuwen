# coding: utf-8

"""远端编排 SPI 判据（FEAT-004 §2.3，§8 待补 ⑥）。

端口的价值在于**可替换**——测试用桩满足 Protocol 即可驱动 application 层，
证明批次协调器不依赖任何具体 A2A 客户端 / HTTP 库。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.remote import (
    RemoteAgentCaller,
    RemoteAgentCardResolver,
    normalize_card_url,
)


class _StubCaller:
    """鸭型满足 RemoteAgentCaller（宿主注入自有实现的形态）。"""

    def __init__(self):
        self.cancelled = []

    @staticmethod
    async def call(delegation):
        yield QueryChunk.of_final_answer(f"answer-{delegation.tool_call_id}")

    @staticmethod
    async def resume(delegation, user_input):
        yield QueryChunk.of_final_answer(f"resumed-{user_input}")

    async def cancel(self, delegation) -> None:
        self.cancelled.append(delegation.tool_call_id)


class _StubResolver:
    @staticmethod
    async def fetch(base_url):
        return {"name": "远端", "description": "d", "skills": [{"id": "s", "description": "能力"}]}


def test_stubs_satisfy_protocols_by_duck_typing():
    """鸭型满足即可——给宿主注入自有实现留的口子（与 AgentHandler 同构）。"""
    assert isinstance(_StubCaller(), RemoteAgentCaller)
    assert isinstance(_StubResolver(), RemoteAgentCardResolver)


def test_real_adapters_satisfy_protocols():
    """现有 adapter 亦满足端口——SPI 不是空壳，是对既有实现的归纳。"""
    from agent_runtime.adapters.outbound.remote.card_resolver import RemoteCardResolver

    assert isinstance(RemoteCardResolver(httpx_client=object()), RemoteAgentCardResolver)


def test_coordinator_runs_against_port_only():
    """application 层只认端口：换实现不触碰编排逻辑（P5 依赖倒置的实际收益）。"""
    caller = _StubCaller()

    async def member_caller(delegation, member_ctx, cancel_signal=None):
        content = ""
        async for chunk in caller.call(delegation):
            if chunk.is_final_answer:
                content = chunk.content
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content=content
        )

    coord = RemoteBatchExecutor(member_caller)
    outcomes = asyncio.run(
        coord.run_batch([RemoteDelegation(tool_call_id="c1", agent_id="a", node_id="n1")])
    )
    assert outcomes["c1"].content == "answer-c1"


def test_cancel_is_best_effort_not_forced():
    """取消是 best-effort：端口只保证"尽力发出"，不承诺远端一定停（§4.5 诚实边界）。"""
    caller = _StubCaller()
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="a")
    asyncio.run(caller.cancel(delegation))
    assert caller.cancelled == ["c1"]


def test_url_normalization_is_part_of_the_contract():
    """URL 归一属契约——不同 resolver 必须归一到同一形式，否则同一远端占两个目录位。"""
    assert normalize_card_url("https://h/a2a/") == "https://h/a2a"
    assert normalize_card_url("https://h/a2a") == "https://h/a2a"
    assert normalize_card_url("") == ""
