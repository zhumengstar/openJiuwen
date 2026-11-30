# coding: utf-8
"""总线故障恢复的公开出口：Java 次序、合法 JSON 与关停资源收尾。"""
from __future__ import annotations

import asyncio
import gc
import json
import warnings
from typing import Any

import pytest

from agent_runtime.adapters.bus_wire import encode_projection
from agent_runtime.adapters.outbound.bus.redis_admission import (
    RedisProjectionStore,
)
from agent_runtime.tests.test_bus_consume_robustness import _redis, _step

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


class _WirePublisher:
    def __init__(self) -> None:
        self.sent: list[Any] = []
        self.wires: list[str] = []

    async def publish(self, projection: Any) -> None:
        self.wires.append(encode_projection(projection))
        self.sent.append(projection)


class _TerminalSequenceWriteFailsOnce:
    """只在记录已经成功写入、终态次序写回时注入一次网络故障。"""

    def __init__(self, inner: Any) -> None:
        self.inner = inner
        self.failed = False

    def __getattr__(self, name: str) -> Any:
        return getattr(self.inner, name)

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        if key.startswith("runtime:bus:projection-seq:") and json.loads(value).get("terminal") and not self.failed:
            self.failed = True
            raise ConnectionError("one sequence write failed")
        await self.inner.set(key, value, ttl_s=ttl_s)


@pytest.mark.parametrize("response_id", [float("inf"), float("-inf"), float("nan")])
def test_bus_wire_encoder_refuses_non_json_numeric_ids(response_id: float) -> None:
    """宿主自带桥/发布端同样不得把非有限数值序列化成裸 JSON 常量。"""
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    projection = BusProjection(
        kind=ProjectionKind.RESPONSE, family=EventFamily.INVOCATION, tenant_id="t-1", event_id="event",
        causation_message_id="m", correlation_id="c", trace_id="tr", occurred_at=1.0, task_id="task",
        inline_payload={"a2aResponse": {"jsonrpc": "2.0", "id": response_id, "result": {}}},
    )
    with pytest.raises(ValueError):
        encode_projection(projection)


@pytest.mark.parametrize("failure_at", ["publish", "mark"])
async def test_closing_bus_retry_during_backoff_leaves_no_unawaited_coroutine(failure_at: str) -> None:
    """Java close 超时后关闭调度资源；Python 取消退避时同样不能遗留尚未等待的重试协程。"""
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore
    from agent_runtime.application.bus_projection_relay import BusResponseRelay
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    class _Store(InMemoryProjectionStore):
        async def mark_published(self, tenant_id: str, event_id: str) -> None:
            if failure_at == "mark":
                raise ConnectionError("mark offline")
            await super().mark_published(tenant_id, event_id)

    class _Publisher(_WirePublisher):
        async def publish(self, projection: Any) -> None:
            if failure_at == "publish":
                raise ConnectionError("publisher offline")
            await super().publish(projection)

    sleeping = asyncio.Event()

    async def backoff(_delay: float) -> None:
        sleeping.set()
        await asyncio.Event().wait()

    store = _Store()
    relay = BusResponseRelay(store=store, publisher=_Publisher(), sleep=backoff)
    projection = BusProjection(
        kind=ProjectionKind.ACCEPTED, family=EventFamily.INVOCATION, tenant_id="t-1", event_id="event",
        causation_message_id="m", correlation_id="c", trace_id="tr", occurred_at=1.0, task_id="task",
        inline_payload={"idempotencyResult": "CREATED"},
    )
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always", RuntimeWarning)
        assert await relay.project(projection)
        await asyncio.wait_for(sleeping.wait(), timeout=1)
        await relay.aclose(drain_s=0)
        await asyncio.sleep(0)
        gc.collect()
        assert not [str(w.message) for w in caught if issubclass(w.category, RuntimeWarning)]
    assert [p.event_id for p in await store.pending("t-1", 10)] == ["event"]


@pytest.mark.parametrize("revision", [10, 20])
async def test_partial_projection_write_preserves_the_highest_revision(revision: int) -> None:
    """Java 的修订号必须递增；记录已落而次序缓存过时时仍须拒绝较小或相等修订号。"""
    from agent_runtime.domain.bus.projection import ProjectionOrderViolation

    class _RevisionWriteFailsOnce(_TerminalSequenceWriteFailsOnce):
        async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
            if (key.startswith("runtime:bus:projection-seq:")
                    and json.loads(value).get("revision") == 20 and not self.failed):
                self.failed = True
                raise ConnectionError("revision write failed")
            await self.inner.set(key, value, ttl_s=ttl_s)

    redis = _RevisionWriteFailsOnce(_redis())
    store = RedisProjectionStore(redis, ttl_s=600)
    try:
        assert await store.append(_step("ACCEPTED", "accepted"))
        with pytest.raises(ConnectionError, match="revision write failed"):
            await store.append(_step("INPUT_REQUIRED", "waiting", 20))
        restored = RedisProjectionStore(redis, ttl_s=600)
        with pytest.raises(ProjectionOrderViolation, match="projection revision must increase"):
            await restored.append(_step("INPUT_REQUIRED", "older", revision))
        assert await restored.append(_step("INPUT_REQUIRED", "newer", 21))
    finally:
        await redis.aclose()


async def test_projection_recovery_is_batched_and_scoped_to_the_same_sequence() -> None:
    """别的租户/Task/correlation/查询响应不推进本序列；历史读取每批至多100项。"""
    from dataclasses import replace

    class _MeasuredRedis:
        def __init__(self) -> None:
            self.inner = _redis()
            self.batch_sizes: list[int] = []

        def __getattr__(self, name: str) -> Any:
            return getattr(self.inner, name)

        async def mget(self, keys: list[str]) -> Any:
            self.batch_sizes.append(len(keys))
            return await self.inner.mget(keys)

    redis = _MeasuredRedis()
    store = RedisProjectionStore(redis, ttl_s=600)
    try:
        for n in range(103):
            assert await store.append(replace(_step("ACCEPTED", f"unrelated-{n}"), task_id=f"task-{n + 2}"))
        for n, changed in enumerate(({"tenant_id": "other"}, {"task_id": "other"}, {"correlation_id": "other"})):
            assert await store.append(replace(_step("ACCEPTED", f"foreign-accepted-{n}"), **changed))
            assert await store.append(replace(_step("TERMINAL", f"foreign-terminal-{n}", 99), **changed))
        assert await store.append(replace(_step("RESPONSE", "query", 99), operation="A2A_CALL_QUERY_REQUESTED"))
        assert await store.append(_step("ACCEPTED", "accepted"))
        assert await store.append(_step("INPUT_REQUIRED", "waiting", 1))
        assert max(redis.batch_sizes) == 100
    finally:
        await redis.aclose()
