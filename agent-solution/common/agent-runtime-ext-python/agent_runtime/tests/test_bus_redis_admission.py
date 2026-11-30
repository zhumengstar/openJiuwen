# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,redefined-outer-name


"""FEAT-017 的 Redis 版准入存储判据：跨重启与多副本的创建幂等。

## 它关掉的是详设 §13 登记的那条缺口

进程内准入存储明确不承诺跨重启与多副本一致性——重启后记录丢失，重复投递会创建
出第二个 Task。**而那条登记的理由写错了**：详设 §13 与附录 A.6 三处都写着
「所需的原子语义（带条件更新、比较并写入、带租约认领）本版缓存端口不具备」，
实测端口有 `setnx`（`agent_runtime/ports/cache.py` 的该方法：「键不存在才写入，
实现必须以**单命令原子**完成」）——它正是「一次性领取」语义，而准入预留要的就是这个。

## 为什么 `setnx` 够用，不需要比较并写入

准入的核心判定是「这个幂等键**第一次**见到吗」。`setnx` 的返回值直接回答它：
写成功即首次（新建），写失败即已存在（复用或冲突，再读一次比摘要）。

比较并写入解决的是「读到值 A 之后写回 A′、期间不能有人插队」——那是状态**转换**
的问题。准入的状态转换（已预留 → 已受理）**不承重**：转换失败最坏是一条记录停在
已预留态，而幂等保护来自那条记录**存在**这件事，与它的状态无关。

## 判据不连真 Redis

用一个实现了 `RuntimeRedisClient` 端口的进程内替身。**它的 `setnx` 严格按端口语义**
（键不存在才写、单次调用原子），并发场景用它构造——真 Redis 的往返在
`test_real_store_contract.py` 那一层验，本文件验的是本件对端口语义的使用是否正确。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any, Dict

import pytest

from agent_runtime.adapters.outbound.bus.redis_admission import (
    RedisAdmissionStore,
    admission_key_of,
)
from agent_runtime.domain.bus.admission import (
    AdmissionKey,
    AdmissionOutcome,
    AdmissionState,
)
from agent_runtime.domain.bus.event_types import EventFamily
from agent_runtime.tests.doubles import ConformingCache

_TTL = 604800


class _Redis(ConformingCache):
    """`RuntimeRedisClient` 的替身：**复用共享的 `ConformingCache`**。

    **不自建一份**：各写一份会让口径漂移，且每份都可能宽松得不一样
    （门禁 `tools/harness_coverage_guard.py` 判的正是这个）。共享那份的
    `ops` 记全部九个方法的调用痕迹，比自建的两个列表更细。

    这里只加两个便于读的视图，语义全部来自基类。
    """

    @property
    def rows(self) -> Dict[str, bytes]:
        """基类的 `data` 换个名字——本文件的判据按「行」读它。"""
        return self.data

    @property
    def setnx_calls(self) -> list[str]:
        """走过 `setnx` 的键，按发生顺序。"""
        return [op.split(":", 1)[1] for op in self.ops if op.startswith("setnx:")]

    @property
    def set_calls(self) -> list[str]:
        """走过 `set` 的键。判「主记录不走非原子写」时读它。"""
        return [op.split(":", 1)[1] for op in self.ops if op.startswith("set:")]


def _store(redis=None, **over) -> tuple[RedisAdmissionStore, _Redis]:
    fake = redis or _Redis()
    return RedisAdmissionStore(fake, ttl_s=_TTL, **over), fake  # type: ignore[arg-type]


def _key(idem: str = "idem-1", tenant: str = "t-1") -> AdmissionKey:
    return AdmissionKey(tenant_id=tenant, idempotency_key=idem)


def _reserve(store, key, *, task_id="task-1", digest="d-1", family=EventFamily.INVOCATION):
    return asyncio.run(
        store.reserve(
            key, task_id=task_id, family=family,
            correlation_id="c-1", trace_id="tr-1", request_digest=digest,
        )
    )


class TestReserveIsAtomic:
    """预留走 `setnx`——「这个幂等键第一次见到吗」由单命令回答。"""

    def test_a_fresh_key_is_created(self) -> None:
        store, _ = _store()
        outcome, record = _reserve(store, _key())
        assert outcome is AdmissionOutcome.CREATED
        assert record.task_id == "task-1"
        assert record.state is AdmissionState.RESERVED

    def test_reserve_uses_setnx_not_read_then_write(self) -> None:
        """**用 `setnx` 而非「先读后判空再写」**。

        后者是三步、非原子：两个副本同时收到同一幂等键的首条事件时，
        两边都读到空、都判首次、都写入——各建一个 Task，而那正是
        `FEAT-017:54` 要防的事。这条判据钉住实现真的走了单命令那条路。
        """
        store, redis = _store()
        _reserve(store, _key())
        main_key = admission_key_of(_key())
        assert main_key in redis.setnx_calls, (
            "主记录没走 setnx——先读后写在并发下会建出两个 Task"
        )
        # **只断言主记录不走 `set`，不断言「全程零 set」**：反向索引在预留成功后
        # 也要写，而那一步用 `set` 是对的——主记录的 `setnx` 已经保证了
        # 「只有一个写者走到这里」。断言全程零 `set` 会锁死一个与原子性无关的实现细节。
        assert main_key not in redis.set_calls, "主记录用了非原子的 set"

    def test_a_same_digest_replay_is_a_reuse(self) -> None:
        store, _ = _store()
        _reserve(store, _key())
        outcome, record = _reserve(store, _key(), task_id="task-2")
        assert outcome is AdmissionOutcome.REUSED
        assert record.task_id == "task-1", "复用时换了任务标识"

    def test_a_different_digest_is_a_conflict(self) -> None:
        store, _ = _store()
        _reserve(store, _key())
        outcome, _ = _reserve(store, _key(), task_id="task-2", digest="d-2")
        assert outcome is AdmissionOutcome.CONFLICT

    def test_two_concurrent_reserves_only_one_creates(self) -> None:
        """**并发预留只有一个新建**——这是本件存在的全部理由。

        进程内存储在多副本下做不到这一点：两个副本各有一张表，各判各的首次。
        """
        store, _ = _store()

        async def _both():
            return await asyncio.gather(
                store.reserve(_key(), task_id="task-a", family=EventFamily.INVOCATION,
                              correlation_id="c", trace_id="tr", request_digest="d"),
                store.reserve(_key(), task_id="task-b", family=EventFamily.INVOCATION,
                              correlation_id="c", trace_id="tr", request_digest="d"),
            )

        (o1, r1), (o2, r2) = asyncio.run(_both())
        outcomes = {o1, o2}
        assert outcomes == {AdmissionOutcome.CREATED, AdmissionOutcome.REUSED}, (
            f"并发预留的结果不是「一新建一复用」：{outcomes}"
        )
        assert r1.task_id == r2.task_id, "两边拿到了不同的任务标识"


class TestSurvivesRestart:
    """跨重启：**换一个存储实例，记录还在**——这正是进程内那版做不到的。"""

    def test_a_new_store_instance_sees_the_record(self) -> None:
        redis = _Redis()
        first, _ = _store(redis)
        _reserve(first, _key())

        # 进程重启 = 新的存储实例，同一个 Redis
        second, _ = _store(redis)
        outcome, record = _reserve(second, _key(), task_id="task-2")
        assert outcome is AdmissionOutcome.REUSED, (
            "重启后重复投递又建了一个 Task——跨重启幂等没成立"
        )
        assert record.task_id == "task-1"

    def test_admit_survives_restart_too(self) -> None:
        redis = _Redis()
        first, _ = _store(redis)
        _reserve(first, _key())
        asyncio.run(first.admit(_key(), task_id="task-entry"))

        second, _ = _store(redis)
        record = asyncio.run(second.get(_key()))
        assert record is not None
        assert record.state is AdmissionState.ADMITTED
        assert record.task_id == "task-entry", "受理时校正的标识没落盘"


class TestTenantIsolation:
    """租户隔离（`FEAT-017:56`）：键面上就分开，不靠读出来再比。"""

    def test_the_key_carries_the_tenant(self) -> None:
        assert "t-1" in admission_key_of(_key(tenant="t-1"))
        assert admission_key_of(_key(tenant="t-1")) != admission_key_of(_key(tenant="t-2"))

    def test_two_tenants_do_not_share_a_record(self) -> None:
        store, _ = _store()
        _reserve(store, _key(tenant="t-1"), task_id="task-1")
        outcome, record = _reserve(store, _key(tenant="t-2"), task_id="task-2")
        assert outcome is AdmissionOutcome.CREATED, "跨租户复用了同一条准入记录"
        assert record.task_id == "task-2"


class TestKeyspaceIsolation:
    """键面与存量完全隔离——根设计的 keyspace 隔离要求。"""

    def test_the_key_is_namespaced(self) -> None:
        """键带本特性的前缀，不与任何存量键面碰撞。"""
        key = admission_key_of(_key())
        assert key.startswith("runtime:bus:admission:"), f"键面没有命名空间：{key}"

    def test_the_stored_value_is_json(self) -> None:
        """值是 JSON，可读可诊断——排查时不必反序列化二进制。"""
        store, redis = _store()
        _reserve(store, _key())
        raw = redis.rows[admission_key_of(_key())]
        parsed = json.loads(raw)
        assert parsed["taskId"] == "task-1"
        assert parsed["family"] == EventFamily.INVOCATION.value


class TestDegradedReads:
    """存储故障与损坏值的处置。"""

    def test_a_corrupt_value_is_a_failure_not_a_silent_new_record(self) -> None:
        """值损坏时**抛出**，不当成「键不存在」。

        当成不存在会让重复投递建出第二个 Task，而那是幂等要防的事——
        「读失败不退化为键不存在」是本仓的既定红线
        （`agent_runtime/adapters/outbound/cache_redis/resilient.py` 的说明）。
        """
        redis = _Redis()
        store, _ = _store(redis)
        _reserve(store, _key())
        redis.rows[admission_key_of(_key())] = b"{ not json"

        with pytest.raises(ValueError, match="准入记录"):
            _reserve(store, _key(), digest="d-1")

    def test_a_store_failure_propagates(self) -> None:
        """存储不可用时上抛——由用例层判成「暂时处理不了、不确认」。

        吞掉它会让那条事件被确认掉，而 Task 根本没建。
        """
        class _Broken(_Redis):
            async def setnx(self, key, value, *, ttl_s):
                raise RuntimeError("Redis 不可达")

        store, _ = _store(_Broken())
        with pytest.raises(RuntimeError, match="Redis"):
            _reserve(store, _key())


class TestTtl:
    """存活期。"""

    def test_the_ttl_is_required_and_positive(self) -> None:
        with pytest.raises(ValueError, match="存活期"):
            RedisAdmissionStore(_Redis(), ttl_s=0)  # type: ignore[arg-type]

    def test_the_ttl_is_passed_to_the_client(self) -> None:
        """存活期真的传给了端口——不传即写出永不过期的键。"""
        seen: list[int] = []

        class _Recording(_Redis):
            async def setnx(self, key, value, *, ttl_s):
                seen.append(ttl_s)
                return await super().setnx(key, value, ttl_s=ttl_s)

        store, _ = _store(_Recording())
        _reserve(store, _key())
        # 两次：主记录与反向索引都走 `setnx`（索引只占空位，见 `TestTaskIndexFollowsAdmission`）。
        assert seen == [_TTL, _TTL]


class TestRedisProjectionStore:
    """投影发布幂等的 Redis 实现——关掉 §13 登记的第二条缺口。

    ## 落记录与 `setnx` 同构

    端口的 `append` 语义是「同一条只落一次，重复返回 `False`」；`setnx` 是「键不存在才写入，返回是否写入
    成功」。已发布另记一个键，发布成功之后才写（待修清单 N100，上游 `BusResponseRelay.attempt`）。

    ## 为什么它值得单独一版

    进程内那版重启即丢：重启后同一条投影会被重复发布，而调用方按事件标识去重时
    要么各自实现一遍，要么就收到两条同样的事件。权威 `FEAT-017:55` 是 MUST——
    「runtime 重复消费同一事件时**不得重复产生可见副作用**」，它同样不限定
    「同一进程内」。
    """

    @staticmethod
    def _store(redis=None, **over):
        from agent_runtime.adapters.outbound.bus.redis_admission import (
            RedisProjectionStore,
        )

        fake = redis or _Redis()
        return RedisProjectionStore(fake, ttl_s=_TTL, **over), fake  # type: ignore[arg-type]

    def test_the_first_append_is_fresh_and_a_second_is_not(self) -> None:
        store, _ = self._store()
        assert asyncio.run(store.append(_projection())) is True
        assert asyncio.run(store.append(_projection())) is False

    def test_it_uses_setnx_not_read_then_write(self) -> None:
        """**落记录走 `setnx`**：先读后写在两个副本并发落同一条投影时，两边都判首次、都去发布。"""
        from agent_runtime.adapters.outbound.bus.redis_admission import projection_key_of

        store, redis = self._store()
        asyncio.run(store.append(_projection()))
        record_key = projection_key_of("t-1", "evt-1")
        assert record_key in redis.setnx_calls, "落投影记录没走 setnx"
        assert record_key not in redis.set_calls, "落记录用了非原子的 set"

    def test_it_survives_a_restart(self) -> None:
        """换一个存储实例、同一个 Redis —— 已发布的仍算已发布，未发布的仍在待重发里。"""
        redis = _Redis()
        first, _ = self._store(redis)
        asyncio.run(first.append(_projection(event_id="evt-1")))
        asyncio.run(first.mark_published("t-1", "evt-1"))
        asyncio.run(first.append(_projection(event_id="evt-2")))
        second, _ = self._store(redis)
        assert asyncio.run(second.is_published("t-1", "evt-1")) is True, "重启后已发布的又算没发"
        assert [p.event_id for p in asyncio.run(second.pending("t-1", 10))] == ["evt-2"]

    def test_the_pending_projection_round_trips(self) -> None:
        """待重发的投影从记录里原样读回（修复扫描据它重发）。"""
        store, _ = self._store()
        original = _projection(event_id="evt-9", payload={"a2aResponse": {"id": 1}})
        asyncio.run(store.append(original))
        assert asyncio.run(store.pending("t-1", 10)) == [original]

    def test_two_tenants_do_not_share(self) -> None:
        """同事件标识、不同租户 → 两条独立记录（`FEAT-017:56`）；待重发只列本租户的。"""
        store, _ = self._store()
        assert asyncio.run(store.append(_projection("t-1"))) is True
        assert asyncio.run(store.append(_projection("t-2"))) is True
        assert [p.tenant_id for p in asyncio.run(store.pending("t-1", 10))] == ["t-1"]

    def test_two_concurrent_appends_only_one_is_fresh(self) -> None:
        """并发落同一条只有一个判首次——于是只有一方去发布。"""
        store, _ = self._store()

        async def _both():
            return await asyncio.gather(store.append(_projection()), store.append(_projection()))

        assert sorted(asyncio.run(_both())) == [False, True]

    def test_a_legacy_mark_counts_as_published(self) -> None:
        """此前的占位值 `1`（写入即算已发布）按已发布处理，不进待重发。"""
        from agent_runtime.adapters.outbound.bus.redis_admission import projection_key_of

        store, redis = self._store()
        redis.data[projection_key_of("t-1", "evt-old")] = b"1"
        assert asyncio.run(store.is_published("t-1", "evt-old")) is True
        assert asyncio.run(store.pending("t-1", 10)) == []

    def test_the_key_is_namespaced_apart_from_admission(self) -> None:
        """**与准入记录分开的键面**：两者的生命周期不同，混在一个前缀下
        会让「这个 Task 受理过吗」与「这条投影发过吗」在排查时分不开。
        """
        from agent_runtime.adapters.outbound.bus.redis_admission import projection_key_of

        proj = projection_key_of("t-1", "evt-1")
        assert proj.startswith("runtime:bus:projection:"), f"键面没有命名空间：{proj}"
        assert not proj.startswith(admission_key_of(_key()).rsplit(":", 2)[0] + ":")

    def test_the_ttl_must_be_positive(self) -> None:
        from agent_runtime.adapters.outbound.bus.redis_admission import (
            RedisProjectionStore,
        )

        with pytest.raises(ValueError, match="存活期"):
            RedisProjectionStore(_Redis(), ttl_s=0)  # type: ignore[arg-type]


def _projection(
    tenant: str = "t-1", event_id: str = "evt-1", payload: Any = None, *, task_id: str = "task-1",
    correlation_id: str = "c",
) -> Any:
    from agent_runtime.domain.bus.event_types import ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    return BusProjection(
        kind=ProjectionKind.ACCEPTED, family=EventFamily.INVOCATION, tenant_id=tenant, event_id=event_id,
        causation_message_id="m", correlation_id=correlation_id, trace_id="tr", occurred_at=1.0, task_id=task_id,
        inline_payload=payload,
    )


# ── 反向索引：预留时只占空位，受理成功才改指 ─────────────────────────


def _redis_store():
    return _store()[0]


def _memory_store():
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryAdmissionStore

    return InMemoryAdmissionStore()


#: 两版准入存储都要守同一条语义。**Redis 版是必跑的那一版**：
#: 缺陷只在它上面显形，进程内那版的线性扫描碰巧返回了最早的一条。
_STORES = [
    pytest.param(_redis_store, id="redis"),
    pytest.param(_memory_store, id="memory"),
]

_TASK = "task-T"
_K1 = _key("idem-K1")
_K2 = _key("idem-K2")


async def _create_then_continue(store, *, admit_continuation: bool):
    """原调用方以 K1 建出 Task T 并受理；另一调用方以 K2 续接同一个 T。

    续接在预留之后**是否受理**由参数定：不受理即「续接在预留后失败」——
    `bus_consume` 的桥接异常分支让记录停在已预留态、不调 `admit`。
    """
    await store.reserve(
        _K1, task_id=_TASK, family=EventFamily.A2A_CALL,
        correlation_id="corr-K1", trace_id="tr-K1", request_digest="d-K1",
    )
    await store.admit(_K1, task_id=_TASK)
    outcome, _ = await store.reserve(
        _K2, task_id=_TASK, family=EventFamily.INVOCATION,
        correlation_id="corr-K2", trace_id="tr-K2", request_digest="d-K2",
    )
    assert outcome is AdmissionOutcome.CREATED, "续接带新幂等键，主记录应是新建"
    if admit_continuation:
        await store.admit(_K2, task_id=_TASK)


def _memory_losing_index():
    """进程内版：容量 2，丢索引的办法是逐出持有它的记录（让 K2 最久未用，再新建一条）。"""
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryAdmissionStore

    store = InMemoryAdmissionStore(capacity=2)

    async def drop(task_id: str) -> None:
        del task_id  # 持有 T 索引的是 K2，逐出它即可
        await store.get(_K1)
        await store.reserve(
            _key("idem-K3"), task_id="task-other", family=EventFamily.A2A_CALL,
            correlation_id="corr-K3", trace_id="", request_digest="d-K3",
        )
        assert await store.get(_K2) is None, "前提不成立：K2 没被逐出"

    return store, drop


def _redis_losing_index():
    """Redis 版：删掉索引键，等同它先于主记录过期。"""
    from agent_runtime.adapters.outbound.bus.redis_admission import task_index_key_of

    store, redis = _store()

    async def drop(task_id: str) -> None:
        del redis.data[task_index_key_of("t-1", task_id)]

    return store, drop


class TestTaskIndexFollowsAdmission:
    """「任务标识 → 幂等键」反向索引只在受理成功时改指。

    期望值取自上游 `InMemoryBusTaskAdmissionStore`（agent-solution `common`，
    `agent-service-bus-consumer` 的 `store` 包）：`reserve` 对 `taskAdmissions`
    用 `putIfAbsent`，`markAdmitted` 用 `put`。续接以被续接 Task 的标识预留
    （`bus_consume` 的 `_consume_creating`），于是同一个 T 上会先后出现两条准入记录。
    """

    @pytest.mark.parametrize("make", _STORES)
    def test_failed_continuation_keeps_the_index_on_the_original_caller(self, make) -> None:
        """续接在预留后失败 → T 仍指向 K1，族与 correlation 取 K1 那条。"""
        store = make()
        asyncio.run(_create_then_continue(store, admit_continuation=False))
        record = asyncio.run(store.find_by_task_id("t-1", _TASK))
        assert record is not None
        assert (record.key.idempotency_key, record.family, record.correlation_id) == (
            "idem-K1", EventFamily.A2A_CALL, "corr-K1",
        ), f"失败的续接改写了任务索引：{record}"

    @pytest.mark.parametrize("make", _STORES)
    def test_admitted_continuation_moves_the_index(self, make) -> None:
        """续接受理成功 → T 改指 K2（上游 `markAdmitted` 的 `put`）。"""
        store = make()
        asyncio.run(_create_then_continue(store, admit_continuation=True))
        record = asyncio.run(store.find_by_task_id("t-1", _TASK))
        assert record is not None
        assert (record.key.idempotency_key, record.state) == (
            "idem-K2", AdmissionState.ADMITTED,
        ), f"续接受理后索引没有改指：{record}"

    @pytest.mark.parametrize("make", _STORES)
    def test_reading_the_original_record_does_not_flip_the_index(self, make) -> None:
        """控制类事件按自己的键读准入记录（`bus_consume` 恢复投影族那一处）——
        读不得改变索引指向哪一条。
        """
        store = make()
        asyncio.run(_create_then_continue(store, admit_continuation=False))
        asyncio.run(store.get(_K1))
        record = asyncio.run(store.find_by_task_id("t-1", _TASK))
        assert record is not None and record.key.idempotency_key == "idem-K1", (
            f"读一次原记录后索引指向变了：{record}"
        )

    @pytest.mark.parametrize(
        ("losing", "make"),
        [
            pytest.param(_redis_losing_index, _redis_store, id="redis"),
            pytest.param(_memory_losing_index, _memory_store, id="memory"),
        ],
    )
    def test_a_reused_reservation_restores_a_lost_index_without_moving_a_live_one(self, losing, make) -> None:
        """指向 T 的索引项丢了（进程内随持有它的记录被逐出、Redis 过期）→ 原调用方以同一幂等键重投，
        复用分支补回 T → K1；索引仍在时复用不改它（待修清单 N66）。

        期望值取自上游 `InMemoryBusTaskAdmissionStore.reserve`：`computeIfAbsent` 返回已有记录后，对它一律
        `taskAdmissions.putIfAbsent(key(tenant, admission.taskId()), admission)`。
        **怎样才会失败**：此前复用分支直接返回，索引丢了就一直丢，此后 T 的状态投影不再发。
        """
        store, drop = losing()

        async def go():
            await _create_then_continue(store, admit_continuation=True)
            await drop(_TASK)
            lost = await store.find_by_task_id("t-1", _TASK)
            outcome, _ = await store.reserve(
                _K1, task_id=_TASK, family=EventFamily.A2A_CALL,
                correlation_id="corr-K1", trace_id="tr-K1", request_digest="d-K1",
            )
            restored = await store.find_by_task_id("t-1", _TASK)
            return lost, outcome, restored

        lost, outcome, restored = asyncio.run(go())
        assert lost is None, "前提不成立：索引没丢"
        assert outcome is AdmissionOutcome.REUSED
        assert restored is not None and restored.key.idempotency_key == "idem-K1", restored

        other = make()

        async def keep():
            await _create_then_continue(other, admit_continuation=True)
            await other.reserve(
                _K1, task_id=_TASK, family=EventFamily.A2A_CALL,
                correlation_id="corr-K1", trace_id="tr-K1", request_digest="d-K1",
            )
            return await other.find_by_task_id("t-1", _TASK)

        live = asyncio.run(keep())
        assert live is not None and live.key.idempotency_key == "idem-K2", f"复用改掉了仍在的索引：{live}"

    @pytest.mark.parametrize("make", _STORES)
    def test_a_corrected_continuation_keeps_the_original_callers_index(self, make) -> None:
        """续接以 T 预留、受理时标准入口把标识校正成别的 → T 的索引仍指向原调用方 K1（待修清单 N68）。

        期望值取自上游 `InMemoryBusTaskAdmissionStore.markAdmitted`：只 `put(key(tenant, 新标识), admitted)`，
        从不删别的索引项。**怎样才会失败**：进程内版回收占位索引时若不核「索引仍指向本键」，就把 T → K1 删了，
        此后 T 的状态投影不再发（2026-09-25 小范围检视：去掉那道守卫全部判据仍绿）。
        """
        store = make()
        asyncio.run(_create_then_continue(store, admit_continuation=False))
        asyncio.run(store.admit(_K2, task_id="task-corrected"))

        original = asyncio.run(store.find_by_task_id("t-1", _TASK))
        corrected = asyncio.run(store.find_by_task_id("t-1", "task-corrected"))
        assert original is not None and original.key.idempotency_key == "idem-K1", original
        assert corrected is not None and corrected.key.idempotency_key == "idem-K2", corrected

    def test_a_corrected_placeholder_leaves_no_index_behind_in_memory(self) -> None:
        """进程内版：预留时的占位标识在受理时被校正成真标识后，按占位标识查不到记录，
        且连建远超容量的 Task 后索引不超出主表（2026-09-25 覆盖检视：占位项永不回收，
        容量 64、200 次新建后索引 264 条）。
        """
        from agent_runtime.adapters.outbound.bus.memory_store import InMemoryAdmissionStore

        store = InMemoryAdmissionStore(capacity=4)

        async def go() -> None:
            for i in range(20):
                key = _key(f"idem-{i}")
                await store.reserve(
                    key, task_id=f"bus-{i}", family=EventFamily.A2A_CALL,
                    correlation_id=f"c-{i}", trace_id="", request_digest=f"d-{i}",
                )
                await store.admit(key, task_id=f"real-{i}")

        asyncio.run(go())
        assert asyncio.run(store.find_by_task_id("t-1", "bus-19")) is None, "占位标识的索引项没删"
        found = asyncio.run(store.find_by_task_id("t-1", "real-19"))
        assert found is not None and found.key.idempotency_key == "idem-19"
        live = []
        for i in range(20):
            by_real = asyncio.run(store.find_by_task_id("t-1", f"real-{i}"))
            by_placeholder = asyncio.run(store.find_by_task_id("t-1", f"bus-{i}"))
            if by_real is not None or by_placeholder is not None:
                live.append(i)
        assert len(live) <= 4, f"索引里还留着已逐出记录的项：{live}"

    def test_evicting_a_continuation_keeps_the_index_on_the_original_caller_in_memory(self) -> None:
        """进程内版：失败的续接记录被逐出时，不得删掉仍指向原调用方的索引项。"""
        from agent_runtime.adapters.outbound.bus.memory_store import InMemoryAdmissionStore

        store = InMemoryAdmissionStore(capacity=2)

        async def go() -> None:
            await _create_then_continue(store, admit_continuation=False)
            await store.get(_K1)  # 让 K2 成为最久未用的那条
            await store.reserve(
                _key("idem-K3"), task_id="task-other", family=EventFamily.A2A_CALL,
                correlation_id="corr-K3", trace_id="", request_digest="d-K3",
            )

        asyncio.run(go())
        record = asyncio.run(store.find_by_task_id("t-1", _TASK))
        assert record is not None and record.key.idempotency_key == "idem-K1", (
            f"逐出失败的续接时误删了原调用方的索引：{record}"
        )

    def test_terminal_projection_goes_to_the_original_caller_on_redis(self) -> None:
        """端到端到投影器：Redis 版上续接失败后，T 的终态投影仍发给 K1 的调用方。"""
        from a2a.types.a2a_pb2 import TASK_STATE_COMPLETED

        from agent_runtime.adapters.outbound.bus.redis_admission import RedisProjectionStore
        from agent_runtime.adapters.outbound.bus.task_projector import TaskStateProjector

        redis = _Redis()
        admission = RedisAdmissionStore(redis, ttl_s=_TTL)  # type: ignore[arg-type]
        sent: list = []

        class _Publisher:
            async def publish(self, projection) -> None:
                sent.append(projection)

        class _Status:
            state = TASK_STATE_COMPLETED
            timestamp = 2000.0
            message = None

        class _Task:
            id = _TASK
            status = _Status()
            metadata: dict = {}

        projections = RedisProjectionStore(redis, ttl_s=_TTL)  # type: ignore[arg-type]
        projector = TaskStateProjector(
            admission=admission, publisher=_Publisher(), projections=projections,
            now=lambda: 1_800_000_000.0,
        )
        asyncio.run(_create_then_continue(admission, admit_continuation=False))
        # K1 受理时用例层已落过接受投影；投影次序要求终态之前先有接受（待修清单 N102，上游 `enforceOrder`）
        asyncio.run(projections.append(_projection(event_id="acc-K1", task_id=_TASK, correlation_id="corr-K1")))
        projector.remember_tenant(_TASK, "t-1")
        asyncio.run(projector.observe(_Task()))

        assert [(p.family, p.correlation_id) for p in sent] == [
            (EventFamily.A2A_CALL, "corr-K1"),
        ], f"终态投影没发给原调用方：{[(p.family, p.correlation_id) for p in sent]}"


# ── 待修清单 N102：投影次序约束，两版记录存储同一判法 ─────────────────────────


def _memory_projections() -> Any:
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore

    return InMemoryProjectionStore(capacity=64)


def _redis_projections() -> Any:
    from agent_runtime.adapters.outbound.bus.redis_admission import RedisProjectionStore

    return RedisProjectionStore(_Redis(), ttl_s=_TTL)  # type: ignore[arg-type]


def _step(kind: str, event_id: str, *, revision: int = 0, correlation: str = "c", operation: str = "") -> Any:
    from agent_runtime.domain.bus.event_types import ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    return BusProjection(
        kind=ProjectionKind(kind), family=EventFamily.INVOCATION, tenant_id="t-1", event_id=event_id,
        causation_message_id="m", correlation_id=correlation, trace_id="tr", occurred_at=1.0, task_id="task-1",
        stream_ref="ref" if kind == "STREAM_READY" else "", revision=revision, operation=operation,
    )


_ORDER_CASES = [
    pytest.param([("ACCEPTED", 0), ("INPUT_REQUIRED", 5), ("TERMINAL", 6)], None, id="normal-order"),
    pytest.param([("TERMINAL", 6)], "requires ACCEPTED", id="terminal-before-accepted"),
    pytest.param([("INPUT_REQUIRED", 5)], "requires ACCEPTED", id="input-required-before-accepted"),
    pytest.param([("ACCEPTED", 0), ("TERMINAL", 6), ("STREAM_READY", 0)], "after TERMINAL", id="stream-after-terminal"),
    pytest.param([("ACCEPTED", 0), ("TERMINAL", 6), ("ACCEPTED", 0)], "after TERMINAL", id="accepted-after-terminal"),
    pytest.param([("ACCEPTED", 0), ("TERMINAL", 6), ("RESPONSE", 0)], "after TERMINAL", id="response-after-terminal"),
    pytest.param([("ACCEPTED", 0), ("TERMINAL", 6), ("INPUT_REQUIRED", 7)], "after TERMINAL",
                 id="input-required-after-terminal"),
    pytest.param([("ACCEPTED", 0), ("TERMINAL", 6), ("TERMINAL", 7)], None, id="terminal-after-terminal"),
    pytest.param([("ACCEPTED", 0), ("INPUT_REQUIRED", 5), ("INPUT_REQUIRED", 5)], "must increase",
                 id="revision-not-increasing"),
    pytest.param([("ACCEPTED", 0), ("INPUT_REQUIRED", 5), ("TERMINAL", 4)], "must increase", id="revision-going-back"),
]


@pytest.mark.parametrize("make_store", [_memory_projections, _redis_projections], ids=["memory", "redis"])
@pytest.mark.parametrize(("steps", "violation"), _ORDER_CASES)
def test_the_projection_order_is_enforced_like_upstream(make_store, steps, violation) -> None:
    """投影按「租户 + 任务 + correlation」守次序（待修清单 N102），逐条照上游 `InMemoryBusResponseProjectionStore`
    的 `enforceOrder`：终态之后只许终态；等待输入与终态须先有接受；修订号为正时须严格递增。违规的那条不落记录。

    期望值取自上游源码逐条（三句 `IllegalStateException` 原文），不取自被测代码。
    用户 2026-09-26 裁定严格对齐 Java，保留终态后复用补发被拒的已知问题。
    """
    from agent_runtime.domain.bus.projection import ProjectionOrderViolation

    store = make_store()
    for i, (kind, revision) in enumerate(steps[:-1]):
        assert asyncio.run(store.append(_step(kind, f"e{i}", revision=revision))) is True
    last_kind, last_revision = steps[-1]
    last = _step(last_kind, "last", revision=last_revision)
    if violation is None:
        assert asyncio.run(store.append(last)) is True
        return
    with pytest.raises(ProjectionOrderViolation, match=violation):
        asyncio.run(store.append(last))
    assert "last" not in [p.event_id for p in asyncio.run(store.pending("t-1", 64))], "违规的投影落了记录"


@pytest.mark.parametrize("make_store", [_memory_projections, _redis_projections], ids=["memory", "redis"])
def test_query_answers_and_other_correlations_are_outside_the_order(make_store) -> None:
    """查询答复（`operation` 是两类查询事件）不受次序约束，另一个 correlation 自成一条次序（上游 `isTaskQueryResponse`
    只豁免两类查询，次序键含 correlation）；创建类的响应与流准备仍受约束。
    """
    from agent_runtime.domain.bus.projection import ProjectionOrderViolation

    store = make_store()
    asyncio.run(store.append(_step("ACCEPTED", "a")))
    asyncio.run(store.append(_step("TERMINAL", "t", revision=6)))
    assert asyncio.run(store.append(_step("RESPONSE", "q1", operation="CLIENT_INVOCATION_QUERY_REQUESTED"))) is True
    assert asyncio.run(store.append(_step("RESPONSE", "q2", operation="A2A_CALL_QUERY_REQUESTED"))) is True
    assert asyncio.run(store.append(_step("ACCEPTED", "other", correlation="c-2"))) is True
    with pytest.raises(ProjectionOrderViolation, match="after TERMINAL"):
        asyncio.run(store.append(_step("RESPONSE", "r", operation="CLIENT_INVOCATION_REQUESTED")))
    with pytest.raises(ProjectionOrderViolation):
        asyncio.run(store.append(_step("STREAM_READY", "s")))


# ── 待修清单 N109：准入记录带创建请求的请求标识 ─────────────────────────


@pytest.mark.parametrize("request_id", ["r-1", 7, 2.5, None], ids=["text", "integer", "decimal", "absent"])
@pytest.mark.parametrize("make_store", [_redis_store, _memory_store], ids=["redis", "memory"])
def test_the_request_id_survives_the_admission_record(make_store, request_id) -> None:
    """预留时记下的请求标识原样读回（上游 `Admission.requestId`；状态投影帧据它回填 `id`）。"""
    store = make_store()
    asyncio.run(store.reserve(
        _key(), task_id="task-1", family=EventFamily.INVOCATION, correlation_id="c-1", trace_id="tr-1",
        request_digest="d-1", request_id=request_id,
    ))
    record = asyncio.run(store.get(_key()))
    assert record is not None and record.request_id == request_id
    assert type(record.request_id) is type(request_id)


def test_a_record_written_before_request_ids_reads_back_without_one() -> None:
    """升级前落下的记录没有这一项，读回为 `None`，不报错。"""
    store, redis = _store()
    _reserve(store, _key())
    raw = json.loads(redis.data[admission_key_of(_key())])
    raw.pop("requestId", None)
    redis.data[admission_key_of(_key())] = json.dumps(raw).encode("utf-8")
    record = asyncio.run(store.get(_key()))
    assert record is not None and record.request_id is None
