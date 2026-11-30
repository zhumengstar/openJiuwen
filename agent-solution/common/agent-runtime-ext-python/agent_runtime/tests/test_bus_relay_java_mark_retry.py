# coding: utf-8
"""Java BusResponseRelay.attempt 与 BusProjectionRepairer.repair 的发布/标记失败语义。"""
from __future__ import annotations

import asyncio
import json

import pytest

from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore
from agent_runtime.application.bus_projection_relay import BusProjectionRepairer, BusResponseRelay
from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
from agent_runtime.domain.bus.projection import BusProjection
from agent_runtime.tests.test_bus_answers_after_terminal import _stores
from agent_runtime.tests.test_bus_mirror_recovery import _WirePublisher

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


class _MarkFault:
    def __init__(self, inner, failures):
        self.inner = inner
        self.failures = failures

    def __getattr__(self, name):
        return getattr(self.inner, name)

    async def mark_published(self, tenant_id, event_id):
        if self.failures:
            self.failures -= 1
            raise ConnectionError("mark unavailable")
        await self.inner.mark_published(tenant_id, event_id)


class _Backoff:
    """只替换时钟边界，每一步由判据放行，避免依赖短间隔定时调度。"""

    def __init__(self):
        self.steps = asyncio.Queue()

    async def __call__(self, delay):
        release = asyncio.Event()
        await self.steps.put((delay, release))
        await release.wait()

    async def next(self):
        return await asyncio.wait_for(self.steps.get(), timeout=1)


def _wired(stores, failures, max_attempts=3):
    inner = _stores(stores).get("projection_store") or InMemoryProjectionStore(capacity=64)
    store = _MarkFault(inner, failures)
    publisher = _WirePublisher()
    backoff = _Backoff()
    relay = BusResponseRelay(store=store, publisher=publisher, max_attempts=max_attempts,
                             initial_backoff_s=0.2, sleep=backoff)
    projection = BusProjection(
        kind=ProjectionKind.ACCEPTED, family=EventFamily.INVOCATION, tenant_id="t-1", event_id="event-1",
        causation_message_id="m-1", correlation_id="c-1", trace_id="tr-1", occurred_at=1.0, task_id="task-1",
        inline_payload={"idempotencyResult": "CREATED"},
    )
    return store, publisher, backoff, relay, projection


@pytest.mark.parametrize("stores", ["memory", "redis"])
async def test_mark_failure_retries_whole_publish_with_java_attempt_limit(stores):
    """Java 三次上限包含首发；标记持续失败时发三次同一事件，仍可供 repair。"""
    store, publisher, backoff, relay, projection = _wired(stores, failures=3)
    try:
        assert await relay.project(projection)
        for expected_delay in (0.2, 0.4):
            delay, release = await backoff.next()
            assert delay == expected_delay
            release.set()
        await asyncio.sleep(0)
        assert [p.event_id for p in publisher.sent] == ["event-1"] * 3
        assert len(set(publisher.wires)) == 1
        assert [p.event_id for p in await store.pending("t-1", 10)] == ["event-1"]
        assert backoff.steps.empty()
        repair = BusProjectionRepairer(store=store, relay=relay, tenants=lambda: ["t-1"])
        assert await repair.repair() == 1
        assert await store.is_published("t-1", "event-1")
        assert await repair.repair() == 0
        assert len(publisher.sent) == 4
    finally:
        await relay.aclose(drain_s=0)


@pytest.mark.parametrize("stores", ["memory", "redis"])
async def test_repair_may_republish_before_mark_retry_backoff_then_retry_skips(stores):
    """Java repair 不排除退避中的未标记记录；补发标记成功后原定重试不得再发。"""
    store, publisher, backoff, relay, projection = _wired(stores, failures=1)
    try:
        assert await relay.project(projection)
        delay, release = await backoff.next()
        assert delay == 0.2 and len(publisher.sent) == 1
        repair = BusProjectionRepairer(store=store, relay=relay, tenants=lambda: ["t-1"])
        assert await repair.repair() == 1
        assert [p.event_id for p in publisher.sent] == ["event-1", "event-1"]
        assert json.loads(publisher.wires[0]) == json.loads(publisher.wires[1])
        assert await store.is_published("t-1", "event-1")
        release.set()
        await relay.aclose()
        assert len(publisher.sent) == 2
        assert await repair.repair() == 0
    finally:
        await relay.aclose(drain_s=0)


@pytest.mark.parametrize("stores", ["memory", "redis"])
async def test_shutdown_drains_scheduled_mark_failure_retry_without_rescheduling(stores):
    """Java shutdown 后已排重试跑完，但这次标记仍失败也不能继续排重试。"""
    store, publisher, backoff, relay, projection = _wired(stores, failures=10)
    try:
        assert await relay.project(projection)
        _, release = await backoff.next()
        closing = asyncio.create_task(relay.aclose())
        await asyncio.sleep(0)
        release.set()
        await closing
        assert [p.event_id for p in publisher.sent] == ["event-1", "event-1"]
        assert backoff.steps.empty()
        assert [p.event_id for p in await store.pending("t-1", 10)] == ["event-1"]
    finally:
        await relay.aclose(drain_s=0)
