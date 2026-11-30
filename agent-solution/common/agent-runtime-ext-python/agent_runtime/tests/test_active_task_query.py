# coding: utf-8

"""Feat-DFX-002b 活跃任务查询：活跃任务查询判据。

`ConformingCache` 严格按 `RuntimeRedisClient` 端口语义实现，与 `test_task_admission.py`
同一套替身策略——验的是本件对端口语义的使用是否正确，不连真 Redis。

本文件只覆盖 `RedisTaskQuotaTracker` 的单元行为与 `build_active_task_router` 的路由行为；
端到端的"登记与释放随请求生命周期对齐"判据在 `test_rest_router_admission.py` /
`test_a2a_admission.py` 里（那两处已经装好了真实入口，不必在这里重新搭一遍）。
"""
from __future__ import annotations

import asyncio
import json

from agent_runtime.adapters.outbound.concurrency.task_admission import DEFAULT_SLOT_TTL_S
from agent_runtime.adapters.outbound.concurrency.task_quota import RedisTaskQuotaTracker
from agent_runtime.application.task_admission import active_task_key
from agent_runtime.ports.task_admission import (
    ActiveTaskQuery,
    ActiveTaskTracker,
)
from agent_runtime.tests.doubles import ConformingCache


def test_redis_tracker_satisfies_both_read_and_write_protocols():
    """`RedisTaskQuotaTracker` 必须同时满足只读端口（`ActiveTaskQuery`，喂给
    `build_active_task_router`）与读写端口（`ActiveTaskTracker`，喂给准入闸
    接入点）——两处消费方标注的协议不同，实现必须真的两个都满足，不能只满足
    调用方恰好没被判据捕捉到的那一个。
    """
    tracker = RedisTaskQuotaTracker(ConformingCache(), max_concurrent_tasks=1)
    assert isinstance(tracker, ActiveTaskQuery)
    assert isinstance(tracker, ActiveTaskTracker)


# ── RedisTaskQuotaTracker：登记/释放/快照 ──────────────────────────────────


def test_on_task_working_then_snapshot_round_trip():
    """基本读写往返：登记一条，快照能读回全部四个字段。"""
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    async def _run():
        await tracker.on_task_working("corr-1", task_id="task-1", conversation_id="conv-1")
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.max_concurrent_tasks == 5
    assert snapshot.current_active_tasks == 1
    assert len(snapshot.tasks) == 1
    info = snapshot.tasks[0]
    assert info.task_id == "task-1"
    assert info.conversation_id == "conv-1"
    assert info.status == "RUNNING"
    assert info.started_at  # 非空 ISO 8601 字符串
    assert info.to_dict() == {
        "taskId": "task-1",
        "conversationId": "conv-1",
        "status": "RUNNING",
        "startedAt": info.started_at,
    }


def test_on_task_working_accepts_explicit_status():
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    async def _run():
        await tracker.on_task_working(
            "corr-1", task_id="task-1", conversation_id="conv-1", status="INPUT_REQUIRED",
        )
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.tasks[0].status == "INPUT_REQUIRED"


def test_on_task_working_overwrites_existing_registration_for_same_correlation_id():
    """同一个 correlation_id 二次登记是"覆盖"，不是"追加"——总数仍是 1。"""
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    async def _run():
        await tracker.on_task_working(
            "corr-1", task_id="task-1", conversation_id="conv-1", status="WORKING",
        )
        await tracker.on_task_working(
            "corr-1", task_id="task-1", conversation_id="conv-1", status="INPUT_REQUIRED",
        )
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.current_active_tasks == 1
    assert snapshot.tasks[0].status == "INPUT_REQUIRED"


def test_on_task_released_removes_entry():
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    async def _run():
        await tracker.on_task_working("corr-1", task_id="task-1", conversation_id="conv-1")
        await tracker.on_task_released("corr-1")
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.current_active_tasks == 0
    assert snapshot.tasks == []


def test_on_task_released_is_idempotent():
    """重复释放同一个从未登记过（或已释放过）的 correlation_id 不抛异常——
    多条收尾路径都可能触发释放，不该要求调用方自己去重。
    """
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    async def _run():
        await tracker.on_task_released("corr-never-registered")
        await tracker.on_task_released("corr-never-registered")

    asyncio.run(_run())  # 不抛即通过


def test_snapshot_skips_corrupted_entries():
    """损坏/不可解析的条目直接跳过，不拖垮整个查询：一条非 JSON 字节、
    一条形状不对（缺必填字段）的 JSON，混着一条正常登记。
    """
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    async def _run():
        await tracker.on_task_working("corr-good", task_id="task-good", conversation_id="conv-good")
        await redis.set(active_task_key("corr-bad-json"), b"not json at all", ttl_s=60)
        await redis.set(
            active_task_key("corr-bad-shape"),
            json.dumps({"onlyFoo": "bar"}).encode("utf-8"),
            ttl_s=60,
        )
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.current_active_tasks == 1
    assert [t.task_id for t in snapshot.tasks] == ["task-good"]


def test_max_concurrent_tasks_appears_unchanged_even_with_no_active_tasks():
    """`max_concurrent_tasks` 原样出现在 snapshot 结果里，与"当前有没有活跃任务"
    无关——这里只验空跟踪器时 -1 原样透传，**不代表**"-1 部署下确实会有登记"；
    那要看调用方是否真的调了 `on_task_working`，见下一条。
    """
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=-1)

    snapshot = asyncio.run(tracker.snapshot())
    assert snapshot.max_concurrent_tasks == -1
    assert snapshot.current_active_tasks == 0
    assert snapshot.tasks == []


def test_tracker_itself_registers_regardless_of_max_concurrent_tasks_value():
    """`RedisTaskQuotaTracker` 自身不因 `max_concurrent_tasks=-1` 而拒绝登记——
    `on_task_working` 对任何取值都一视同仁地写入。

    **这条判据只证明跟踪器本身没有这层歧视，不是"-1 部署下 currentActiveTasks
    确实反映实际数"这条权威契约的端到端证明**——接入层现已解耦（登记只取决于
    `active_task_query` 是否注入，与 `admission`/`acquired_slot` 是否存在无关），
    端到端判据见 `test_rest_router_admission.py` /
    `test_a2a_admission.py` 里 `admission=None` 的活跃任务登记生命周期用例。
    """
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=-1)

    async def _run():
        await tracker.on_task_working("corr-1", task_id="task-1", conversation_id="conv-1")
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.max_concurrent_tasks == -1
    assert snapshot.current_active_tasks == 1


def test_entry_ttl_defaults_to_slot_ttl():
    """登记条目默认复用准入槽位同一个 TTL 常量——同一个"最长正常任务执行时间"
    上界，不该各自维护一份可能漂移的数值。
    """
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5)

    asyncio.run(tracker.on_task_working("corr-1", task_id="task-1", conversation_id="conv-1"))
    assert redis.ttls[active_task_key("corr-1")] == DEFAULT_SLOT_TTL_S


def test_entry_ttl_override_is_honored():
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=5, entry_ttl_s=42)

    asyncio.run(tracker.on_task_working("corr-1", task_id="task-1", conversation_id="conv-1"))
    assert redis.ttls[active_task_key("corr-1")] == 42


# ---------------------------------------------------------------------------
# 活跃数的取数源（详设 §2.3，2026-09-06 新增）
# ---------------------------------------------------------------------------


def test_a_corrupted_entry_must_not_lower_the_reported_active_count():
    """**本组核心判据**：坏登记条目会被跳过（那个容错要保留），
    但它对应的准入槽位仍被真实占用——上报的活跃数**不得**因此变少。

    少报的方向恰是最危险的那一侧：运维读到"还有余量"，而实际已经占满。
    故活跃数取准入闸的权威计数（与 503 判定同一批数据），不是登记条数。
    """
    from agent_runtime.adapters.outbound.concurrency.task_admission import (
        RedisTaskAdmission,
    )

    redis = ConformingCache()
    admission = RedisTaskAdmission(redis, max_concurrent_tasks=2)
    tracker = RedisTaskQuotaTracker(
        redis, max_concurrent_tasks=2, admission=admission,
    )

    async def _run():
        # 两个任务各占一个真实槽位，两条登记都写进去
        token_a = await admission.try_acquire("conv-a")
        token_b = await admission.try_acquire("conv-b")
        assert token_a is not None and token_b is not None
        await tracker.on_task_working(token_a, task_id="task-a", conversation_id="conv-a")
        await tracker.on_task_working(token_b, task_id="task-b", conversation_id="conv-b")
        # 其中一条登记损坏（槽位没动，仍被占着）
        await redis.set(active_task_key(token_b), b"not json at all", ttl_s=60)
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert len(snapshot.tasks) == 1, "坏条目应当被跳过，列表里只剩一条"
    assert snapshot.current_active_tasks == 2, (
        f"上报活跃数 {snapshot.current_active_tasks}，真实占用 2——"
        "取数取到了登记条数而不是准入闸的权威计数，"
        "坏一条登记就少报一个，运维会误以为还有余量"
    )


def test_without_an_admission_gate_the_count_falls_back_to_the_registry():
    """未配准入闸（或配成不限制）时没有槽位可数，回落到登记条数——
    那是该形态下唯一可能的取数源，且不存在额度上限，不会误导容量判断。
    """
    redis = ConformingCache()
    tracker = RedisTaskQuotaTracker(redis, max_concurrent_tasks=-1, admission=None)

    async def _run():
        await tracker.on_task_working("corr-1", task_id="t1", conversation_id="c1")
        await tracker.on_task_working("corr-2", task_id="t2", conversation_id="c2")
        return await tracker.snapshot()

    snapshot = asyncio.run(_run())
    assert snapshot.current_active_tasks == 2
    assert snapshot.max_concurrent_tasks == -1
