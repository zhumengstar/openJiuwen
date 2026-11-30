# coding: utf-8
"""自定义 REST 入口的取消帧分派（Feat-DFX-003b §4.2.5，判据 T97）。

判据对象：`_sse_frames` 与 `_aggregate` 的 `cancel` 分支——丢弃收齐的中断、置取消标志、
执行与 `/cancel` 端点**同一组动作**（`_perform_cancel`），取消帧本身不投影。

**期望值只从详设取**（§4.2.5 三条）：
1「`_sse_frames` 与 `_aggregate` 在中断分支之前新增 `cancel` 分支：丢弃收齐的中断，置这一轮
取消标志，然后执行与 `/cancel` 端点同一组动作（标记会话取消、任务绑定件把 Task 推到
`CANCELED`、`cancel_active`）」；
2「取消帧本身**不投影**：SSE 流在已发出的帧之后结束；这与客户端取消那一路的可观察形态一致，
不新增 wire 事件」；
3「未注入任务存储的 REST 装配……该形态下 `/cancel` 端点的动作是 `mark_cancelled`、
`cancel_active`、清等待态（任务绑定件为空，没有 Task 可推进），取消帧执行同一组动作（T97 钉住）」。

**「清等待态」那一步有两条判据**：共用件那份（端点的
`test_the_cancel_endpoint_clears_the_waiting_anchor_on_the_degraded_path`，它先断言端点确实
调用共用件）与**取消帧自己的行为判据**（`test_a_cancel_frame_clears_the_waiting_anchor`：
两轮、断言次轮 `is_resume is False`）。只留前者不够——它的承重是源码字符串匹配，
而字符串匹配会因为一次无害的重写失效（本文件首版正是在改写时把它丢掉了）。

**这组判据必须能红**：把两个 `cancel` 分支删掉（取消帧落到普通帧路径、本轮静默完成）、
把 `waits.fail()` 去掉（已收齐的中断仍出等待帧）、把 `_perform_cancel` 换成只调
`cancel_active`（漏置位或漏清等待态）——对应判据立刻失败。
"""
from __future__ import annotations

import asyncio

import httpx

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.bootstrap.rest_app import create_rest_app
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.interrupt import InterruptReason
from agent_runtime.tests.doubles import ConformingHandler

_PATH = "/v1/p1/agents/agent-x/conversations/conv-1"


class _RecordingOrchestrator(ServeOrchestrator):
    """记下取消相关两个调用的编排器（判据要能看见「同一组动作」到底做了没有）。"""

    def __init__(self, handler) -> None:
        super().__init__(handler)
        self.marked: list[str] = []
        self.cancelled_active: list[str] = []

    def mark_cancelled(
        self, conversation_id: str, *, reason: InterruptReason = InterruptReason.USER_REQUEST
    ) -> int:
        self.marked.append(conversation_id)
        return super().mark_cancelled(conversation_id, reason=reason)

    async def cancel_active(
        self, conversation_id: str, *, reason: InterruptReason = InterruptReason.USER_REQUEST
    ) -> int:
        self.cancelled_active.append(conversation_id)
        return await super().cancel_active(conversation_id, reason=reason)


class _FixedStream(ConformingHandler):
    """按给定次序产出这些块——执行方在流里产出取消帧就是本组判据要处置的时刻。"""

    agent_id = "agent-x"

    def __init__(self, chunks: list[QueryChunk]) -> None:
        super().__init__()
        self.chunks = list(chunks)
        self.requests: list[object] = []

    async def stream_query(self, request):
        self.requests.append(request)
        for chunk in self.chunks:
            yield chunk

    async def start(self):
        pass

    async def stop(self):
        pass

    async def clear_session(self, conversation_id):
        pass


def _app(handler, orchestrator):
    # **不注入任务存储**：详设 §4.2.5 第三条点名的退化形态，T97 钉的就是它。
    return create_rest_app(handler, channel=MobileBankChannel(), orchestrator=orchestrator)


def _post(app, *, stream: bool):
    async def go():
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="https://h") as client:
            return await client.post(_PATH, json={"input": {"query": "go"}, "stream": stream})

    return asyncio.run(go())
