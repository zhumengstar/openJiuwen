# coding: utf-8

"""TodolistSeam：task-scoped opaque payload 存储接缝（裸 fake cache + venv fakeredis）。

## 本篇锁的核心事实

Todolist 的键**不带过期**——权威 `FEAT-003` §5.1.4 明写该存储不自行设置 TTL、
不调用 `setex` 或 `expire`，回收由外部 Redis 连接池配置或运维侧统一管理。
故接缝走端口的**具名外部治理写入**，而非通用写入（后者强制带过期）。

**上游对标范围内该能力尚未实现**，本接缝是我方多走的一步，等上游追认。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.application.todolist_seam import (
    DEFAULT_TODOLIST_KEY_PREFIX,
    TodolistSeam,
)
from agent_runtime.tests.doubles import ConformingCache


def _run(coro):
    return asyncio.run(coro)


def test_save_load_roundtrip_opaque():
    async def run():
        seam = TodolistSeam(ConformingCache())
        await seam.save("task-1", b"\x00opaque-todo-payload\x01")
        return await seam.load("task-1")

    assert _run(run()) == b"\x00opaque-todo-payload\x01"


def test_key_is_task_scoped_with_prefix():
    cache = ConformingCache()
    seam = TodolistSeam(cache, key_prefix="dep:todo:")
    _run(seam.save("t9", b"x"))
    # key = keyPrefix + taskId（任务级隔离，非 tenant/agent/conversation）
    assert "dep:todo:t9" in cache.data


def test_write_does_not_go_through_general_path():
    """接缝走具名外部治理写入，**不走通用写入**。

    期望值来源：权威 `FEAT-003` §5.1.4「不调用 `setex` 或 `expire`」。

    **这条判据能失败**：把接缝改回通用写入立刻转红——假实现会在 `ttls` 里
    留下过期值，而权威要求这个键不该有过期。
    """
    cache = ConformingCache()
    _run(TodolistSeam(cache).save("t1", b"x"))
    generic = [op for op in cache.ops if op.split(":", 1)[0] in ("set", "setex", "setnx")]
    assert generic == [], (
        f"Todolist 走了通用写入并被施加过期：{generic}——"
        "权威明写该存储不自行设置 TTL，回收由外部统一管理"
    )


def test_load_absent_returns_none():
    assert _run(TodolistSeam(ConformingCache()).load("nope")) is None


def test_clear_removes():
    async def run():
        cache = ConformingCache()
        seam = TodolistSeam(cache)
        await seam.save("t1", b"x")
        await seam.clear("t1")
        return await seam.load("t1")

    assert _run(run()) is None


def test_roundtrip_on_real_redis_semantics():
    # venv：真实 Redis 语义（fakeredis）验 opaque bytes 往返 + **无过期**
    pytest.importorskip("redis")
    fakeredis = pytest.importorskip("fakeredis")
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient

    async def run():
        client = fakeredis.aioredis.FakeRedis()
        seam = TodolistSeam(StandaloneRuntimeRedisClient(client))
        await seam.save("t1", b"\x00todo\x01")
        got = await seam.load("t1")
        ttl = await client.ttl(f"{DEFAULT_TODOLIST_KEY_PREFIX}t1")
        return got, ttl

    got, ttl = _run(run())
    assert got == b"\x00todo\x01"
    # -1 = 键存在但无过期。真实 Redis 语义下确认权威要求已落地
    assert ttl == -1, f"Todolist 键被施加了过期：ttl={ttl}"
