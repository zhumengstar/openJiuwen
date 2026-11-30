# coding: utf-8
"""`delete_if_equals` 打真实存储（fakeredis）的往返判据。

**为什么单开一份**：`test_task_admission.py` 那一组用的是 `ConformingCache`
（内存字典替身），验的是准入闸**对端口语义的使用**是否正确。而
`StandaloneRuntimeRedisClient.delete_if_equals` 是全部实现件里**唯一有真实逻辑**
的一个——它把比对与删除交给存储端的脚本单次求值。脚本文本写错一个引号、
`eval` 的参数个数或顺序传反，替身一概照不出来，第一次暴露会在真实装配上。

fakeredis 执行脚本需要 `lupa`；缺它则本文件整体跳过，**跳过本身就是信号**：
那意味着这条路径在本机没有任何覆盖。
"""
from __future__ import annotations

import pytest

fakeredis = pytest.importorskip("fakeredis", reason="裸环境无 fakeredis")
pytest.importorskip("lupa", reason="fakeredis 执行服务端脚本需要 lupa，缺它则本路径零覆盖")
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.outbound.cache_redis.standalone import (  # noqa: E402
    StandaloneRuntimeRedisClient,
)

# **不加 `pytest.mark.anyio`／`anyio_backend`**：本仓 `pyproject.toml` 已设
# `asyncio_mode = "auto"`，异步判据直接写 `async def` 即被执行。再叠一层 anyio
# 标记会让两个插件重复包装同一个协程，实测导致同一份判据时绿时红
# （首次全过、随后稳定失败，而同样的代码在裸脚本与无标记的 pytest 里都正常）。


def _client() -> StandaloneRuntimeRedisClient:
    return StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())


async def test_matching_value_is_actually_deleted():
    """值相同 → 真删掉，且回 True。"""
    redis = _client()
    await redis.set("slot", b"mine", ttl_s=60)

    assert await redis.delete_if_equals("slot", b"mine") is True
    assert await redis.get("slot") is None


async def test_different_value_is_kept_and_reports_false():
    """值不同 → **一个字节都不能动**，回 False。

    这是本原语存在的理由：槽位已被别人重新占用时，迟到的释放不得删掉它。
    """
    redis = _client()
    await redis.set("slot", b"someone-else", ttl_s=60)

    assert await redis.delete_if_equals("slot", b"mine") is False
    assert await redis.get("slot") == b"someone-else"


async def test_missing_key_reports_false_without_raising():
    """键已不存在（到期被回收）→ 回 False，不抛。"""
    redis = _client()
    assert await redis.delete_if_equals("slot", b"mine") is False


async def test_byte_values_are_compared_verbatim_not_by_prefix():
    """逐字节相等才算相同——前缀相同不算。

    记号形如 `task_id:完整 uuid4 十六进制串`，若比较退化成前缀匹配，同一 `task_id` 的两次
    不同占用会被判成同一次，本原语就白加了。
    """
    redis = _client()
    await redis.set("slot", b"conv-a:1111aaaa", ttl_s=60)

    assert await redis.delete_if_equals("slot", b"conv-a:2222bbbb") is False
    assert await redis.get("slot") == b"conv-a:1111aaaa"
    assert await redis.delete_if_equals("slot", b"conv-a:1111aaaa") is True


async def test_the_whole_admission_round_trip_holds_against_a_real_store():
    """把准入闸架在真实存储上跑一遍完整往返：占用 → 到期被顶替 → 迟到释放不误伤。

    `test_task_admission.py` 里的同名场景走的是内存替身；这里换成真实存储，
    连脚本求值一起验。
    """
    from agent_runtime.adapters.outbound.concurrency.task_admission import (
        RedisTaskAdmission,
    )

    backing = fakeredis.aioredis.FakeRedis()
    gate = RedisTaskAdmission(StandaloneRuntimeRedisClient(backing), max_concurrent_tasks=1)

    token_a = await gate.try_acquire("task-a")
    assert token_a is not None
    assert await gate.current_count() == 1

    await backing.delete(token_a.split("#", 1)[0])   # 槽位到期被回收
    token_b = await gate.try_acquire("task-b")       # B 占到同一槽位
    assert token_b is not None

    await gate.release(token_a)                      # A 迟到的释放
    assert await gate.current_count() == 1, "A 的释放删掉了 B 的占用"
    assert await gate.try_acquire("task-c") is None, "并发上限被放大到 2"
