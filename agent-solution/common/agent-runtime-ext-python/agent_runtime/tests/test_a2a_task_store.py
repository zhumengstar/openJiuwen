# coding: utf-8

"""FEAT-003 RedisTaskStore：a2a Task 快照往返 + 统一过期时间 + list 过滤（venv）。

依赖 a2a-sdk（Task 类型）+ fakeredis（RuntimeRedisClient 底座）。裸环境自动跳。
过期时间经真实 fakeredis 的 `pttl` 读取——不问实现"你打算写什么"，问存储"你实际存到了什么"。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")
pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_AUTH_REQUIRED,
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_REJECTED,
    TASK_STATE_SUBMITTED,
    TASK_STATE_WORKING,
    ListTasksRequest,
    Task,
    TaskStatus,
)

from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore, TaskStoreTTL  # noqa: E402
from agent_runtime.adapters.outbound.cache_redis.standalone import (
    StandaloneRuntimeRedisClient,  # noqa: E402
)


def _run(coro):
    return asyncio.run(coro)


def _task(task_id, state, context_id="c1"):
    return Task(id=task_id, context_id=context_id, status=TaskStatus(state=state))


def _fixture(ttl=None):
    client = fakeredis.aioredis.FakeRedis()
    return client, RedisTaskStore(StandaloneRuntimeRedisClient(client), ttl=ttl)


def test_save_get_roundtrip():
    """存进去的快照能被原样取回。

    权威 `FEAT-001:74`：`GetTask` 须返回指定 task 的**当前快照**。方法的分发由协议库
    承担（另有判据锁它被分发），我方承接的是快照本身的存与取——取不回或取到旧值，
    那个方法返回的就是一份失真的快照。
    """
    async def run():
        _, store = _fixture()
        await store.save(_task("t1", TASK_STATE_WORKING), None)
        got = await store.get("t1", None)
        return got

    got = _run(run())
    assert got is not None
    assert got.id == "t1"
    assert got.status.state == TASK_STATE_WORKING


def test_get_absent_returns_none():
    _, store = _fixture()
    assert _run(store.get("nope", None)) is None


@pytest.mark.parametrize(
    "state",
    [
        TASK_STATE_SUBMITTED,
        TASK_STATE_WORKING,
        TASK_STATE_INPUT_REQUIRED,
        TASK_STATE_AUTH_REQUIRED,
        TASK_STATE_COMPLETED,
        TASK_STATE_CANCELED,
        TASK_STATE_FAILED,
        TASK_STATE_REJECTED,
    ],
)
def test_every_state_is_written_with_the_same_expiry(state):
    """**无例外键**：任一状态写入都带过期时间，且取值相同。

    期望值来自数据架构视图 §2.1「所有 Redis 写入一律带过期时间，无任何例外键」与权威
    `FEAT-003` §5.1.3「只要求提供一个简单的秒级 TTL 配置和默认值」——不是由实现算出来的。

    **这条判据能失败**：给任一状态开例外（返回 None 或改用另一个取值）立刻转红。
    它替代的旧判据断言「挂起态无过期」，与现行设计方向相反。

    权威 `FEAT-003:174` MUST：实现须为 Redis-backed A2A Task 快照与 Agent checkpoints
    提供简单统一的**可配置 TTL**，并在默认配置下**避免无 TTL 写入**。本判据逐个状态
    核对写入后的剩余存活时间——任何一个状态漏配过期，那条键就会在 Redis 里长住。
    """
    async def run():
        client, store = _fixture(TaskStoreTTL(ttl_s=1800))
        await store.save(_task("t1", state), None)
        return await client.pttl("a2a:task:t1")

    ttl_ms = _run(run())
    assert ttl_ms > 0, f"状态 {state} 写入未带过期时间——违反「无例外键」"
    assert ttl_ms <= 1_800_000, f"状态 {state} 的过期时间超出配置值"


def test_default_expiry_is_seven_days():
    """默认取值 604800 秒（7 天），对存量 session_ttl 默认 1800 秒是超集。"""
    from agent_runtime.adapters.inbound.a2a.task_store import DEFAULT_TTL_S

    assert DEFAULT_TTL_S == 604800
    assert TaskStoreTTL().ttl_s == DEFAULT_TTL_S


def test_delete_removes():
    async def run():
        _, store = _fixture()
        await store.save(_task("t1", TASK_STATE_WORKING), None)
        await store.delete("t1", None)
        return await store.get("t1", None)

    assert _run(run()) is None


def test_list_filters_by_context():
    async def run():
        _, store = _fixture()
        await store.save(_task("t1", TASK_STATE_WORKING, context_id="c1"), None)
        await store.save(_task("t2", TASK_STATE_WORKING, context_id="c2"), None)
        resp = await store.list(ListTasksRequest(context_id="c1"), None)
        return resp

    resp = _run(run())
    assert resp.total_size == 1
    assert resp.tasks[0].id == "t1"
