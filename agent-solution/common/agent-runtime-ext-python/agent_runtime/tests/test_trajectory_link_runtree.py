# coding: utf-8

"""DFX-001 批二：RunTreeTaskStoreDecorator 与 AuditEventCollector 判据。

- 新 Task 开轮（run_id={taskId}#1）与轮次收尾（终态落 endedAt/finalState）；
- INPUT_REQUIRED→WORKING 迁移开新一轮（roundSeq+1）；
- 轮次重启恢复（内存清空后经 Redis 轮次记录延续）；
- 影子快照产委托边（parent_run_id 全格式、member remoteTaskId、四元组）；
- 采集失败不影响 save（故障隔离）；
- 审计：快照 append-only 语义、审批发起/恢复、生命周期迁移、跨边界决策。
"""
from __future__ import annotations

import asyncio
from types import SimpleNamespace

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


async def _drain(writer: AsyncTrajectoryWriter) -> None:
    await asyncio.sleep(0.4)


def _set_trace(trace_id: str):
    """模拟中间件写入的载体（生产上 resolve_identity 四级归一后 trace_id 恒非空）。"""
    import contextlib

    from agent_runtime.adapters.trajectory_context import (
        TraceCarrier,
        reset_carrier,
        set_carrier,
    )

    @contextlib.contextmanager
    def _cm():
        token = set_carrier(TraceCarrier(trace_id=trace_id, conversation_id="conv-1"))
        try:
            yield
        finally:
            reset_carrier(token)

    return _cm()


async def test_new_task_opens_round_one_and_terminal_closes() -> None:
    store, writer, audit, _ = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
    await _drain(writer)
    node = await store.get_run_node("task-1#1")
    assert node is not None and node["kind"] == "local" and node["endedAt"] == ""

    await dec.save(_task("task-1", "TASK_STATE_COMPLETED"))
    await _drain(writer)
    node = await store.get_run_node("task-1#1")
    assert node["finalState"] == "completed"
    assert node["endedAt"]


async def test_resume_migration_opens_new_round() -> None:
    store, writer, audit, _ = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
    await dec.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))
    await dec.save(_task("task-1", "TASK_STATE_WORKING"))
    await _drain(writer)
    assert await store.get_run_node("task-1#2") is not None
    assert (await store.get_round("task-1")) == 2


async def test_round_recovers_from_store_after_memory_loss() -> None:
    store, writer, audit, _ = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)
    await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
    await dec.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))
    await dec.save(_task("task-1", "TASK_STATE_WORKING"))
    await _drain(writer)

    # 模拟重启：新装饰器（内存空），从 Redis 轮次记录恢复
    dec2 = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)
    await dec2.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))
    await dec2.save(_task("task-1", "TASK_STATE_WORKING"))
    await _drain(writer)
    assert await store.get_run_node("task-1#3") is not None


async def test_shadow_snapshot_produces_edges() -> None:
    store, writer, audit, _ = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    # 真实快照形态（domain/remote/delegation.py 的 to_dict）：只有
    # toolCallId/remoteTaskId/settled/callback 四个键，没有 agentName/state——
    # agent 名由影子 ID 段补，state 由 settled 推导。
    snapshot = {
        "batchId": "b-1",
        "members": [
            {"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": True},
            {"toolCallId": "call-2", "remoteTaskId": "", "settled": False},
        ],
    }
    with _set_trace("trace-abc"):
        await dec.save(_task("parent-1", "TASK_STATE_SUBMITTED"))
        await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED", metadata={"_remote_batch": snapshot}))
    await _drain(writer)

    node = await store.get_run_node("remote-1#1")
    assert node is not None
    assert node["parentRunId"] == "parent-1#1"
    assert node["kind"] == "remote"
    nodes = await store.list_runs_by_trace(node["traceId"])
    edge = next((n.get("edge") for n in nodes if n.get("edge")), None)
    assert edge is not None
    assert edge["toolCallId"] == "call-1"
    assert edge["agentName"] == "agent-x"
    assert edge["state"] == "completed"


async def test_shadow_resaves_dedup_edges() -> None:
    """W1：影子每批至少 save 三次（派发结算/回调认领/成员登记），同一边只采一次。"""
    store, writer, audit, client = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    snapshot = {"members": [{"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": False}]}
    with _set_trace("trace-abc"):
        await dec.save(_task("parent-1", "TASK_STATE_SUBMITTED"))
        for _ in range(3):
            await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED",
                                 metadata={"_remote_batch": snapshot}))
    await _drain(writer)

    node = await store.get_run_node("remote-1#1")
    assert node is not None
    nodes = await store.list_runs_by_trace(node["traceId"])
    edges = [n["edge"] for n in nodes if n.get("edge")]
    assert len(edges) == 1
    # 审计的跨边界决策同样只记一条
    keys = [k.decode() async for k in client.scan("runtime:audit-dec:*")]
    assert len(keys) == 1


async def test_callback_path_edge_uses_parent_node_trace() -> None:
    """X1：回调认领路径无载体——边的 trace_id 以父 run 节点读回为准，不覆写成空。"""
    store, writer, audit, client = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    # 派发路径（有载体）：父节点带 trace-abc 落盘
    with _set_trace("trace-abc"):
        await dec.save(_task("parent-1", "TASK_STATE_SUBMITTED"))
    await _drain(writer)

    # 回调认领路径（无载体）：同一影子的再一次 save，成员已 settle
    settled = {"members": [{"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": True}]}
    await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED",
                         metadata={"_remote_batch": settled}))
    await _drain(writer)

    # 边/节点的 trace_id 取自父节点读回的 trace-abc，而非空载体；
    # 空 trace_id 不得产出垃圾 trace 索引键
    from agent_runtime.adapters.outbound.trajectory.store import _enc

    node = await store.get_run_node("remote-1#1")
    assert node is not None and node["traceId"] == "trace-abc"
    garbage = [k async for k in client.scan("runtime:run-idx:trace:*")]
    assert all(_enc("trace-abc").encode() in k for k in garbage)


async def test_empty_trace_id_skips_trace_index() -> None:
    """X1：父节点也无 trace_id 时，节点/边照写，但空 trace_id 不写 trace 索引。"""
    store, writer, audit, client = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    snapshot = {"members": [{"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": False}]}
    await dec.save(_task("parent-1", "TASK_STATE_SUBMITTED"))
    await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED",
                         metadata={"_remote_batch": snapshot}))
    await _drain(writer)

    assert await store.get_run_node("remote-1#1") is not None
    edge_keys = [k async for k in client.scan("runtime:run-edge:*")]
    assert len(edge_keys) == 1
    trace_idx = [k async for k in client.scan("runtime:run-idx:trace:*")]
    assert trace_idx == []


async def test_observe_failure_does_not_break_save(caplog) -> None:
    """save() 的故障隔离守卫必须被**同步路径**上的真实故障锤到。

    评审二轮实证：此前把故障注在 `put_run_node`——它经 writer 入队、从不
    在 save() 的同步调用栈里执行，守卫从未被触发过。故障要注在同步等待点
    （审计 seq 预占挂在 save 调用链上）才能真正锤到守卫。
    """
    import logging as _logging

    store, writer, _, _ = _make_stack()

    class _BoomStore(RedisTrajectoryStore):
        async def claim_snapshot_seq(self, *args, **kwargs):
            raise RuntimeError("Redis down")

    boom = _BoomStore(None)
    # 审计收集器自持 store 引用——故障必须注进它实际用的那一份
    audit = AuditEventCollector(boom, writer, ttl_s=_TTL)
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=boom, writer=writer, ttl_s=_TTL, audit=audit)
    with caplog.at_level(_logging.WARNING):
        await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))  # 不抛
    assert len(delegate.saved) == 1
    assert any("执行树采集失败" in r.getMessage() for r in caplog.records)


# ── 审计 ──
async def test_audit_snapshot_append_only_per_round() -> None:
    store, writer, audit, _ = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    # 第一轮：提交→完成；第二轮：中断→续接恢复→再次中断
    await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
    await dec.save(_task("task-1", "TASK_STATE_COMPLETED"))
    await dec.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))
    await dec.save(_task("task-1", "TASK_STATE_WORKING"))
    await dec.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))
    await _drain(writer)

    snapshots = await store.list_snapshots("_", "conv-1")
    assert [s["seq"] for s in snapshots] == [1, 2]
    assert snapshots[0]["finalState"] == "completed"
    assert snapshots[1]["finalState"] == "input-required"


async def test_cross_boundary_records_decision_and_delegation() -> None:
    store, writer, audit, _ = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    await dec.save(_task("parent-1", "TASK_STATE_SUBMITTED"))
    snapshot = {"members": [{"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": True}]}
    await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED",
                         metadata={"_remote_batch": snapshot}))
    await dec.save(_task("parent-1", "TASK_STATE_COMPLETED"))
    await _drain(writer)

    snapshots = await store.list_snapshots("_", "conv-1")
    assert snapshots[0]["delegations"] == [
        {"agentName": "agent-x", "remoteRunId": "remote-1#1", "resultCategory": ""}
    ]


async def test_explicit_security_and_tool_decisions() -> None:
    store, writer, audit, client = _make_stack()
    audit.record_security_decision(
        conversation_id="conv-1", decision="deny", resource="callback", reason="未配鉴权", tenant_id="t1",
    )
    audit.record_tool_call(
        conversation_id="conv-1", tool_name="transfer", args_summary="100 元", elapsed_ms=42, success=True,
    )
    await _drain(writer)
    # 决策 key 以零填充序号落盘（runtime:audit-dec:*）
    keys = [k.decode() async for k in client.scan("runtime:audit-dec:*")]
    assert len(keys) == 2
    # 未开轮时 seq=0（00000000），decisionSeq 零填充递增
    assert any(":00000000:0001" in k for k in keys)
    assert any(":00000000:0002" in k for k in keys)


async def test_close_round_decisions_land_on_round_seq() -> None:
    """N1：lifecycle/approval-initiate 两类闭轮决策的 key seq 必须等于本轮快照 seq。

    回归钉：`on_round_close` 先 pop round_ctx 再 `_put_decision` 时，内部取序恒得 0，
    两类决策曾整轮落错 `00000000` 键位（决策与轮次的关联断裂）。
    """
    store, writer, audit, client = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    await dec.save(_task("task-1", "TASK_STATE_SUBMITTED"))
    await dec.save(_task("task-1", "TASK_STATE_INPUT_REQUIRED"))  # 闭轮：approval-initiate + lifecycle
    await _drain(writer)

    keys = [k.decode() async for k in client.scan("runtime:audit-dec:*")]
    assert len(keys) == 2
    # 本轮快照 seq=1——两条决策都必须落在 00000001，不是 00000000
    assert all(":00000001:" in k for k in keys), keys


async def test_resave_after_settle_advances_state_without_duplicate_decision() -> None:
    """N2：首次采集 pending，settle 后的 save 推进边/节点终态，且不重复产跨边界决策。"""
    store, writer, audit, client = _make_stack()
    delegate = _DelegateStore()
    dec = RunTreeTaskStoreDecorator(delegate, store=store, writer=writer, ttl_s=_TTL, audit=audit)

    pending = {"members": [{"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": False}]}
    with _set_trace("trace-abc"):
        await dec.save(_task("parent-1", "TASK_STATE_SUBMITTED"))
        await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED",
                             metadata={"_remote_batch": pending}))
    await _drain(writer)
    node = await store.get_run_node("remote-1#1")
    assert node["finalState"] == ""

    # 回调认领：成员已 settle（无载体——回调路径不在中间件拦截内）
    settled = {"members": [{"toolCallId": "call-1", "remoteTaskId": "remote-1", "settled": True}]}
    await dec.save(_task("shadow:agent-x:parent-1", "TASK_STATE_SUBMITTED",
                         metadata={"_remote_batch": settled}))
    await _drain(writer)

    node = await store.get_run_node("remote-1#1")
    assert node["finalState"] == "completed" and node["endedAt"]
    nodes = await store.list_runs_by_trace("trace-abc")
    edges = [n["edge"] for n in nodes if n.get("edge")]
    assert len(edges) == 1 and edges[0]["state"] == "completed"
    # 跨边界决策仍然只有一条
    keys = [k.decode() async for k in client.scan("runtime:audit-dec:*")]
    assert len(keys) == 1
