# coding: utf-8

"""消费等待窗口对**完全静默的流**也生效的判据（遵从上位：不能无限挂起）。

## 它锁的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:146`
是 MUST：「阻塞等待**不能无限挂起**。……超过消费等待窗口时，runtime 必须返回
JSON-RPC error」。

修前 `adapters/inbound/a2a/wait_windows.py` 写作
`async for event in …: yield event; 检查耗时`——**检查点在收到帧之后**。
内层若一帧都不再产出（远端卡死、下游连接挂起），执行流永远停在 `async for` 的等待里，
那行检查一次都到不了：**「总上限」这个承诺在最需要它的场景下恰好不成立**。

## 两种静默都要覆盖

- **首帧静默**：一帧都没产出过
- **帧间静默**：产出过几帧后卡住

两者的失效机制相同（等待发生在检查点之前），但触发路径不同——只测一种会漏掉另一种。

## 每条判据怎样会失败

- 把「等下一帧」挪出窗口计时（退回 `async for`）→ 前两条红（永远等下去，判据超时）
- 超时后不关闭内层生成器 → 第三条红
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.inbound.a2a.wait_windows import (
    WaitWindowedRequestHandler,
    WaitWindowExceeded,
)


class _Inner:
    """内层处理器：按脚本产出若干帧后**永远静默**。"""

    def __init__(self, frames_before_silence: int) -> None:
        self._n = frames_before_silence
        self.closed = False

    async def on_message_send_stream(self, params, context=None):  # noqa: ANN001, ANN202
        try:
            for i in range(self._n):
                yield f"frame-{i}"
            # **永远不再产出**——远端卡死的形态
            await asyncio.Event().wait()
        finally:
            self.closed = True

    @staticmethod
    async def on_message_send(params, context=None):  # noqa: ANN001, ANN202
        return None


def _handler(inner: _Inner) -> WaitWindowedRequestHandler:
    return WaitWindowedRequestHandler(
        inner, execution_wait_s=0.05, consume_wait_s=0.15
    )


def _drain(inner: _Inner) -> list:
    seen: list = []

    async def _run() -> None:
        async for event in _handler(inner).on_message_send_stream(object()):
            seen.append(event)

    with pytest.raises(WaitWindowExceeded):
        asyncio.run(asyncio.wait_for(_run(), timeout=3))
    return seen


def test_a_stream_silent_from_the_start_still_hits_the_window() -> None:
    """一帧都没产出的流，照样在窗口耗尽时抛出。

    **这条判据能失败**：把「等下一帧」挪出窗口计时，本条会一直等到判据自身的
    3 秒兜底超时（那时抛的是 `TimeoutError` 而非 `WaitWindowExceeded`）。
    """
    seen = _drain(_Inner(frames_before_silence=0))
    assert seen == [], f"不该有任何帧：{seen}"


def test_a_stream_that_goes_silent_midway_hits_the_window() -> None:
    """产出几帧后卡住的流，同样在窗口耗尽时抛出。

    与上一条的失效机制相同、触发路径不同——只测一种会漏掉另一种。
    """
    seen = _drain(_Inner(frames_before_silence=2))
    assert seen == ["frame-0", "frame-1"], f"已产出的帧应照常到达：{seen}"


def test_the_inner_stream_is_closed_after_the_window_expires() -> None:
    """窗口耗尽后**内层被关掉**，不留在后台继续跑。

    超时取消的只是那一次 `__anext__`，生成器本身仍持有它的执行栈与下游连接。

    **这条判据能失败**：去掉 `finally` 里的关闭立刻转红。
    """
    class _Stream:
        """**不是生成器，是自定义异步迭代器**——只有这样才分得清两种关闭。

        用生成器做替身时，`wait_for` 超时取消 `__anext__`，取消传进生成器就触发了
        它自己的 `finally`，于是「关掉了」这个读数与产品有没有主动 `aclose` 无关——
        **变异不红，判据是假锚点**（实测过一次）。

        本类把 `aclose` 做成显式方法并记账，锚的就是「产品主动关了它」这件事。
        真实世界里对应的是**吞掉取消、不自行收尾的内层**，那正是这道防线的目标。
        """

        def __init__(self) -> None:
            self.aclosed = False

        def __aiter__(self):  # noqa: ANN204
            return self

        async def __anext__(self):  # noqa: ANN204
            await asyncio.Event().wait()  # 永远静默

        async def aclose(self) -> None:
            self.aclosed = True

    class _SilentInner:
        @staticmethod
        def on_message_send_stream(params, context=None):  # noqa: ANN001, ANN202
            return stream

        @staticmethod
        async def on_message_send(params, context=None):  # noqa: ANN001, ANN202
            return None

    stream = _Stream()
    snapshot: dict = {}

    async def _run() -> None:
        handler = WaitWindowedRequestHandler(
            _SilentInner(), execution_wait_s=0.05, consume_wait_s=0.15
        )
        with pytest.raises(WaitWindowExceeded):
            async for _event in handler.on_message_send_stream(object()):
                pass
        # **快照必须在协程内取**：`asyncio.run` 返回前会 `shutdown_asyncgens`，
        # 把还活着的异步生成器一并关掉——在它返回之后再看，读到的是
        # 「最终被关了」而不是「窗口耗尽时我们关了它」。
        # 实测：去掉产品里那道关闭，收尾后取的快照**照样是已关闭**，判据不红。
        # 本会话在别处已两次踩到同一个坑（见 ISSUE-LEDGER 的 D10 与 E1b）。
        snapshot["closed"] = stream.aclosed

    asyncio.run(_run())
    assert snapshot["closed"], "消费窗口耗尽后内层生成器没被关闭——那条流还在后台跑"
