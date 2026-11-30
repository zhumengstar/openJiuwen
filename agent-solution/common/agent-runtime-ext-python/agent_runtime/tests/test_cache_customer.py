# coding: utf-8

"""FEAT-003 CustomerRuntimeRedisClient 透传 + factory store 注入 seam（venv，fakeredis）。

用 StandaloneRuntimeRedisClient(fakeredis) 充当集成方封装组件，验 CustomerRuntimeRedisClient 逐方法透传；
验 build_cache_store(store=...) 优先采用注入的客户 Bean（§4.1 不新增 endpoint_type）。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.outbound.cache_redis.customer import (
    CustomerRuntimeRedisClient,  # noqa: E402
)
from agent_runtime.adapters.outbound.cache_redis.factory import (  # noqa: E402
    CacheConfig,
    build_cache_store,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import (
    StandaloneRuntimeRedisClient,  # noqa: E402
)


def _run(coro):
    return asyncio.run(coro)


def _customer():
    # 集成方封装组件（此处用 standalone 充当，已满足 RuntimeRedisClient bytes 面）
    component = StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())
    return CustomerRuntimeRedisClient(component)


def test_passthrough_set_get_delete_exists():
    """最小命令面逐个跑通：带 TTL 写入、读取、存在性判断、删除。

    权威 `FEAT-003:61` 要求 runtime Redis 操作接口**必须提供**当前消费方需要的最小
    读写、TTL、删除、存在性判断、批量读取与扫描语义；`FEAT-003:175` 重申实现必须让
    使用方通过统一接口完成这些语义。
    """
    async def run():
        s = _customer()
        await s.set("k", b"v", ttl_s=100)
        got = await s.get("k")
        exists = await s.exists("k")
        await s.delete("k")
        gone = await s.get("k")
        return got, exists, gone

    got, exists, gone = _run(run())
    assert got == b"v"
    assert exists is True
    assert gone is None


def test_passthrough_mget_and_scan():
    async def run():
        s = _customer()
        await s.set("a2a:task:1", b"1", ttl_s=604800)
        await s.set("a2a:task:2", b"2", ttl_s=604800)
        vals = await s.mget(["a2a:task:1", "a2a:task:2", "missing"])
        keys = [k async for k in s.scan("a2a:task:*")]
        return vals, keys

    vals, keys = _run(run())
    assert vals == [b"1", b"2", None]
    assert len(keys) == 2


def test_factory_store_injection_takes_precedence():
    """注入的客户实现优先于默认拓扑装配（权威 `FEAT-003:41`、`FEAT-003:172`）。

    `:41` MUST：须提供集成方封装组件的适配扩展点，使其在**不改业务代码**的前提下承接操作；
    `:172` 要求明确默认策略与客户策略的**装配优先级**。本判据断言注入件被直接采用、
    不被默认拓扑覆盖——优先级反了的话，客户组件永远接不进来。
    """
    injected = _customer()
    got = build_cache_store(CacheConfig(endpoint_type="standalone"), store=injected)
    assert got is injected  # 客户 Bean 注入优先，直接采用


def test_passthrough_new_commands():
    """端口不提供 CAS 之后的命令面：setex / setnx / 具名外部治理写入 逐方法透传集成方封装组件（对齐 java）。"""
    async def run():
        s = _customer()
        await s.setex("k", 30, b"v")
        first = await s.setnx("k2", b"v2", ttl_s=604800)
        second = await s.setnx("k2", b"other", ttl_s=604800)  # 已存在 → 拒（一次性领取语义）
        await s.write_externally_governed("k3", b"v3")
        return await s.get("k"), first, second, await s.get("k2")

    value, first, second, v2 = _run(run())
    assert value == b"v"
    assert first is True and second is False
    assert v2 == b"v2"
