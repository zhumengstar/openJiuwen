# coding: utf-8

"""未处理异常的兜底日志必须可定位的判据（可观测性：日志是唯一定位入口）。

## 它锁的是什么

`adapters/inbound/a2a/executor.py` 对未处理异常一律转成固定文案 `Internal error`
再抛——**对外不给任何定位信息，那是有意的**（异常原文常含内部实现细节，而协议库
会把它原样透传给调用方）。

代价是：那行日志成了**唯一的定位入口**。它此前不带任务标识，于是运维拿着用户报的
task_id 在日志里找不到对应那一条——一次故障的定位从「查一行」变成「按时间窗猜」。

## 判的是日志记录，不是源码文本

读源码查有没有 `task_id` 字样只能证明「写了」，证明不了「写进了那条记录」。
本判据捕获真实的日志记录并读它格式化后的消息。

## 每条判据怎样会失败

- 兜底日志去掉任务标识 → 第一条红
- 对外文案改成含异常原文 → 第二条红（那是另一条红线，此处一并锁住）
"""
from __future__ import annotations

import asyncio
import logging

from a2a.utils.errors import InternalError

from agent_runtime.adapters.inbound.a2a.executor import (
    INTERNAL_ERROR_MESSAGE,
    A2AAgentExecutor,
)
from agent_runtime.tests.doubles import ConformingHandler, RecordingEventQueue


class _Boom(ConformingHandler):
    """处理器抛一个**带内部细节**的异常——那正是不该外泄的东西。

    **基于全仓共享的合规替身，只覆写要定制的那一个方法**：自建一份会让口径漂移，
    且每份都可能宽松得不一样（`tools/harness_coverage_guard.py` 守这条）。
    """

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        for _ in ():  # pragma: no cover - 使其成为异步生成器
            yield
        raise RuntimeError("内部实现细节：/opt/secret/path 连接串失效")


class _Ctx:
    """最小请求上下文：只提供执行器实际读取的那几项。"""

    task_id = "task-4321"
    context_id = "conv-8765"
    message = None
    current_task = None

    @staticmethod
    def get_user_input() -> str:
        return "你好"


def _run_and_capture(caplog) -> tuple[Exception | None, list[str]]:  # noqa: ANN001
    executor = A2AAgentExecutor(_Boom(), agent_id="agent-x")
    raised: Exception | None = None

    async def _drive() -> None:
        # **故意传最小替身**：本判据只驱动兜底分支，不需要协议库的完整上下文；
        # 抑制只加在这一行（替身刻意不实现全部方法面，那是判据的意图）。
        await executor.execute(_Ctx(), RecordingEventQueue())  # type: ignore[arg-type]

    with caplog.at_level(logging.ERROR):
        try:
            asyncio.run(_drive())
        except Exception as exc:  # noqa: BLE001  本判据就是要看它抛什么
            raised = exc
    return raised, [r.getMessage() for r in caplog.records]


def test_the_fallback_log_carries_the_task_identifiers(caplog) -> None:  # noqa: ANN001
    """兜底日志里带得到 task 与 context 标识。

    对外只给固定文案，这行日志是唯一定位入口。

    **这条判据能失败**：把任务标识从日志里去掉立刻转红。
    """
    _raised, messages = _run_and_capture(caplog)

    joined = "\n".join(messages)
    assert joined, "兜底路径一条日志都没记——故障将完全不可定位"
    assert "task-4321" in joined, f"兜底日志不带 task 标识：{joined}"
    assert "conv-8765" in joined, f"兜底日志不带 context 标识：{joined}"


def test_the_outward_message_stays_fixed_and_leaks_nothing(caplog) -> None:  # noqa: ANN001
    """对外文案仍是固定的那一句，异常原文不外泄。

    **这条判据能失败**：把异常原文拼进对外文案立刻转红。
    """
    raised, _messages = _run_and_capture(caplog)

    assert raised is not None, "未处理异常没有向外传播"
    text = str(raised)
    assert "/opt/secret/path" not in text, f"异常原文外泄到对外文案：{text}"
    assert INTERNAL_ERROR_MESSAGE in text or isinstance(raised, InternalError), (
        f"对外文案不是约定的固定文案：{text}"
    )
