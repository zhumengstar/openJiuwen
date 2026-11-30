"""同一条帧序列走流式与聚合两种形态（§2.3.5；用例 T10）。

**判什么**：一条以取消帧收尾的流，流式一侧落成取消终态、之后不再补完成；聚合一侧给出
与上游同名的 `_cancel` 键，取消之前的正文照上游保留在 `content`（`JAVA:GuardrailCancelSignal.onQuery`
复制原结果全部键再加取消键）。两侧不得出现「一路取消、一路跑完」。

**流式一侧**不再在这里重判：取消帧的落态（已发终态优先、见帧后排空忽略）由 `test_a2a_*`
取消族（T85/T87/T101）在真执行器上钉住；本条只钉「同一条帧序列在聚合一侧给取消键、
且后到的完成信号不把取消改写成完成，也不进 `content`」。

**为什么 F13 不另测**：详设 T10 已披露——Python 载体里非流式结果由取消帧在聚合处派生，
不存在「同一次执行混用两种形态」的第二种形态可混用，故 F13 只作契约约束。

期望值取自详设原文（§2.3.5 状态表与 §4.2.4 保留键映射），不是从被测实现反推。
"""

from __future__ import annotations

from agent_runtime.domain.aggregate import aggregate_stream
from agent_runtime.domain.result import QueryChunk

_REASON = "user requested"


def _frames() -> list[QueryChunk]:
    """取消之前有增量、之后没有产出：取消那一轮就是结果。"""
    return [
        QueryChunk.of_chunk({"content": "已经产出的一半"}),
        QueryChunk.of_cancel(reason=_REASON),
        QueryChunk.of_completion("不该出现的完成信号"),
    ]


async def _stream(chunks: list[QueryChunk]):
    for chunk in chunks:
        yield chunk


def test_t10_aggregate_reports_the_cancel_key_and_ignores_frames_after_it() -> None:
    """聚合一侧：取消键、取消之前的正文；取消之后的完成信号既不改写结局也不进正文。"""
    async def run() -> object:
        return await aggregate_stream(_stream(_frames()))

    import asyncio

    result = asyncio.run(run())
    assert result == {
        "role": "assistant", "content": "已经产出的一半", "_cancel": {"reason": _REASON},
    }, result
