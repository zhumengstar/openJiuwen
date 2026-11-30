# coding: utf-8

"""RunTreeTaskStoreDecorator：执行树采集（DFX-001 批二）。

## 它采什么

包装 TaskStore（行为全透传），在 `save` 时识别四类写入并产执行树记录：

| save 的对象 | 识别特征 | 产出 |
|---|---|---|
| 新 Task（首轮） | 首次 save（非影子） | 节点：`run_id={taskId}#1`，kind=local |
| 续轮 Task | INPUT_REQUIRED→WORKING 迁移 | roundSeq+1，节点 `{taskId}#{n}`（重启后经 Redis 轮次记录恢复） |
| 影子 Task | id 前缀 `shadow:`、含 `_remote_batch` 快照 | 边：parent_run_id → member remoteTaskId（含 toolCallId/agentName） |
| 终态迁移 | completed/failed/canceled/input-required | 节点收尾：endedAt、finalState |

## 两条纪律

1. **边采集在 save 时进行，不依赖影子长存**——影子 Task 批 settle 即删。
2. **影子 save 必须可见**——故装配顺序约束（`bootstrap/remote_wiring.py`：
   装饰后的同一实例同时喂 `build_remote_batch_runner` 与 `create_a2a_app`）。
   本装饰器行为全透传，不在 `remote_wiring.py` 的「拒收对外视图」守卫的
   拒绝语义内（那守卫针对的是 `OutwardTaskStoreView` 的过滤行为）。

## 故障隔离

采集失败只 WARN，绝不影响 `save` 本身（装饰先委托、后观察，观察全兜底）。
节点/边写入经 `AsyncTrajectoryWriter` 入队；**例外**：轮次恢复/边去重的读回
与审计 seq 预占是热路径上的同步段（有界），见 `audit.py` 的热路径说明。
"""
from __future__ import annotations

import logging
from datetime import datetime, timezone
from typing import Any

from agent_runtime.adapters.shadow import SHADOW_PREFIX as _SHADOW_PREFIX
from agent_runtime.adapters.trajectory_context import get_carrier

_logger = logging.getLogger(__name__)


class _SettleUpdate:
    """已采边的 settle 状态推进参数包（门禁 G.FNM.03：参数具名封装）。

    字段对 member/影子 ID/读回值是确定性的，调用点构造一次、方法内消费。
    """

    __slots__ = ("parent_run_id", "run_id", "shadow_id", "trace_id", "tenant_id", "ttl")

    def __init__(self, *, parent_run_id: str, run_id: str, shadow_id: str,
                 trace_id: str, tenant_id: str, ttl: int) -> None:
        self.parent_run_id = parent_run_id
        self.run_id = run_id
        self.shadow_id = shadow_id
        self.trace_id = trace_id
        self.tenant_id = tenant_id
        self.ttl = ttl


_TERMINAL_STATES = {
    "TASK_STATE_COMPLETED": "completed",
    "TASK_STATE_FAILED": "failed",
    "TASK_STATE_CANCELED": "canceled",
    "TASK_STATE_REJECTED": "rejected",
    "TASK_STATE_INPUT_REQUIRED": "input-required",
}


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _state_name(state: Any) -> str:
    """协议状态（枚举整数或字符串名）归一为字符串名。"""
    if isinstance(state, str):
        return state
    name = getattr(state, "name", None)
    if name:
        return str(name)
    try:
        from a2a.types import a2a_pb2  # noqa: PLC0415

        return a2a_pb2.TaskState.Name(state)
    except Exception:  # noqa: BLE001
        return str(state)


class RunTreeTaskStoreDecorator:
    """TaskStore 装饰器：执行树节点/边采集。"""

    def __init__(
        self,
        delegate: Any,
        *,
        store: Any = None,
        writer: Any = None,
        ttl_s: int = 604800,
        audit: Any = None,
        memory_capacity: int = 4096,
    ) -> None:
        self._delegate = delegate
        self._store = store
        self._writer = writer
        self._ttl_s = ttl_s
        self._audit = audit
        # W2：内存面有界——task 数随部署时长单调增长，无界字典是内存泄漏形态。
        # 逐出最旧的代价：被逐任务的续轮/收尾判定退回 Redis 轮次记录与
        # 「无记忆」路径（WARN 降级，不影响执行）。
        from collections import OrderedDict

        self._rounds: "OrderedDict[str, int]" = OrderedDict()
        self._states: "OrderedDict[str, str]" = OrderedDict()
        self._memory_capacity = memory_capacity
        # 已采集的委托边（shadow_id, remoteTaskId）短记忆——影子每批至少 save 三次
        # （派发结算/回调认领/成员登记），不去重会把同一条边覆写三遍、同一委托
        # 在快照与决策里出现三次（W1）；容量有界，逐出最旧。
        self._collected_edges: "OrderedDict[tuple, None]" = OrderedDict()
        self._collected_edges_capacity = 1024

    def _bound_put(self, table: Any, key: str, value: Any) -> None:
        """有界写入（W2）：满容量逐出最旧；既有键原位更新并置新。"""
        if key in table:
            table[key] = value
            table.move_to_end(key)
            return
        while len(table) >= self._memory_capacity:
            evicted, _ = table.popitem(last=False)
            _logger.warning("执行树内存面已满（%d），逐出最旧条目（%s）",
                            self._memory_capacity, evicted)
        table[key] = value

    # ── 委托面（行为全透传）──
    async def save(self, task: Any, context: Any = None) -> None:
        await self._delegate.save(task, context)
        try:
            await self._observe(task)
        except Exception:  # noqa: BLE001  ——采集失败绝不影响 save
            _logger.warning("执行树采集失败（task=%s）", getattr(task, "id", "?"), exc_info=True)

    async def get(self, task_id: str, context: Any = None) -> Any:
        return await self._delegate.get(task_id, context)

    async def delete(self, task_id: str, context: Any = None) -> None:
        await self._delegate.delete(task_id, context)

    def __getattr__(self, name: str) -> Any:
        return getattr(self._delegate, name)

    # ── 观察 ──
    async def _observe(self, task: Any) -> None:
        if self._writer is None or self._store is None:
            return
        task_id = str(getattr(task, "id", "") or "")
        if not task_id:
            return
        state = _state_name(getattr(getattr(task, "status", None), "state", ""))

        if task_id.startswith(_SHADOW_PREFIX):
            await self._edge_from_shadow(task_id, task)
            return

        prev = self._states.get(task_id)
        if prev is None and state == "TASK_STATE_SUBMITTED":
            await self._open_round(task, 1)
        elif prev is None and state == "TASK_STATE_WORKING":
            # L6：首次观察到 WORKING（装饰器中途接手/直建 WORKING 的路径）——
            # 不开轮则后续终态收尾因 round=0 静默跳过，整轮无节点。
            # 轮次经 Redis 记录恢复（重启后延续），不是恒 1。
            recovered = await self._round_of(task_id)
            if recovered > 0 and not await self._round_closed(task_id, recovered):
                # **重启接续在途轮次**：恢复出的轮次从未收尾（节点还在、
                # finalState 空）——它是崩溃前那一轮，不是新一轮。误判成
                # 新一轮（+1）会让在途轮次的节点永远无法收尾、并凭空产一条
                # 「审批恢复」决策证据（评审二轮实证）。接续 = 不开轮、
                # 直接采纳恢复轮次（turn_index 数据源同步预置）。
                from agent_runtime.adapters.trajectory_context import (  # noqa: PLC0415
                    set_current_round,
                )

                set_current_round(recovered)
            else:
                # 全新任务直建 WORKING（recovered=0→1），或恢复轮次已闭
                # （INPUT_REQUIRED 续接——开新一轮）。
                await self._open_round(task, recovered + 1)
        elif prev == "TASK_STATE_INPUT_REQUIRED" and state == "TASK_STATE_WORKING":
            await self._open_round(task, await self._round_of(task_id) + 1)
        elif state in _TERMINAL_STATES:
            await self._close_round(task, _TERMINAL_STATES[state])
        self._bound_put(self._states, task_id, state)

    async def current_round(self, task_id: str) -> int:
        """当前已开轮次（公开读面）：与开轮点同一数据源（内存面 → Redis 轮次记录）。

        消费方是 A2A 执行器的**轮次预置**：开轮点跑在事件消费协程，chain span
        起跑在执行 task，ContextVar 副本互不可见——执行器在执行 task 内按
        本读面预置 `已开轮次+1`，与开轮点随后写入的是同一个值（黑盒 E2E 抓到
        A2A 路径 `cascade.turn_index` 恒缺）。空标识返回 0。
        """
        task_id = str(task_id or "")
        if not task_id:
            return 0
        return await self._round_of(task_id)

    async def _round_of(self, task_id: str) -> int:
        """当前轮次：内存 → Redis 轮次记录恢复（重启后延续）。"""
        if task_id in self._rounds:
            return self._rounds[task_id]
        getter = getattr(self._store, "get_round", None)
        if callable(getter):
            try:
                value = await getter(task_id)
                if value:
                    self._bound_put(self._rounds, task_id, int(value))
                    return self._rounds[task_id]
            except Exception:  # noqa: BLE001
                pass
        self._bound_put(self._rounds, task_id, 0)
        return 0

    async def _round_closed(self, task_id: str, seq: int) -> bool:
        """该轮是否已收尾（节点 finalState 非空）——重启接续/续接的判别依据。

        节点读不到（Redis 抖动/已过期）按**未闭**处理：接续在途轮次是保守
        方向——误开新一轮会凭空产「审批恢复」决策证据，误接续只是本轮
        工具/委托记进旧轮节点（同一 Task 的同一段执行，归属不错乱）。
        """
        try:
            node = await self._store.get_run_node(f"{task_id}#{seq}")
        except Exception:  # noqa: BLE001
            return False
        return bool(node and node.get("finalState"))

    async def _open_round(self, task: Any, seq: int) -> None:
        task_id = str(task.id)
        conversation_id = str(getattr(task, "context_id", "") or "")
        carrier = get_carrier()
        trace_id = carrier.trace_id if carrier is not None else ""
        tenant_id = str(
            getattr(task, "tenant_id", "") or getattr(task, "tenant", "")
            or (carrier.tenant_id if carrier is not None else "")
        )
        # X9：下游节点的父挂接——上游经报文 metadata 传入的 parent_run_id。
        # 本侧产生的请求恒空串（根节点无父）。
        parent_run_id = carrier.parent_run_id if carrier is not None else ""
        run_id = f"{task_id}#{seq}"
        self._bound_put(self._rounds, task_id, seq)
        # cascade.turn_index 数据源：当前执行流的轮次序号（TurnIndexSpanProcessor
        # 在 chain span 启动时读取）。开轮点与本请求的执行链路同一条协程链，
        # ContextVar 天然到达。
        from agent_runtime.adapters.trajectory_context import (  # noqa: PLC0415
            set_current_round,
        )

        set_current_round(seq)
        node = {
            "runId": run_id,
            "parentRunId": parent_run_id,
            "kind": "local",
            "startedAt": _now_iso(),
            "endedAt": "",
            "finalState": "",
            "traceId": trace_id,
            "tenantId": tenant_id,
            "conversationId": conversation_id,
        }
        ttl = self._ttl_s

        async def _put_node() -> None:
            # **开轮不覆写既有节点**：轮次算错（跨进程续接 + 轮次记录未刷盘的
            # 窗口）时重开 `{taskId}#1`，无守卫会把历史首轮节点的
            # endedAt/finalState 抹掉——审计证据优先，开轮是首写赢。
            # **首写赢必须单命令原子**（setnx）：GET 判空再 SET 在并发下
            # 两次都读到 None 会静默双写，后写者覆掉前写者的收尾（评审二轮）。
            if_absent = getattr(self._store, "put_run_node_if_absent", None)
            if callable(if_absent):
                written = await if_absent(run_id, node, ttl_s=ttl)
                if not written:
                    _logger.warning("run 节点已存在，开轮跳过覆写：%s", run_id)
                return
            if await self._store.get_run_node(run_id) is not None:
                _logger.warning("run 节点已存在，开轮跳过覆写：%s", run_id)
                return
            await self._store.put_run_node(run_id, node, ttl_s=ttl)

        self._writer.enqueue(_put_node)
        self._writer.enqueue(lambda: self._store.index_run(
            run_id, trace_id=trace_id, parent_run_id=parent_run_id,
            conversation_id=conversation_id, ttl_s=ttl,
        ))
        put_round = getattr(self._store, "put_round", None)
        if callable(put_round):
            self._writer.enqueue(lambda: put_round(task_id, seq, ttl_s=ttl))
        if self._audit is not None:
            await self._audit.on_round_open(
                task_id=task_id, run_id=run_id, round_seq=seq,
                conversation_id=conversation_id, tenant_id=tenant_id, trace_id=trace_id,
            )

    async def _close_round(self, task: Any, final_state: str) -> None:
        task_id = str(task.id)
        seq = await self._round_of(task_id)
        if seq <= 0:
            # 放弃必须可观测（全仓降级路径同一纪律）：轮次未开却收到终态，
            # 本轮节点/快照静默缺失时两侧各自看都「正常」，没有这条 WARN。
            _logger.warning(
                "终态收尾跳过（轮次记录为 0，task=%s, state=%s）——本轮无节点可收尾",
                task_id, final_state,
            )
            return
        run_id = f"{task_id}#{seq}"
        ttl = self._ttl_s

        async def _close() -> None:
            node = await self._store.get_run_node(run_id) or {"runId": run_id}
            # L4：重复终态 save 不覆写既有收尾（与 remote 侧 `_close_remote` 的
            # finalState 守卫同一条——终态是首次落定的事实，覆写会抹掉真实结束时刻）。
            if node.get("finalState"):
                return
            node["endedAt"] = _now_iso()
            node["finalState"] = final_state
            await self._store.put_run_node(run_id, node, ttl_s=ttl)

        self._writer.enqueue(_close)
        if self._audit is not None:
            await self._audit.on_round_close(
                task_id=task_id, run_id=run_id, round_seq=seq, final_state=final_state,
            )

    async def _edge_from_shadow(self, shadow_id: str, task: Any) -> None:
        """影子快照 → 委托边（parent_run_id 全格式 → member remoteTaskId）。"""
        parent_task_id = shadow_id[len(_SHADOW_PREFIX):].rpartition(":")[2]
        metadata = getattr(task, "metadata", None) or {}
        snapshot = metadata.get("_remote_batch")
        if isinstance(snapshot, str):
            import json

            try:
                snapshot = json.loads(snapshot)
            except ValueError:
                snapshot = None
        if not isinstance(snapshot, dict):
            return
        parent_seq = await self._round_of(parent_task_id) or 1
        parent_run_id = f"{parent_task_id}#{parent_seq}"

        # trace_id/tenant_id **以父 run 节点读回为准**，不信调用点载体：
        # 回调认领路径（`/push-notifications/callback`）不在中间件拦截前缀内，
        # 载体为 None——以空 trace_id 覆写派发时写入的好边/节点（X1）。
        carrier = get_carrier()
        parent_node = await self._store.get_run_node(parent_run_id) or {}
        trace_id = (
            str(parent_node.get("traceId") or "")
            or (carrier.trace_id if carrier is not None else "")
        )
        tenant_id = (
            str(parent_node.get("tenantId") or "")
            or (carrier.tenant_id if carrier is not None else "")
        )
        conversation_id = str(getattr(task, "context_id", "") or "")
        ttl = self._ttl_s

        for member in (snapshot.get("members") or []):
            remote_task_id = str(member.get("remoteTaskId") or "")
            if not remote_task_id:
                continue
            run_id = f"{remote_task_id}#1"
            # 去重：同一影子同一成员只采一次（W1）。**内存表只是快路径**——
            # 进程重启后它清空，影子重放会再次落入「未采过」分支；故以
            # **remote 节点的存在性**为权威判据（节点恰在首采时写入），
            # 重启后不会重产边/决策、也不会用新 startedAt 覆掉旧节点（评审二轮）。
            edge_key = (shadow_id, remote_task_id)
            if edge_key in self._collected_edges or await self._remote_node_exists(run_id):
                self._collected_edges[edge_key] = None
                if len(self._collected_edges) > self._collected_edges_capacity:
                    self._collected_edges.popitem(last=False)
                # N2：已采过即不重复产边/节点/决策——但 **settle 后的状态推进要落盘**：
                # 首次采集（派发结算）成员多半 settled=False，此后回调认领的 save
                # 被去重跳过，边与 remote 节点会永远停在 pending/无终态。
                if member.get("settled"):
                    # O1 加固：更新路径覆写的是**已知好值**——trace_id 解析为空
                    # （父节点读回失败降级 + 回调路径无载体）时跳过本次覆写，
                    # 不把边上已落盘的好 trace_id 抹成空串。
                    if trace_id:
                        self._enqueue_settle_update(
                            member,
                            _SettleUpdate(
                                parent_run_id=parent_run_id,
                                run_id=run_id,
                                shadow_id=shadow_id,
                                trace_id=trace_id,
                                tenant_id=tenant_id,
                                ttl=ttl,
                            ),
                        )
                    else:
                        _logger.warning(
                            "settle 状态推进跳过（trace_id 解析为空，保留已落盘边）：%s", run_id
                        )
                continue
            self._collected_edges[edge_key] = None
            if len(self._collected_edges) > self._collected_edges_capacity:
                self._collected_edges.popitem(last=False)

            edge = {
                "toolCallId": str(member.get("toolCallId") or ""),
                # agentName：快照 member 无此键（`domain/remote/delegation.py` 的
                # to_dict 写的是 toolCallId/remoteTaskId/settled/callback，
                # 外加 Feat-Func-019b 的 state/queuedAt/startedAt/completedAt
                # 四键——后四者非空时才写，没有 agentName），
                # 从影子 ID 的 agent 段补（`shadow:{agentId}:{parentTaskId}`）。
                "agentName": shadow_id[len(_SHADOW_PREFIX):].rpartition(":")[0],
                # state：以 settled 推导（有来源才报；resultCategory 无来源则不写该键）。
                "state": "completed" if member.get("settled") else "pending",
                "traceId": trace_id,
                "tenantId": tenant_id,
            }
            node = {
                "runId": run_id,
                "parentRunId": parent_run_id,
                "kind": "remote",
                "startedAt": _now_iso(),
                "endedAt": "",
                "finalState": "",
                "traceId": trace_id,
                "tenantId": tenant_id,
                "conversationId": conversation_id,
            }
            self._writer.enqueue(lambda n=node: self._put_remote_node(n, ttl))
            self._writer.enqueue(lambda e=edge, r=run_id: self._store.put_run_edge(parent_run_id, r, e, ttl_s=ttl))
            # 空 trace_id 的 trace 索引由 store.index_run 内部守卫（X1），
            # parent/conv 索引照常写
            self._writer.enqueue(lambda r=run_id: self._store.index_run(
                r, trace_id=trace_id, parent_run_id=parent_run_id,
                conversation_id=conversation_id, ttl_s=ttl,
            ))
            if self._audit is not None:
                await self._audit.on_cross_boundary(
                    parent_run_id=parent_run_id, run_id=run_id, edge=edge,
                )

    async def _remote_node_exists(self, run_id: str) -> bool:
        """remote 节点是否已落盘（重启后边去重的权威判据）；读失败按不存在。"""
        try:
            return await self._store.get_run_node(run_id) is not None
        except Exception:  # noqa: BLE001
            return False

    async def _put_remote_node(self, node: dict, ttl: int) -> None:
        """remote 节点首写赢（setnx 原子）：与本地开轮同一护栏——
        重启重放/重复派发不得用新 startedAt 覆掉已落盘节点。"""
        if_absent = getattr(self._store, "put_run_node_if_absent", None)
        if callable(if_absent):
            written = await if_absent(node["runId"], node, ttl_s=ttl)
            if not written:
                _logger.warning("remote 节点已存在，跳过覆写：%s", node["runId"])
            return
        if await self._store.get_run_node(node["runId"]) is not None:
            _logger.warning("remote 节点已存在，跳过覆写：%s", node["runId"])
            return
        await self._store.put_run_node(node["runId"], node, ttl_s=ttl)

    def _enqueue_settle_update(self, member: Any, pack: "_SettleUpdate") -> None:
        """N2：已采边的 settle 状态推进（不重复产决策）。

        边记录按同一构造重建（字段对 member/影子 ID/读回值是确定性的）、覆写
        state=completed；remote 节点读改写补 finalState/endedAt。幂等——
        多次 settle 的 save 重复执行结果相同。
        """
        edge = {
            "toolCallId": str(member.get("toolCallId") or ""),
            "agentName": pack.shadow_id[len(_SHADOW_PREFIX):].rpartition(":")[0],
            "state": "completed",
            "traceId": pack.trace_id,
            "tenantId": pack.tenant_id,
        }
        store = self._store

        def _put_edge() -> Any:
            return store.put_run_edge(
                pack.parent_run_id, pack.run_id, edge, ttl_s=pack.ttl
            )

        self._writer.enqueue(_put_edge)

        async def _close_remote() -> None:
            node = await self._store.get_run_node(pack.run_id)
            if node is None or node.get("finalState"):
                return
            node["finalState"] = "completed"
            node["endedAt"] = _now_iso()
            await self._store.put_run_node(pack.run_id, node, ttl_s=pack.ttl)

        self._writer.enqueue(_close_remote)
