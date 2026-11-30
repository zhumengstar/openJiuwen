# coding: utf-8

"""三个出站处理器的阻塞聚合规则一致的判据（对外兼容：阻塞路径不得恒返回空）。

## 它锁的是什么

上游 SPI 只说「the aggregated query response」
（`openJiuwen/agent-runtime-java/.../spec/AgentHandler.java:20`），**不规定聚合规则**。
我方三个出站处理器各写一份，其中两份（`agentcore`、`hostagent`）**只取终答**：

    answer = ""
    async for chunk in ...:
        if chunk.is_final_answer:
            answer = chunk.content

遇到**只发增量、不发终答**的框架，这两处**恒返回空答案**——阻塞式调用方拿到空结果，
而流式调用方在同一次执行里能看到全部内容。

**同一族缺陷在入站侧已经修过一次**：`adapters/inbound/rest/router.py` 的 `_aggregate`
注释逐字记着「流式增量发 `final_answer_chunk`、终态 `completed` 不带内容时，
**我方阻塞式接口恒返回空答案**」。那一次修的是入站聚合，出站这三处没跟上——
**同一条教训没有全文传播**。

## 每条判据怎样会失败

- 任一处退回「只取终答」→ 第一条红（该处对只发增量的流返回空）
- 聚合把终答与增量相加 → 第二条红（内容重复）
"""
from __future__ import annotations

import asyncio
from typing import AsyncIterator

from agent_runtime.domain.aggregate import aggregate_stream
from agent_runtime.domain.result import QueryChunk


async def _chunks_only() -> AsyncIterator[QueryChunk]:
    """只发增量、不发终答——真实存在的框架形态。"""
    for text in ("余额为 ", "6312.58 ", "元"):
        yield QueryChunk(type=QueryChunk.TYPE_CHUNK, data={"content": text})


async def _chunks_then_final() -> AsyncIterator[QueryChunk]:
    """既发增量又发终答——终答是同一份内容的另一种投影。"""
    yield QueryChunk(type=QueryChunk.TYPE_CHUNK, data={"content": "余额为 "})
    yield QueryChunk(type=QueryChunk.TYPE_CHUNK, data={"content": "6312.58 元"})
    yield QueryChunk.of_final_answer("余额为 6312.58 元")


def test_a_stream_with_no_final_answer_still_yields_its_content() -> None:
    """只发增量的流，聚合结果是拼起来的全部内容，**不是空串**。

    **这条判据能失败**：把聚合改回「只取终答」立刻转红。
    """
    result = asyncio.run(aggregate_stream(_chunks_only()))
    assert result == "余额为 6312.58 元", f"只发增量的流被聚合成了 {result!r}"


def test_a_final_answer_wins_over_the_accumulated_increments() -> None:
    """有终答时以终答为准，不与增量相加。

    两者是同一份内容的两种投影，相加会得到重复文本。

    **这条判据能失败**：把规则改成「终答与增量相加」立刻转红。
    """
    result = asyncio.run(aggregate_stream(_chunks_then_final()))
    assert result == "余额为 6312.58 元", f"终答与增量被相加了：{result!r}"


def test_all_three_outbound_handlers_share_one_rule() -> None:
    """三个出站处理器都调用共用聚合件，没有谁再自持一份。

    **各写一份就是这条缺陷的由来**：三处里两处只取终答，而没有任何东西会
    告诉你它们不一致。

    **这条判据能失败**：任一处改回自己内联聚合立刻转红。
    """
    import inspect  # noqa: PLC0415

    from agent_runtime.adapters.outbound.agentcore.handler import (  # noqa: PLC0415
        AgentCoreHandler,
    )
    from agent_runtime.adapters.outbound.hostagent.dict_event_handler import (  # noqa: PLC0415
        DictEventStreamHandler,
    )
    from agent_runtime.adapters.outbound.versatile.handler import (  # noqa: PLC0415
        VersatileAgentHandler,
    )

    for klass in (AgentCoreHandler, DictEventStreamHandler, VersatileAgentHandler):
        source = inspect.getsource(klass.query)
        # agentcore 处理器成功终态要取元数据，用 `aggregate_response`（同取共享内核 `_aggregate_chunks`）；
        # 其余两个出站处理器只取正文，用 `aggregate_stream`。二者同出领域层一份规则，都算「共用聚合件」。
        assert "aggregate_stream" in source or "aggregate_response" in source, (
            f"{klass.__name__}.query 没有用共用聚合件——它自持了一份规则，"
            f"三处不一致时没有任何东西会报错"
        )
