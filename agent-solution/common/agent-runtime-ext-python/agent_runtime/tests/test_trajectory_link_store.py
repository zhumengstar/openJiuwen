# coding: utf-8

"""DFX-001 批二：RedisTrajectoryStore 与 AsyncTrajectoryWriter 判据。

- key 空间与安全编码（客户端可控段 base64-url，glob 元字符不破坏前缀扫描）；
- 节点/边/索引的读写与 TTL 纪律（fakeredis 读回 TTL 断言）；
- seq 预占：单命令原子、并发有且仅有一个成功、latest 推进；
- 快照 append-only：占位可填、既有记录拒覆写；
- 回放：按 seq 排序、占位/过期缺洞不混进结果；
- 会话重置清理：节点/边/审计/索引全清；
- writer：入队刷写、背压丢弃计数、停机刷空、关闭拒收。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.trajectory.store import RedisTrajectoryStore, _enc
from agent_runtime.adapters.outbound.trajectory.writer import AsyncTrajectoryWriter

_TTL = 604800


def _make_client():
    """存储底下的运行时 Redis 客户端与它包着的 fakeredis。

    判据要绕过存储直接读写底层键、或给客户端套一层替身时用前者。
    """
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,
    )

    raw = fakeredis.aioredis.FakeRedis(decode_responses=False)
    return StandaloneRuntimeRedisClient(raw), raw


def _make_store():
    client, raw = _make_client()
    return RedisTrajectoryStore(client), raw


# ── key 空间与编码 ──
async def test_node_write_read_and_ttl() -> None:
    store, raw = _make_store()
    await store.put_run_node("task-1#1", {"kind": "local", "traceId": "t-1"}, ttl_s=_TTL)
    node = await store.get_run_node("task-1#1")
    assert node["kind"] == "local"
    assert node["traceId"] == "t-1"
    ttl = await raw.ttl(f"runtime:run:{_enc('task-1#1')}")
    assert ttl == _TTL


async def test_client_controlled_segments_are_safely_encoded() -> None:
    store, raw = _make_store()
    nasty = "conv/*?[x]"
    await store.put_run_node(f"{nasty}#1", {"kind": "local"}, ttl_s=_TTL)
    # 全部 key 里不得出现未编码的 glob 元字符段
    keys = [k.decode() async for k in raw.scan_iter("runtime:run:*")]
    assert keys
    assert all(nasty not in k for k in keys)
    node = await store.get_run_node(f"{nasty}#1")
    assert node["kind"] == "local"


async def test_edge_and_index_roundtrip() -> None:
    store, raw = _make_store()
    await store.put_run_edge("p#1", "c#1", {"toolCallId": "call-1"}, ttl_s=_TTL)
    await store.index_run("c#1", trace_id="t-1", parent_run_id="p#1",
                          conversation_id="conv-1", ttl_s=_TTL)
    nodes = await store.list_runs_by_trace("t-1")
    assert len(nodes) == 0  # 节点本体未写时索引自身不产结果
    await store.put_run_node("c#1", {"parentRunId": "p#1", "kind": "remote"}, ttl_s=_TTL)
    nodes = await store.list_runs_by_trace("t-1")
    assert len(nodes) == 1
    assert nodes[0]["runId"] == "c#1"
    assert nodes[0]["edge"]["toolCallId"] == "call-1"


# ── seq 预占 ──
async def test_claim_seq_atomic_and_latest_advances() -> None:
    client, _ = _make_client()
    store = RedisTrajectoryStore(client)
    assert await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL) == 1
    assert await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL) == 2
    assert await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL) == 3
    # latest 索引同步推进（存在性判定扫键名；hint 语义下值也应跟上）
    raw_latest = await client.get(
        f"runtime:audit-idx:{_enc('t1')}:{_enc('conv-1')}:latest"
    )
    assert raw_latest is not None and int(raw_latest.decode()) == 3


async def test_claim_seq_concurrent_exactly_one_wins_per_candidate() -> None:
    """真并发交错：屏障强制 5 个并发方**读到同一个过期 hint** 后才放行——
    共享起点必然撞车，SETNX 重试与扫描兜底必须兜出 5 个互不相同的序号
    （无交错屏障的版本是顺序执行，断言恰好为真、什么也守不住——复核三轮）。
    """
    client, _ = _make_client()

    class _BarrierClient:
        """hint 读取上架屏障：N 个并发方到齐后一起放行（共享同一 hint）。"""

        def __init__(self, inner, parties):
            self._inner = inner
            self._barrier = asyncio.Barrier(parties)

        async def get(self, key):
            # 读先、屏障后——屏障必须锁住"读取完成"这一刻，不是"进入读取"
            # 这一刻。屏障在读之前时，最先出屏障的一方不会在读→SETNX 之间
            # 让出事件循环，能一口气做完读 hint→抢槽→写 latest，其余各方
            # 下一轮调度才恢复、读到的已经是被推进过的 latest，不是同一个
            # 过期值——测试因此对"latest 读改写竞态"这类回归没有区分力
            # （复核四轮修正）。读先、会合后，5 方才真正共享同一个 hint。
            if key.startswith("runtime:audit-idx:"):
                value = await self._inner.get(key)
                await self._barrier.wait()
                return value
            return await self._inner.get(key)

        def __getattr__(self, name):
            return getattr(self._inner, name)


    raced = RedisTrajectoryStore(_BarrierClient(client, parties=5))
    results = await asyncio.gather(*[
        raced.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL) for _ in range(5)
    ])
    # 唯一且不丢弃：5 个互不相同的正序号（具体取值随事件 loop 调度，
    # 不断言连续——hint 窗口 3 + 扫描兜底 2 的分布是调度相关的）
    assert 0 not in results, f"有并发方被丢弃：{results}"
    assert len(set(results)) == 5, f"序号撞车：{results}"


class _ScanCountingClient:
    """统计 `scan` 调用次数——守住"hint 常态路径不该 SCAN"这条性能不变量
    （复核四轮：若这处退回第三轮"无条件全库扫描"的写法，前面的正确性用例
    照样全绿，没有任何测试会红，得靠这条单独守）。"""

    def __init__(self, inner):
        self._inner = inner
        self.scan_calls = 0

    async def scan(self, match, *, count=100):
        self.scan_calls += 1
        async for key in self._inner.scan(match, count=count):
            yield key

    def __getattr__(self, name):
        return getattr(self._inner, name)


async def test_claim_seq_fast_path_never_scans() -> None:
    """复核四轮 3-4：hint 命中的常态路径不得触发 SCAN——SCAN 的代价是整个
    Redis 库的键数，不是本会话自己的快照数，只应该在 hint 连续撞满时才
    作为兜底付这个代价。
    """
    client, raw = _make_client()

    counting = _ScanCountingClient(client)
    counted = RedisTrajectoryStore(counting)
    for _ in range(5):
        seq = await counted.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
        assert seq > 0
    assert counting.scan_calls == 0, f"常态路径不该 SCAN，实际调用了 {counting.scan_calls} 次"


async def test_claim_seq_corrupted_hint_falls_back_to_scan() -> None:
    """复核四轮 3-2（本次修复的那处）：latest 键的值损坏（非法数字）时，
    claim 必须自然落到扫描兜底、正常拿到序号，不能因为一个只读的性能提示
    解析失败就把整轮直接丢弃（此前的失效模式：解析异常被外层 try 统一吞掉
    直接返回 0，扫描兜底根本执行不到）。
    """
    client, raw = _make_client()
    store = RedisTrajectoryStore(client)
    await client.setex(
        f"runtime:audit-idx:{_enc('t1')}:{_enc('conv-1')}:latest", _TTL, b"not-a-number"
    )
    seq = await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
    assert seq == 1, f"hint 损坏应自然退化为 hint=0、正常走扫描兜底拿到序号，实得 {seq}"


async def test_claim_seq_latest_advance_failure_does_not_lose_claim() -> None:
    """复核四轮 3-3（本次修复的那处）：SETNX 已经成功抢到槽位之后，`latest`
    索引推进这一步失败不该撤销这次已经成立的预占——它只是 best-effort 的
    存在性索引，不是正确性的一部分。此前的失效形态：两步共用同一层异常
    处理，索引写失败会让整个 claim 返回 0，Redis 里还会留一个 `_claimed`
    占位、永不被 `put_snapshot` 填充、直到 TTL 才消失的洞。
    """
    client, raw = _make_client()

    class _LatestWriteFailsClient:
        def __init__(self, inner):
            self._inner = inner

        async def set(self, key, value, *, ttl_s):
            if key.startswith("runtime:audit-idx:"):
                raise ConnectionError("模拟 latest 索引写失败")
            return await self._inner.set(key, value, ttl_s=ttl_s)

        def __getattr__(self, name):
            return getattr(self._inner, name)


    flaky = RedisTrajectoryStore(_LatestWriteFailsClient(client))
    seq = await flaky.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
    assert seq == 1, f"latest 推进失败不该撤销已成立的槽位预占，实得 {seq}"
    # 槽位确实抢到了：底层键存在，即便 latest 索引没跟上
    assert await raw.get(f"runtime:audit:{_enc('t1')}:{_enc('conv-1')}:00000001") is not None


async def test_claim_seq_exhaustion_returns_zero() -> None:
    """W7：候选槽位持续被抢占（扫描后每次 SETNX 都撞车）→ 竞争超限返回 0，
    调用方丢弃本轮。候选自槽位扫描派生后，「预占 1-3 号槽」不再是失败场景
    （扫描会看到它们、从 4 起试）——持续抢占要用争用的 SETNX 模拟。
    """
    client, raw = _make_client()

    class _ContendedClient:
        """每个审计槽位的 SETNX 都被并发方抢先（争用模拟）。"""

        def __init__(self, inner):
            self._inner = inner

        async def setnx(self, key, value, *, ttl_s):
            if key.startswith("runtime:audit:"):
                return False
            return await self._inner.setnx(key, value, ttl_s=ttl_s)

        def __getattr__(self, name):
            return getattr(self._inner, name)


    contended = RedisTrajectoryStore(_ContendedClient(client))
    assert await contended.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL) == 0


# ── 快照 append-only ──
async def test_snapshot_fill_claimed_slot_and_reject_overwrite() -> None:
    store, _ = _make_store()
    seq = await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
    await store.put_snapshot("t1", "conv-1", seq, {"finalState": "completed"}, ttl_s=_TTL)
    # 填充后的记录是正式记录——再覆写被拒
    await store.put_snapshot("t1", "conv-1", seq, {"finalState": "failed"}, ttl_s=_TTL)
    snapshots = await store.list_snapshots("t1", "conv-1")
    assert len(snapshots) == 1
    assert snapshots[0]["finalState"] == "completed"


async def test_claimed_but_unfilled_slot_not_in_replay() -> None:
    store, _ = _make_store()
    await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
    filled = await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
    await store.put_snapshot("t1", "conv-1", filled, {"finalState": "completed"}, ttl_s=_TTL)
    snapshots = await store.list_snapshots("t1", "conv-1")
    assert [s["seq"] for s in snapshots] == [2]  # seq=1 的占位洞不混进结果（回放侧按 seq 标缺洞）


# ── 决策与会话清理 ──
async def test_decision_keys_and_conversation_clear() -> None:
    store, raw = _make_store()
    await store.put_run_node("task-1#1", {
        "parentRunId": "", "conversationId": "conv-1", "traceId": "t-1",
    }, ttl_s=_TTL)
    await store.index_run("task-1#1", trace_id="t-1", parent_run_id="",
                          conversation_id="conv-1", ttl_s=_TTL)
    await store.put_round("task-1", 1, ttl_s=_TTL)
    await store.put_snapshot("t1", "conv-1", 1, {"finalState": "completed"}, ttl_s=_TTL)
    await store.put_decision("t1", "conv-1", 1, 1, {"type": "approval"}, ttl_s=_TTL)
    await store.clear_conversation("conv-1")
    remaining = [k.decode() async for k in raw.scan_iter("runtime:*")]
    assert remaining == []


# ── writer ──
async def test_writer_drains_and_stop_flushes() -> None:
    store, _ = _make_store()
    writer = AsyncTrajectoryWriter(store, flush_interval_ms=50)
    writer.start()
    assert writer.enqueue(lambda: store.put_run_node("a#1", {"kind": "local"}, ttl_s=_TTL))
    await asyncio.sleep(0.3)
    assert await store.get_run_node("a#1") is not None
    writer.enqueue(lambda: store.put_run_node("b#1", {"kind": "local"}, ttl_s=_TTL))
    await writer.stop()
    assert await store.get_run_node("b#1") is not None
    assert writer.enqueue(lambda: store.put_run_node("c#1", {}, ttl_s=_TTL)) is False


async def test_writer_stop_does_not_cancel_inflight_write() -> None:
    """停机排空由 worker 完成：stop 不得取消已取出、未写完的在途 op。

    **这条判据能失败**（PR !488 评审发现的双消费者结构缺陷）：旧形态 stop 侧
    `get_nowait` 抢队列 + 无条件 `task.cancel()`——本例里在途写会在
    `release.wait()` 处被掐死（`inflight#1` 永不落盘），且被唤醒的 worker
    发现队列已被抢空时会以 QueueEmpty 暴毙。恢复旧形态立刻转红。
    """
    store, _ = _make_store()
    writer = AsyncTrajectoryWriter(store, flush_interval_ms=50)
    writer.start()

    started = asyncio.Event()
    release = asyncio.Event()

    async def _slow_write() -> None:
        started.set()
        await release.wait()
        await store.put_run_node("inflight#1", {"kind": "local"}, ttl_s=_TTL)

    assert writer.enqueue(_slow_write)
    await started.wait()            # worker 已取出 op、正在写（在途）
    stopper = asyncio.ensure_future(writer.stop())
    await asyncio.sleep(0.15)       # stop 已置关闭标志，正在等 worker
    assert not stopper.done()       # 停机是在等在途写完成，而不是掐死它
    release.set()
    await asyncio.wait_for(stopper, timeout=5.0)
    assert await store.get_run_node("inflight#1") is not None  # 在途写完整落盘


async def test_writer_backpressure_drops_and_counts() -> None:
    store, _ = _make_store()
    writer = AsyncTrajectoryWriter(store, queue_capacity=2, flush_interval_ms=60000)
    # 不 start——队列只进不出，必然打满
    assert writer.enqueue(lambda: store.put_run_node("a#1", {}, ttl_s=_TTL))
    assert writer.enqueue(lambda: store.put_run_node("b#1", {}, ttl_s=_TTL))
    assert writer.enqueue(lambda: store.put_run_node("c#1", {}, ttl_s=_TTL)) is False
    assert writer.dropped_count == 1
    await writer.stop()


async def test_writer_bad_op_does_not_break_queue() -> None:
    store, _ = _make_store()
    writer = AsyncTrajectoryWriter(store, flush_interval_ms=50)
    writer.start()

    async def _boom() -> None:
        raise RuntimeError("坏记录")

    writer.enqueue(_boom)
    writer.enqueue(lambda: store.put_run_node("ok#1", {"kind": "local"}, ttl_s=_TTL))
    await asyncio.sleep(0.3)
    assert await store.get_run_node("ok#1") is not None
    await writer.stop()
