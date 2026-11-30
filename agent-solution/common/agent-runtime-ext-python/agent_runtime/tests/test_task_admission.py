# coding: utf-8
"""Feat-DFX-002b 准入控制：任务级准入闸判据。

`ConformingCache` 严格按 `RuntimeRedisClient` 端口语义实现（单次调用原子的
`setnx`），与 `test_bus_redis_admission.py` 同一套替身策略——验的是本件对端口
语义的使用是否正确，不连真 Redis（真连接往返见 `test_real_store_contract.py`）。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.concurrency.task_admission import (
    DEFAULT_SLOT_TTL_S,
    RedisTaskAdmission,
)
from agent_runtime.application.task_admission import is_unlimited, slot_key, slot_keys
from agent_runtime.tests.doubles import ConformingCache


def test_is_unlimited_only_true_for_negative_one():
    assert is_unlimited(-1) is True
    assert is_unlimited(0) is False
    assert is_unlimited(1) is False
    assert is_unlimited(-2) is False


def test_slot_keys_count_matches_limit_and_are_distinct():
    keys = slot_keys(3)
    assert keys == [slot_key(0), slot_key(1), slot_key(2)]
    assert len(set(keys)) == 3


def test_slot_keys_of_zero_is_empty_not_unlimited():
    """纯函数的行为：`range(0)` 天然给出空列表，不报「不限制」。

    装配层照常接受 `0`（零容量排空，合法值有 -1、0 与正整数），本条只钉纯函数本身
    对 0 的读数——调用方仍必须先判 `is_unlimited`，本函数不替 -1 兜底
    （模块文档已写明）。
    """
    assert slot_keys(0) == []


def test_acquire_up_to_limit_then_reject():
    """并发上限为 2：前两次占用成功，第三次因无可用槽位被拒绝。"""
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=2)

    async def _run():
        slot_a = await gate.try_acquire("task-a")
        slot_b = await gate.try_acquire("task-b")
        slot_c = await gate.try_acquire("task-c")
        return slot_a, slot_b, slot_c

    slot_a, slot_b, slot_c = asyncio.run(_run())
    assert slot_a is not None
    assert slot_b is not None
    assert slot_a != slot_b
    assert slot_c is None


def _slot_of(token: str) -> str:
    """从占用凭据里取出槽位键。

    凭据不再等于槽位键（详设 §1.6.1）：槽位键是确定性的、会被反复占用释放，
    凭据额外带一个本次占用独有的记号，释放时据此认出"是不是我这一次占的"。
    判据要断言"落在哪个槽位"时，得先把槽位键取出来。
    """
    return token.split("#", 1)[0]


def test_release_frees_the_slot_for_reuse():
    """释放后的槽位能被下一个请求重新占用——额度不会因为释放而"消失"。"""
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1)

    async def _run():
        slot_a = await gate.try_acquire("task-a")
        rejected = await gate.try_acquire("task-b")   # 唯一槽位已占用
        await gate.release(slot_a)
        slot_c = await gate.try_acquire("task-c")
        return slot_a, rejected, slot_c

    slot_a, rejected, slot_c = asyncio.run(_run())
    assert slot_a is not None
    assert rejected is None
    assert slot_c is not None
    # 池化槽位，释放后复用同一个键——但**凭据不同**：凭据 = 槽位键 + 本次占用
    # 独有的记号，正是这个差别让释放能认出"是不是我这一次占的"。
    assert _slot_of(slot_c) == _slot_of(slot_a)
    assert slot_c != slot_a


def test_release_is_idempotent():
    """重复释放同一个槽位不抛异常、不产生副作用——多条释放路径（终态/
    INPUT_REQUIRED/异常）都可能触发释放，不该要求调用方自己去重。
    """
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1)

    async def _run():
        slot_a = await gate.try_acquire("task-a")
        await gate.release(slot_a)
        await gate.release(slot_a)   # 不抛
        return await gate.try_acquire("task-b")

    result = asyncio.run(_run())
    assert result is not None


def test_concurrent_acquisitions_never_exceed_the_limit():
    """并发场景：N 个请求同时抢 M 个槽位（N > M），成功数恰好等于 M，
    不多不少——验的是 `setnx` 单命令原子性在真并发下确实生效，不是靠
    "先来后到"这种非并发假设蒙对的。
    """
    redis = ConformingCache()
    limit = 3
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=limit)

    async def _run():
        return await asyncio.gather(
            *(gate.try_acquire(f"task-{i}") for i in range(10))
        )

    results = asyncio.run(_run())
    granted = [r for r in results if r is not None]
    assert len(granted) == limit
    assert len(set(granted)) == limit   # 无人抢到同一个槽位


def test_slot_ttl_is_passed_through_to_redis():
    """槽位必须带 TTL——占用者崩溃且未走到 release 时不能永久占着不放。"""
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1, slot_ttl_s=42)

    slot_a = asyncio.run(gate.try_acquire("task-a"))
    assert slot_a is not None
    assert redis.ttls[_slot_of(slot_a)] == 42


def test_default_slot_ttl_is_used_when_not_overridden():
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1)

    slot_a = asyncio.run(gate.try_acquire("task-a"))
    assert slot_a is not None
    assert redis.ttls[_slot_of(slot_a)] == DEFAULT_SLOT_TTL_S


# ---------------------------------------------------------------------------
# 槽位生命周期：占用凭据、释放语义、权威计数（详设 §1.6 / §2.3，2026-09-06 新增）
#
# 这四条守的是同一个缺陷家族：槽位键确定性且被反复复用，因此"按键释放"
# 无法分辨是不是自己那一次占用。裸删的后果是**并发上限被凭空放大**——
# 不是丢一次释放那么轻。
# ---------------------------------------------------------------------------


def test_release_after_ttl_expiry_does_not_evict_the_new_holder():
    """**本组核心判据**：占用超过 TTL 被回收后，迟到的释放不得删掉后来者的占用。

    可达路径（真实、非构造）：任务 A 执行时长超过槽位 TTL，键到期消失；
    任务 B 占到同一个槽位；A 这才走到释放。若释放是按键裸删，删掉的是 B 的
    占用——容量凭空多出一格，而 B 仍在执行。

    这里用"直接抹掉键"模拟到期：`ConformingCache` 不跑真实过期定时器，
    而到期在语义上就是键消失，两者对本判据等价。
    """
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1)

    async def _run():
        token_a = await gate.try_acquire("task-a")
        # 槽位到期被回收（A 仍在执行，只是它的占用记录没了）
        redis.data.pop(_slot_of(token_a), None)
        token_b = await gate.try_acquire("task-b")   # B 占到同一个槽位
        await gate.release(token_a)                  # A 姗姗来迟的释放
        still_held = await gate.try_acquire("task-c")   # 还能不能再挤进来
        return token_a, token_b, still_held

    token_a, token_b, still_held = asyncio.run(_run())
    assert token_b is not None
    assert _slot_of(token_b) == _slot_of(token_a)   # 确实是同一个槽位
    assert still_held is None, (
        "A 迟到的释放把 B 的占用删掉了：唯一槽位又能被 task-c 占到，"
        "并发上限从 1 被放大成 2，而 B 仍在执行"
    )


def test_release_with_a_stale_credential_warns_instead_of_staying_silent():
    """记号不匹配是"槽位 TTL 配小了"的**唯一可观测信号**，不得静默吞掉。"""
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1)

    async def _run():
        token_a = await gate.try_acquire("task-a")
        redis.data.pop(_slot_of(token_a), None)
        await gate.try_acquire("task-b")
        await gate.release(token_a)

    import logging
    logger = logging.getLogger(
        "agent_runtime.adapters.outbound.concurrency.task_admission"
    )
    records = []

    class _Capture(logging.Handler):  # NOSONAR(S4792)
        def emit(self, record):
            records.append(record)

    handler = _Capture()
    logger.addHandler(handler)
    try:
        asyncio.run(_run())
    finally:
        logger.removeHandler(handler)

    warnings = [r for r in records if r.levelno >= logging.WARNING]
    assert warnings, "记号不匹配却一声不吭——TTL 配小了将永远无法被发现"


def test_a_malformed_credential_raises_instead_of_deleting_something():
    """凭据格式非法没有合法场景，必须抛——静默容忍会把接线错误拖到线上。"""
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=1)

    async def _run():
        await gate.try_acquire("task-a")
        # 裸槽位键：改造前的凭据形态，正是不能再被接受的那一种
        await gate.release(slot_key(0))

    try:
        asyncio.run(_run())
    except ValueError:
        pass
    else:
        raise AssertionError("传入裸槽位键（旧凭据形态）竟被接受")
    # 而且不能顺手把槽位删了
    assert asyncio.run(gate.try_acquire("task-b")) is None, (
        "抛异常之前已经把槽位删掉了——异常路径不该有副作用"
    )


def test_current_count_reads_the_slots_not_a_registry():
    """权威计数直接数槽位键——与 503 判定读同一批数据（详设 §2.3）。"""
    redis = ConformingCache()
    gate = RedisTaskAdmission(redis, max_concurrent_tasks=3)

    async def _run():
        empty = await gate.current_count()
        t1 = await gate.try_acquire("task-1")
        await gate.try_acquire("task-2")
        two = await gate.current_count()
        await gate.release(t1)
        one = await gate.current_count()
        return empty, two, one

    assert asyncio.run(_run()) == (0, 2, 1)
