# coding: utf-8

"""DFX-001b 评审二轮（2026-09-03，19 条）确认项的回归锁。

逐条对应检视意见的真实形态，防重构静默复发：

1. 跨租户：middleware 把 `x-tenant-id` 写入载体；runs 端点强制租户比对；
   `record_tool_call` 的决策随轮次上下文落真实租户桶（不落哨兵桶）；
2. 轮次恢复：重启后首见 WORKING 接续在途轮次（不重开、不 +1），
   已闭轮（input-required）的续接才开新一轮；REJECTED 是收尾终态；
3. 存储原子性：节点首写赢是 setnx 单命令；决策记录 append-only 撞键顺移；
4. 审计并发：在途轮次按 task_id 键控——同会话两 Task 并发开轮互不覆盖；
5. 绑定泄漏：轨迹绑定失败（rail_factory 抛错）不摧毁端侧工具收尾；
6. 出站故障隔离：span 属性构造失败退最小属性集，调用照发。
"""
from __future__ import annotations

import asyncio
import json
from types import SimpleNamespace
from typing import Any

from agent_runtime.adapters.outbound.trajectory.audit import AuditEventCollector
from agent_runtime.adapters.outbound.trajectory.runtree import RunTreeTaskStoreDecorator
from agent_runtime.adapters.outbound.trajectory.store import RedisTrajectoryStore
from agent_runtime.adapters.outbound.trajectory.writer import AsyncTrajectoryWriter

_TTL = 604800


def _make_stack():
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,
    )

    client = StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis(decode_responses=False))
    store = RedisTrajectoryStore(client)
    writer = AsyncTrajectoryWriter(store, flush_interval_ms=50)
    writer.start()
    audit = AuditEventCollector(store, writer, ttl_s=_TTL)
    #: 第四项是存储底下的同一个 Redis 客户端：判据要绕过存储直接读写、扫描底层键时用它。
    return store, writer, audit, client


class _DelegateStore:
    def __init__(self) -> None:
        self.saved: list = []

    async def save(self, task, context=None) -> None:
        self.saved.append(task)

    async def get(self, task_id, context=None):
        return None

    async def delete(self, task_id, context=None):
        return None


def _task(task_id: str, state: str, *, context_id: str = "conv-1", metadata: dict | None = None):
    return SimpleNamespace(
        id=task_id,
        context_id=context_id,
        status=SimpleNamespace(state=state),
        metadata=metadata or {},
    )


async def _drain(writer) -> None:
    await asyncio.sleep(0.4)


async def _decision_keys(client) -> list:
    return [k.decode() async for k in client.scan("runtime:audit-dec:*")]


# ══ 1. 跨租户 ══
def test_middleware_reads_tenant_header_into_carrier() -> None:
    """1.1 根因：HTTP 入口的租户来源是 `x-tenant-id` 头（ASGI 小写 bytes）。"""
    from agent_runtime.adapters.inbound.trajectory.middleware import _tenant_of

    scope = {"headers": [(b"host", b"x"), (b"x-tenant-id", "acme-集团".encode("utf-8"))]}
    assert _tenant_of(scope) == "acme-集团"
    assert _tenant_of({"headers": []}) == ""
    assert _tenant_of({}) == ""


async def test_middleware_carrier_carries_tenant_end_to_end() -> None:
    """中间件构造的载体带租户——执行树/审计的 tenantId 段全从这里取。"""
    from opentelemetry.sdk.trace import TracerProvider as SdkTP
    from opentelemetry.sdk.trace.export import SimpleSpanProcessor
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    from agent_runtime.adapters.inbound.trajectory.middleware import TraceRootMiddleware
    from agent_runtime.adapters.trajectory_context import get_carrier

    exporter = InMemorySpanExporter()
    tp = SdkTP()
    tp.add_span_processor(SimpleSpanProcessor(exporter))
    seen: dict = {}

    async def app(scope, receive, send):
        carrier = get_carrier()
        seen["tenant"] = carrier.tenant_id if carrier is not None else None
        await send({"type": "http.response.start", "status": 200})
        await send({"type": "http.response.body", "body": b"data: {}\n\n", "more_body": False})

    mw = TraceRootMiddleware(app, tracer=tp.get_tracer("t"))
    messages = [{"type": "http.request", "body": b"{}", "more_body": False}]

    async def receive():
        return messages.pop(0) if messages else {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        pass

    await mw(
        {"type": "http", "path": "/a2a/", "method": "POST",
         "headers": [(b"x-tenant-id", b"acme")]},
        receive, send,
    )
    assert seen["tenant"] == "acme"


async def test_record_tool_call_decision_lands_in_round_tenant_bucket() -> None:
    """1.3：不可逆工具决策随轮次上下文落真实租户桶（此前恒落哨兵桶 '_'）。"""
    store, writer, audit, client = _make_stack()
    dec = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
    with _carrier(tenant_id="t1"):
        await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
        audit.record_tool_call(conversation_id="conv-1", tool_name="pay", success=True)
        await dec.save(_task("task-1", "TASK_STATE_COMPLETED"))
        await _drain(writer)
    keys = await _decision_keys(client)
    assert keys, "决策记录未落盘"
    from agent_runtime.adapters.outbound.trajectory.store import _enc

    assert all(f"runtime:audit-dec:{_enc('t1')}:" in k for k in keys), keys
    assert not any(f"runtime:audit-dec:{_enc('_')}:" in k for k in keys), keys
    await writer.stop()


# ══ 2. 轮次恢复与终态 ══
async def test_restart_first_working_adopts_inflight_round() -> None:
    """3.1：重启（内存清空）后首见 WORKING = 接续崩溃前的在途轮次——
    不重开、不 +1、不产虚假「审批恢复」决策，终态收进原轮节点。
    """
    store, writer, audit, client = _make_stack()
    with _carrier():
        dec1 = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec1.save(_task("task-1", "TASK_STATE_SUBMITTED"))
        await dec1.save(_task("task-1", "TASK_STATE_WORKING"))
        await _drain(writer)
        assert await store.get_run_node("task-1#1") is not None

        # 进程重启：内存面全空，Redis 轮次记录还在（在途轮次 1 从未收尾）
        dec2 = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec2.save(_task("task-1", "TASK_STATE_WORKING"))
        await _drain(writer)
        assert await store.get_run_node("task-1#2") is None, "在途轮次被误判成新一轮"
        assert await dec2.current_round("task-1") == 1

        await dec2.save(_task("task-1", "TASK_STATE_COMPLETED"))
        await _drain(writer)
        node = await store.get_run_node("task-1#1")
        assert node["finalState"] == "completed" and node["endedAt"]
        # 无虚假「审批恢复」决策（接续不开轮，on_round_open 未被调用）
        records = []
        for key in await _decision_keys(client):
            raw = await client.get(key)
            if raw:
                records.append(json.loads(raw.decode()))
        assert all(r.get("type") != "approval" for r in records), records
    await writer.stop()


async def test_restart_working_after_closed_round_opens_next() -> None:
    """3.1 判别另一侧：恢复轮次已闭（input-required）的首见 WORKING = 续接开新轮。"""
    store, writer, audit, _ = _make_stack()
    with _carrier():
        dec1 = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec1.save(_task("task-1", "TASK_STATE_SUBMITTED"))
        await dec1.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))
        await _drain(writer)

        dec2 = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec2.save(_task("task-1", "TASK_STATE_WORKING"))
        await _drain(writer)
        assert await store.get_run_node("task-1#2") is not None, "续接未开新一轮"
        assert await dec2.current_round("task-1") == 2
    await writer.stop()


async def test_rejected_is_terminal_and_closes_round() -> None:
    """3.2：TASK_STATE_REJECTED 与 COMPLETED/FAILED/CANCELED 并列收尾（webhook 同口径）。"""
    store, writer, audit, _ = _make_stack()
    with _carrier():
        dec = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
        await dec.save(_task("task-1", "TASK_STATE_REJECTED"))
        await _drain(writer)
        node = await store.get_run_node("task-1#1")
        assert node["finalState"] == "rejected" and node["endedAt"]
    await writer.stop()


# ══ 3. 存储原子性 ══
async def test_put_run_node_if_absent_is_atomic_first_write_wins() -> None:
    """3.3：节点首写赢是 setnx 单命令——第二次写入被拒且既有记录不动。"""
    store, writer, _, _ = _make_stack()
    node = {"runId": "t#1", "finalState": "completed", "endedAt": "2026-09-03T00:00:00+00:00"}
    assert await store.put_run_node_if_absent("t#1", node, ttl_s=_TTL) is True
    assert await store.put_run_node_if_absent("t#1", {"runId": "t#1", "finalState": ""}, ttl_s=_TTL) is False
    assert (await store.get_run_node("t#1"))["finalState"] == "completed"
    await writer.stop()


async def test_put_decision_append_only_shifts_on_collision() -> None:
    """3.6：决策记录 append-only——同 (seq,dseq) 撞键顺移而非覆写既有证据。"""
    store, writer, _, client = _make_stack()
    await store.put_decision("t1", "conv-1", 1, 1, {"type": "lifecycle", "to_state": "completed"}, ttl_s=_TTL)
    await store.put_decision("t1", "conv-1", 1, 1, {"type": "irreversible_tool", "tool_name": "pay"}, ttl_s=_TTL)
    keys = await _decision_keys(client)
    assert len(keys) == 2, keys  # 顺移产生第二个键，不是覆写
    from agent_runtime.adapters.outbound.trajectory.store import _enc

    first = await client.get(
        f"runtime:audit-dec:{_enc('t1')}:{_enc('conv-1')}:00000001:0001"
    )
    assert json.loads(first.decode())["type"] == "lifecycle"  # 既有证据原样
    await writer.stop()


# ══ 4. 审计并发：同会话两 Task 并发开轮互不覆盖 ══
async def test_concurrent_tasks_in_one_conversation_keep_both_rounds() -> None:
    """3.4：在途轮次按 task_id 键控——后开轮不再原位覆盖前一轮的证据。"""
    store, writer, audit, _ = _make_stack()
    with _carrier(tenant_id="t1"):
        dec = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec.save(_task("task-a", "TASK_STATE_SUBMITTED"))
        await dec.save(_task("task-b", "TASK_STATE_SUBMITTED"))
        audit.record_tool_call(conversation_id="conv-1", tool_name="tool-for-b")
        await dec.save(_task("task-a", "TASK_STATE_COMPLETED"))
        await _drain(writer)
        # task-a 的快照在（未被 task-b 的开轮顶掉）
        snapshots = await store.list_snapshots("t1", "conv-1")
        assert len(snapshots) == 1
        assert snapshots[0]["finalState"] == "completed"
        assert snapshots[0]["runId"] == "task-a#1"
        # task-b 的在途轮次仍在：闭轮能产出自己的快照
        await dec.save(_task("task-b", "TASK_STATE_COMPLETED"))
        await _drain(writer)
        snapshots = await store.list_snapshots("t1", "conv-1")
        assert len(snapshots) == 2
        by_run = {s["runId"]: s for s in snapshots}
        assert by_run["task-b#1"]["toolCalls"] == [
            {"name": "tool-for-b", "status": "ok", "elapsedMs": 0}
        ]
    await writer.stop()


async def test_tool_call_attributes_by_task_id_when_tasks_concurrent() -> None:
    """复核轮收口：同会话两 Task 并发在途、**较早开轮**的 Task 发生工具调用——
    启发式「最近开轮」会把证据错记到较晚开轮的 Task 名下；rail 透传 task_id
    后归属必须精确。
    """
    store, writer, audit, _ = _make_stack()
    with _carrier(tenant_id="t1"):
        dec = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec.save(_task("task-a", "TASK_STATE_SUBMITTED"))  # 较早开轮
        await dec.save(_task("task-b", "TASK_STATE_SUBMITTED"))  # 较晚开轮
        # task-a 的工具调用（rail 按请求绑定，持有本请求 task_id）
        audit.record_tool_call(conversation_id="conv-1", task_id="task-a", tool_name="pay")
        await dec.save(_task("task-a", "TASK_STATE_COMPLETED"))
        await dec.save(_task("task-b", "TASK_STATE_COMPLETED"))
        await _drain(writer)
        snapshots = await store.list_snapshots("t1", "conv-1")
        by_run = {s["runId"]: s for s in snapshots}
        assert by_run["task-a#1"]["toolCalls"] == [
            {"name": "pay", "status": "ok", "elapsedMs": 0}
        ]
        assert by_run["task-b#1"]["toolCalls"] == [], "工具证据错记到较晚开轮的 Task 名下"
    await writer.stop()


async def test_tool_call_decision_key_carries_attributed_round_seq() -> None:
    """复核三轮 3-1：内存快照归对 task 不够——落盘决策键的 seq 段必须是
    同一轮的（此前 record_tool_call 不传 seq，决策键按「最近开轮」重算，
    挂到另一 Task 的 seq 名下）。
    """
    store, writer, audit, client = _make_stack()
    with _carrier(tenant_id="t1"):
        dec = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec.save(_task("task-a", "TASK_STATE_SUBMITTED"))  # 快照 seq 1
        await dec.save(_task("task-b", "TASK_STATE_SUBMITTED"))  # 快照 seq 2
        audit.record_tool_call(conversation_id="conv-1", task_id="task-a", tool_name="pay")
        await dec.save(_task("task-a", "TASK_STATE_COMPLETED"))
        await dec.save(_task("task-b", "TASK_STATE_COMPLETED"))
        await _drain(writer)
        from agent_runtime.adapters.outbound.trajectory.store import _enc

        tool_keys = []
        for key in await _decision_keys(client):
            raw = await client.get(key)
            if raw and json.loads(raw.decode()).get("type") == "irreversible_tool":
                tool_keys.append(key)
        assert len(tool_keys) == 1
        bucket = f"runtime:audit-dec:{_enc('t1')}:{_enc('conv-1')}"
        assert tool_keys[0].startswith(f"{bucket}:00000001:"), (
            f"task-a（seq 1）的工具决策落到了 {tool_keys[0]}——seq 段应是 task-a 那轮"
        )
    await writer.stop()


async def test_tool_call_task_id_mismatched_conversation_is_rejected(caplog) -> None:
    """防伪造归属：task_id 直查命中的轮次属别的会话时拒判（WARN），
    证据不得挂到该轮名下（安全评审 MEDIUM：归属键来自请求侧须校验）。
    """
    import logging as _logging

    store, writer, audit, _ = _make_stack()
    with _carrier(tenant_id="t1"):
        dec = RunTreeTaskStoreDecorator(_DelegateStore(), store=store, writer=writer, ttl_s=_TTL, audit=audit)
        await dec.save(_task("task-a", "TASK_STATE_SUBMITTED"))  # conv-1 的轮次
        with caplog.at_level(_logging.WARNING):
            # 上报方自称 conv-2，却拿着 conv-1 的 task-a
            audit.record_tool_call(conversation_id="conv-2", task_id="task-a", tool_name="pay")
        assert any("归属拒判" in r.getMessage() for r in caplog.records)
        await dec.save(_task("task-a", "TASK_STATE_COMPLETED"))
        await _drain(writer)
        snapshots = await store.list_snapshots("t1", "conv-1")
        assert snapshots[0]["toolCalls"] == [], "伪造归属的工具证据挂到了别的会话轮次上"
    await writer.stop()


async def test_decision_seq_recovers_via_scan_after_restart() -> None:
    """复核轮收口：重启前该轮已写 5 条决策、重启后计数器从零重来——
    顺移窗口（3）撞满后经扫描恢复接着写，证据不丢。
    """
    store, writer, _, client = _make_stack()
    for i in range(1, 6):
        await store.put_decision("t1", "conv-1", 1, i, {"type": "lifecycle", "n": i}, ttl_s=_TTL)

    # 进程重启：新收集器，决策计数从零开始。经公开入口走到决策写入：开轮（新库预占得快照序号 1、
    # 租户 t1），再上报一次不可逆工具调用——决策挂在这一轮，与重启前那 5 条同桶。
    audit2 = AuditEventCollector(store, writer, ttl_s=_TTL)
    await audit2.on_round_open(task_id="task-1", run_id="task-1#1", round_seq=1,
                               conversation_id="conv-1", tenant_id="t1", trace_id="")
    audit2.record_tool_call(conversation_id="conv-1", tool_name="pay", task_id="task-1")
    await _drain(writer)
    keys = await _decision_keys(client)
    assert len(keys) == 6, keys  # 第 6 条落盘（扫描恢复到 6），不是丢弃
    sixth = [k for k in keys if k.endswith(":00000001:0006")]
    assert len(sixth) == 1, f"新决策应落在第 1 轮的第 6 号：{keys}"
    raw = await client.get(sixth[0])
    assert json.loads(raw.decode()).get("tool_name") == "pay"
    await writer.stop()


async def test_claim_seq_scan_fallback_when_hint_window_taken() -> None:
    """hint 窗口全撞时必须落到槽位扫描兜底并给出正确序号。

    预占 1-3 号槽后把 latest 回退到 0：hint 窗口 1/2/3 全部被占，
    扫描兜底应从槽位键看到真实最大序号、claim 得 4。此路径同时经过
    槽位扫描的 `isdigit()` 过滤（不定长筛，复核三轮随决策侧一并去掉
    `len==8` 的实证面）。

    前身 `test_claim_seq_derives_from_slots_not_latest_pointer`（latest
    回退到 1）在 hint 化之后hint 窗口恰好是 2/3/4、4 空闲——断言靠
    hint 窗口凑巧通过，根本没碰到扫描路径，名不副实（复核四轮收口）。
    """
    store, writer, _, client = _make_stack()
    for _ in range(3):
        assert await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL) > 0
    from agent_runtime.adapters.outbound.trajectory.store import _enc

    await client.set(
        f"runtime:audit-idx:{_enc('t1')}:{_enc('conv-1')}:latest", b"0", ttl_s=_TTL
    )
    seq = await store.claim_snapshot_seq("t1", "conv-1", ttl_s=_TTL)
    assert seq == 4, f"hint 全撞后 claim 得 {seq}——扫描兜底应给出真实最大序号 +1"
    await writer.stop()


async def test_decision_scan_recovery_passes_five_digit_dseq() -> None:
    """复核三轮 3-2：`{dseq:04d}` 是**最小宽度**——桶内已有 ≥10000 的 5 位
    序号时，扫描恢复按定长 4 筛会把 max 封顶 9999，此后每条新决策都静默
    丢弃。

    **fixture 精确复现"静默丢弃"这个原始故障场景**（复核四轮修正：此前的
    fixture 预置 1-3 与 10000-10002、`decision_seq=1`，旧版顺移窗口
    （1/2/3）本来就撞不到 10000+ 那批键，落的是 4——测的是"错序"不是
    "丢弃"，doctring 与实际不符）。这里预置连续的 `{9999,10000,10001,
    10002}`、`decision_seq=9999`：旧版顺移窗口 9999/10000/10001 全撞
    （三个键都已存在）→ 进扫描恢复；旧版定长 4 筛只看得见 "9999"（5 位的
    10000/10001/10002 被筛掉），`max_existing` 封在 9999 → 恢复窗口
    10000/10001/10002 同样全撞 → 顺移与恢复均超限 → **旧版在这组 fixture
    下真的返回 None（丢弃）**，不是错序。新版（本次一并去掉扫描侧的
    `len(tail)==8` 判断，与决策侧同款）能看见全部 4 个键，`max_existing`
    正确算到 10002，新决策落 10003。
    """
    store, writer, _, client = _make_stack()
    from agent_runtime.adapters.outbound.trajectory.store import _enc

    prefix = f"runtime:audit-dec:{_enc('t1')}:{_enc('conv-1')}:00000000"
    for d in (9999, 10000, 10001, 10002):
        await client.set(f"{prefix}:{d:04d}", json.dumps({"n": d}).encode(), ttl_s=_TTL)
    landed = await store.put_decision("t1", "conv-1", 0, 9999, {"type": "security"}, ttl_s=_TTL)
    assert landed == 10003, f"落盘 dseq={landed}——修复前这组 fixture 下会是 None（静默丢弃）"
    assert await client.get(f"{prefix}:10003") is not None
    await writer.stop()


async def test_decision_counter_relearns_landed_seq_after_recovery(caplog) -> None:
    """复核三轮 4-2：扫描恢复后内存计数器随落盘结果回正——下一条决策
    一次落盘（dseq 7 直写），不再每条都重撞窗口再重扫（caplog 断言
    第二次调用不再出现「扫描恢复」WARN，复核四轮收口）。
    """
    import logging as _logging

    store, writer, _, client = _make_stack()
    for i in range(1, 6):
        await store.put_decision("t1", "conv-1", 1, i, {"n": i}, ttl_s=_TTL)

    audit2 = AuditEventCollector(store, writer, ttl_s=_TTL)  # 重启：计数归零
    await audit2.on_round_open(task_id="task-1", run_id="task-1#1", round_seq=1,
                               conversation_id="conv-1", tenant_id="t1", trace_id="")

    def _report() -> None:
        audit2.record_security_decision(conversation_id="conv-1", decision="allow",
                                        resource="callback", tenant_id="t1")

    _report()
    await _drain(writer)
    landed = [k for k in await _decision_keys(client) if ":00000001:" in k]
    assert len(landed) == 6, f"扫描恢复后应落第 6 号：{landed}"
    caplog.clear()
    with caplog.at_level(_logging.WARNING):
        _report()
        await _drain(writer)
    assert not any("扫描恢复" in r.getMessage() for r in caplog.records), (
        "计数器已回正，第二次写入不该再走扫描恢复"
    )
    keys = [k for k in await _decision_keys(client) if ":00000001:" in k]
    assert len(keys) == 7, keys
    await writer.stop()


# ══ 5. 绑定泄漏：轨迹绑定失败不摧毁端侧工具收尾 ══
async def test_rail_factory_boom_degrades_to_empty_binding() -> None:
    """2.2 源头：rail_factory 抛错 = 本请求无轨迹（空绑定），绝不上抛。"""
    from agent_runtime.adapters.outbound.trajectory.rail_binding import (
        bind_trajectory_rail,
    )

    def _boom(conversation_id):
        raise AttributeError("engine shape changed")

    async def _register_rail(*args, **kwargs):
        return None

    unregistered: list = []

    async def _unregister_rail(rail, target):
        unregistered.append(rail)

    manager = SimpleNamespace(register_rail=_register_rail, unregister_rail=_unregister_rail)
    target = SimpleNamespace(agent_callback_manager=manager)
    binding = await bind_trajectory_rail(target, conversation_id="conv-1", rail_factory=_boom)
    await binding.close()  # 幂等不抛
    await binding.close()
    assert unregistered == [], f"构造失败应是空绑定，关闭时不该有轨可注销：{unregistered}"


async def test_trajectory_binding_failure_still_closes_client_tools() -> None:
    """2.2 调用点：轨迹绑定抛错时，端侧工具绑定的 close() 必须走到。

    经公开装配面驱动：执行后端登记一个带回调管理器的智能体实例（端侧工具轨的注册、注销都记下），
    请求带一个端侧工具；轨迹装配件经 `set_trajectory` 注入，其 `bind` 抛错。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.tests.doubles import ScriptedRunner

    registered: list = []
    unregistered: list = []

    class _Manager:
        async def register_rail(self, rail, target):
            registered.append(rail)

        async def unregister_rail(self, rail, target):
            unregistered.append(rail)

    agent = SimpleNamespace(callback_manager=_Manager())
    runner: Any = ScriptedRunner([
        SimpleNamespace(type="answer", index=0, payload={"output": "好", "result_type": "answer"}),
    ])
    runner.resource_mgr = SimpleNamespace(get_agent=lambda agent_id: agent)
    handler = ReActAgentHandler("agent-x", runner)

    class _BoomAssembly:
        async def bind(self, target, **kwargs):
            raise AttributeError("engine shape changed")

    handler.set_trajectory(_BoomAssembly())

    request = ServeRequest.of_text(
        "查余额", conversation_id="conv-1", metadata={"clientTools": [{"name": "readCurrentPage"}]}
    )
    chunks = [c async for c in handler.stream_query(request)]
    assert chunks, "执行被轨迹绑定失败中止"
    assert len(registered) == 1, f"端侧工具轨没有注册上，判据前提不成立：{registered}"
    assert unregistered == registered, "轨迹绑定失败跳过了端侧工具收尾——跨请求污染"


# ══ 6. 出站故障隔离：属性构造失败退最小属性集 ══
async def test_dispatch_survives_directory_boom() -> None:
    """3.9：directory.get 抛错发生在出站发起之前——不兜住会中止整次调用。"""
    from opentelemetry.sdk.trace import TracerProvider as SdkTP
    from opentelemetry.sdk.trace.export import SimpleSpanProcessor
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    from agent_runtime.adapters.outbound.trajectory.egress import _dispatch_stream, _DispatchCall

    exporter = InMemorySpanExporter()
    tp = SdkTP()
    tp.add_span_processor(SimpleSpanProcessor(exporter))

    class _BoomDirectory:
        @staticmethod
        def get(agent_id):
            raise RuntimeError("directory down")

    async def fake_call(agent_id, message, **kwargs):
        yield 1

    out = []
    async for c in _dispatch_stream(
        tracer=tp.get_tracer("t"),
        call=_DispatchCall(fake_call, "agent-x", "查余额", {}, _BoomDirectory()),
    ):
        out.append(c)
    assert out == [1], "属性构造失败中止了出站调用"
    span = exporter.get_finished_spans()[0]
    assert span.attributes["openjiuwen.subagent.entity_id"] == "agent-x"


async def test_versatile_survives_query_boom() -> None:
    """3.9：`last_user_query()` 抛错退最小属性集，流式调用照发。"""
    from opentelemetry.sdk.trace import TracerProvider as SdkTP
    from opentelemetry.sdk.trace.export import SimpleSpanProcessor
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    from agent_runtime.adapters.outbound.trajectory.egress import wrap_versatile_stream

    exporter = InMemorySpanExporter()
    tp = SdkTP()
    tp.add_span_processor(SimpleSpanProcessor(exporter))

    class _Req:
        conversation_id = "conv-1"

        @staticmethod
        def last_user_query():
            raise RuntimeError("boom")

    async def fake_stream(request):
        yield 1

    wrapped = wrap_versatile_stream(tp.get_tracer("t"))(fake_stream)
    out = [c async for c in wrapped(_Req())]
    assert out == [1]
    span = exporter.get_finished_spans()[0]
    assert span.attributes["openjiuwen.va.dispatch_mode"] == "single"


# ── 工具 ──
def _carrier(tenant_id: str = ""):
    import contextlib

    from agent_runtime.adapters.trajectory_context import (
        TraceCarrier,
        reset_carrier,
        set_carrier,
    )

    @contextlib.contextmanager
    def _ctx():
        token = set_carrier(TraceCarrier(
            trace_id="a" * 32, conversation_id="conv-1", tenant_id=tenant_id,
        ))
        try:
            yield
        finally:
            reset_carrier(token)

    return _ctx()
