# coding: utf-8

"""连接池池满行为的判据（Feat-Func-003b §9.3 的两侧差异）。

## 为什么需要这条判据

上位规格 §5.2 登记「连接池等待上限未设、默认无限等待、池耗尽时无限期阻塞」——
**那描述的是另一语言侧连接池的属性**。本侧客户端库的行为不同：池满立刻抛错。

我方详设曾照抄那条描述，并在验收报告里把它列为「最危险的一条，因为它不触发任何
超时或错误」。**一条不存在的风险被抬到了报告的最高优先级**——团队会按它做防护，
或在排查真实问题时被引向错误方向。

本判据把实测事实钉住，使下一次照抄立刻转红。

## 判什么

池满时**立刻抛错**，而非阻塞等待。

## 期望值来源

客户端库的实际行为（本判据即是对它的固化）。**不由我方代码推出**——我方不实现
连接池，只消费它。

## 怎样才会失败

客户端库若在某个版本改为阻塞等待，这条转红——那时应重新评估详设 §9.3 的两侧差异说明。
"""
from __future__ import annotations

import pytest

pytest.importorskip("redis")


def test_pool_raises_immediately_when_exhausted() -> None:
    """池满时立刻抛错，**不阻塞**。

    这是本侧与上位描述最关键的差异：上位说「无限期阻塞、不超时不报错」，
    本侧是一个**会报错的确定性失败**。

    **测的是分配路径而非取连接**：取连接会真连服务端，本判据只关心池的分配逻辑，
    故直接调分配方法——它不建立真实连接。
    """
    from redis.asyncio.connection import ConnectionPool
    from redis.exceptions import MaxConnectionsError

    pool = ConnectionPool(max_connections=2)
    held = [pool.get_available_connection() for _ in range(2)]
    assert len(held) == 2

    with pytest.raises(MaxConnectionsError):
        pool.get_available_connection()


def test_pool_limit_is_configurable() -> None:
    """并发上限**可配**，不是硬编码。

    上位描述为「硬编码不可配置」，本侧是构造参数。
    """
    from redis.asyncio.connection import ConnectionPool

    assert ConnectionPool(max_connections=7).max_connections == 7


def test_blocking_pool_has_default_timeout_not_infinite_wait() -> None:
    """库另有阻塞型池，且它**默认带超时**，也不是无限等待。

    这条排除最后一种可能——即使部署方改用阻塞型池，也不会得到「无限期阻塞」。
    """
    import inspect

    from redis.asyncio.connection import BlockingConnectionPool

    timeout_default = inspect.signature(BlockingConnectionPool.__init__).parameters[
        "timeout"
    ].default
    assert timeout_default is not None
    assert isinstance(timeout_default, (int, float)) and timeout_default > 0


def test_pool_exhaustion_is_retried_within_bounds_then_fails() -> None:
    """池满经韧性层**有界重试后失败**，不是立刻上抛、也不是无限重试。

    这条钉的是**两层叠加**的结果，任一侧变化都会转红：

    - 池侧：池满立刻抛「连接数过多」
    - 韧性层：该错误**继承自客户端库的连接错误**，故落进可重试类型

    **为什么重试是对的**：池由协程共享，池满往往是瞬时状态——其他协程用完
    就还回来了。有界退避正好给它们让路。**为什么必须有界**：池满若是真的容量
    不足，无限重试会把容量问题伪装成延迟问题。

    **这条判据能失败**：改可重试类型的构成、改重试次数、改退避序列，都转红。
    """
    import asyncio

    from redis.exceptions import MaxConnectionsError

    from agent_runtime.adapters.outbound.cache_redis.resilient import (
        ResilientRuntimeRedisClient,
        RetryPolicy,
    )

    attempts: list[str] = []
    slept: list[float] = []

    class _AlwaysPoolFull:
        @staticmethod
        async def get(key: str):  # noqa: ANN202
            attempts.append(key)
            raise MaxConnectionsError("Too many connections")

    async def _record_sleep(seconds: float) -> None:
        slept.append(seconds)

    async def _run():
        # FEAT-003-STRUCT：重试默认改为不重试（max_attempts=1），本判据验的是「显式配
        # max_attempts>1 时的有界重试+退避」，故显式构造策略而非依赖默认值。
        client = ResilientRuntimeRedisClient(
            _AlwaysPoolFull(),
            policy=RetryPolicy(max_attempts=3, base_delay_s=0.05),
            sleep=_record_sleep,
        )
        with pytest.raises(Exception) as caught:  # noqa: PT011  下面按类型名断言
            await client.get("k")
        return caught.value

    error = asyncio.run(_run())

    assert type(error).__name__ == "RedisUnavailableError", (
        f"池满耗尽重试后应归为存储不可用，实得 {type(error).__name__}"
    )
    assert len(attempts) == 3, f"应尝试 3 次，实得 {len(attempts)} 次"
    assert slept == [0.05, 0.1], f"退避序列应为 [0.05, 0.1]，实得 {slept}"
    assert sum(slept) < 1.0, (
        f"重试总等待 {sum(slept)} 秒——超过 1 秒会把容量问题伪装成延迟问题"
    )
