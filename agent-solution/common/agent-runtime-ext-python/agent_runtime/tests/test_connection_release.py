# coding: utf-8

"""连接显式释放与未知帧告警的判据（Feat-Func-003b §13、Feat-Func-002b §13）。

## 判什么

两条此前登记为缺口的行为：

- **连接资源无显式释放**——关停时连接由进程退出回收，非优雅关闭
- **未知原生类型已过滤但无告警**——过滤是对的，但静默过滤让「框架产出了预期外的形态」
  在运行期完全不可见

## 期望值来源

我方详设两处 §13 的登记条目本身。**不由被测代码推出**——期望值是「该有而没有的行为」，
它们在写判据时还不存在。

## 怎样才会失败

- 去掉释放 → 释放那几条转红
- 释放不穿透包装层 → 穿透那条转红
- 过滤时不记日志 → 告警那条转红
"""
from __future__ import annotations

import asyncio
import logging

import pytest

from agent_runtime.adapters.outbound.cache_redis.resilient import (
    ResilientRuntimeRedisClient,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import (
    StandaloneRuntimeRedisClient,
)


class _NativeClient:
    """原生客户端替身：记录关闭是否被调用。"""

    def __init__(self, *, method: str = "aclose", boom: bool = False) -> None:
        self.closed = False
        self._boom = boom
        if method:
            setattr(self, method, self._close)

    async def _close(self) -> None:
        if self._boom:
            raise RuntimeError("关闭时炸了")
        self.closed = True


# ── 显式释放 ─────────────────────────────────────────────────


def test_client_releases_native_connection() -> None:
    """实现件释放底层连接。

    不释放的后果不是泄漏而是**不优雅**：服务端会看到一批未走关闭握手的连接——
    在连接数受限或有连接审计的部署里，那既占配额也污染监控。

    **这条判据能失败**：去掉释放立刻转红。
    """
    native = _NativeClient()
    client = StandaloneRuntimeRedisClient(native)

    asyncio.run(client.aclose())

    assert native.closed is True, "底层连接未被释放"


def test_release_penetrates_the_resilient_wrapper() -> None:
    """释放**穿透韧性包装层**。

    生产装配里客户端总是被韧性件包着（工厂的返回形态）。释放不穿透，
    等于在生产上完全不生效——而单测直接用实现件时看不出来。

    **这条判据能失败**：去掉穿透立刻转红。
    """
    native = _NativeClient()
    wrapped = ResilientRuntimeRedisClient(StandaloneRuntimeRedisClient(native))

    asyncio.run(wrapped.aclose())

    assert native.closed is True, "释放未穿透包装层——生产装配下完全不生效"


@pytest.mark.parametrize("method", ["aclose", "close"])
def test_both_close_method_names_are_tried(method: str) -> None:
    """两种关闭方法名都试。

    客户端库在不同版本里用过不同的名字；只认一个会让另一版本静默不释放。
    """
    native = _NativeClient(method=method)
    asyncio.run(StandaloneRuntimeRedisClient(native).aclose())

    assert native.closed is True, f"未识别 {method} 方法名"


def test_client_without_close_method_is_tolerated() -> None:
    """底层不提供关闭方法时静默跳过，**不抛出**。

    那说明它的生命周期由别处管（例如集成方注入的自封装组件）。
    """
    asyncio.run(StandaloneRuntimeRedisClient(object()).aclose())


def test_close_failure_does_not_raise() -> None:
    """关闭失败**不抛出**。

    关停路径上的异常会掩盖真正的关停原因——一次关闭失败不该让整条关停链断掉。

    **这条判据能失败**：把异常改为上抛立刻转红。
    """
    native = _NativeClient(boom=True)
    asyncio.run(StandaloneRuntimeRedisClient(native).aclose())   # 不抛出即通过


# ── 未知帧告警 ───────────────────────────────────────────────


def test_untyped_frame_is_filtered_with_warning(caplog) -> None:  # noqa: ANN001
    """无类型标记的帧被过滤，**并留下告警**。

    过滤本身是对的：把认不出的帧当内容投出去会污染对外流。但静默过滤会让
    「框架产出了预期外的形态」在运行期完全不可见——表现为结果莫名少了一段，
    而没有任何线索指向这里。

    **这条判据能失败**：去掉日志立刻转红。
    """
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import (
        OutputSchemaToChunk,
    )

    class _Untyped:
        payload = {"content": "认不出的东西"}

    with caplog.at_level(logging.WARNING):
        result = OutputSchemaToChunk().map_one(_Untyped())

    assert result is None, "无类型帧应被过滤"
    assert any("已过滤" in r.message for r in caplog.records), (
        "过滤未留下告警——运行期无从发现框架产出了预期外的形态"
    )


def test_warning_does_not_leak_frame_content(caplog) -> None:  # noqa: ANN001
    """告警**只记结构不记内容**。

    帧载荷可能含业务文本或凭据。属性名与类型足够定位是哪种帧被丢了；
    内容进日志则是一处泄漏面。

    **这条判据能失败**：把载荷记进日志立刻转红。
    """
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import (
        OutputSchemaToChunk,
    )

    secret = "不该出现在日志里的业务文本"

    class _Untyped:
        payload = {"content": secret}

    with caplog.at_level(logging.WARNING):
        OutputSchemaToChunk().map_one(_Untyped())

    for record in caplog.records:
        assert secret not in record.getMessage(), "告警把帧内容记进了日志"
