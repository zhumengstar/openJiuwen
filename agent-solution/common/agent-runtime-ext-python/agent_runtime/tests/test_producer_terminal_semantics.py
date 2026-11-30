# coding: utf-8
# 直接置 VersatileStreamState 的私有态：本份只判产出方的事件名，不经整条帧序驱动；
# 走公开入口要喂真实远端帧，那会把「事件名对不对」淹在帧解析里。
# pylint: disable=protected-access

"""四个终态块产出方的事件名判据（Feat-Func-002b §4.4，施工台账 QCT 第 3 步）。

## 为什么要有这份

终答块与完成信号靠**事件名**区分。第 3 步让所有产出方带上正确事件名、旧标记照留；
消费方要到第 4–7 步才逐链路改读事件名。**在那之前，产出方漏带事件名不会有任何对外表现**
——差分判据仍绿、全量判据仍绿，漏改只会在切消费方的那一步以一种看不出根因的方式炸开。
变异实测：把这四处的 `event_type=` 去掉，原有判据零条转红。本份就是为这四处补的锚。

四处各一条，直接调产出方、不经编排层，断言只看 `is_answer` / `is_completion` 与事件名。

## 每条判据怎样会失败

对应产出方漏带或带错事件名，该条即红。
"""
from __future__ import annotations

import asyncio
from types import SimpleNamespace
from typing import Any

from agent_runtime.adapters.outbound.framework.agentscope import to_query_chunks
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient
from agent_runtime.adapters.outbound.remote.resilient_stream import stream_with_fallback
from agent_runtime.adapters.outbound.versatile.stream_adapter import (
    VersatileFrameTranslator,
    VersatileStreamState,
)
from agent_runtime.domain.result import QueryChunk


def test_agentscope_last_block_is_an_answer_block():
    """AgentScope 一条 Msg → 增量若干 + **终答块一个**，终答块的事件名是存量的 `final_answer_chunk`。"""
    msg = SimpleNamespace(content=[
        SimpleNamespace(type="text", text="账单共"),
        SimpleNamespace(type="text", text=" 12 笔"),
    ])
    chunks = to_query_chunks(msg)
    assert chunks, "空产出"
    *deltas, final = chunks
    assert final.is_answer and not final.is_completion
    assert final.event_type == QueryChunk.EVENT_FINAL_ANSWER_CHUNK
    assert final.content == "账单共 12 笔"
    assert all(not c.is_answer and not c.is_completion for c in deltas)


def test_versatile_business_terminal_is_an_answer_block():
    """Versatile 远端见到业务终态 → 流关闭时产**终答块**（不是完成信号）。"""
    state = VersatileStreamState()
    state._seen_terminal = True          # noqa: SLF001  直接置态：本条只判产出方的事件名
    state._extracted = "余额 6312.58"    # noqa: SLF001
    chunk = VersatileFrameTranslator.on_stream_closed(state)
    assert chunk is not None
    assert chunk.is_answer and not chunk.is_completion
    assert chunk.event_type == QueryChunk.EVENT_FINAL_ANSWER_CHUNK
    assert chunk.content == "余额 6312.58"


def test_resilient_stream_query_fallback_is_a_completion_signal():
    """流断（异常）、重订阅不支持 → 终态查询回落；回落值不是结果块时包成**完成信号**。

    它不是终答块：这一级取回的是远端任务的**状态正文**，与上游同法
    （`A2ARemoteAgentClient`：artifact 优先、状态文本回落）。
    """
    async def _open():
        yield QueryChunk.of_event("thought", content="先看一下")
        # **断流**才进降级：正常结束不算（那是完成，不是故障）
        raise ConnectionResetError("远端连接被重置")

    async def _fetch_final(task_id: str) -> Any:
        assert task_id == "task-r1"
        return "已受理"

    async def _run():
        stream = stream_with_fallback(
            _open, resubscribe=None, fetch_final=_fetch_final,
            remote_task_id_of=lambda: "task-r1", sleep=lambda _s: asyncio.sleep(0),
        )
        return [c async for c in stream]

    out = asyncio.run(_run())
    tail = out[-1]
    assert tail.is_completion and not tail.is_answer
    assert tail.event_type == QueryChunk.EVENT_COMPLETED
    assert tail.content == "已受理"


def test_remote_get_task_completed_text_is_a_completion_signal():
    """远端 GetTask 查到完成态 → 状态正文包成**完成信号**；非完成态返回 None。"""
    from a2a.types.a2a_pb2 import TASK_STATE_COMPLETED, TASK_STATE_WORKING  # noqa: PLC0415

    def _task(state, text):
        part = SimpleNamespace(text=text, WhichOneof=lambda _f: "text")
        return SimpleNamespace(status=SimpleNamespace(state=state, message=SimpleNamespace(parts=[part])))

    class _A2AClient:
        def __init__(self, task):
            self._task = task

        async def get_task(self, _req):
            return self._task

    async def _run(task):
        return await RemoteAgentClient(_A2AClient(task)).fetch_final("task-g1")

    done = asyncio.run(_run(_task(TASK_STATE_COMPLETED, "查询已完成")))
    assert done is not None
    assert done.is_completion and not done.is_answer
    assert done.event_type == QueryChunk.EVENT_COMPLETED
    assert done.content == "查询已完成"
    assert asyncio.run(_run(_task(TASK_STATE_WORKING, "还在跑"))) is None
