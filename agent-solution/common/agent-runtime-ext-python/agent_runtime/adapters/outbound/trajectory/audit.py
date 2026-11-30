# coding: utf-8

"""审计快照与关键决策证据（DFX-001 批二）。

## 两件分工

- `AuditSnapshotStore`：多轮审计快照——每轮一条、append-only、按 seq 回放。
  轮次界定与执行树同一观察点（`RunTreeTaskStoreDecorator` 的开轮/闭轮回调）；
  **seq 开轮即预占**（`TrajectoryStore.claim_snapshot_seq` 单命令原子），
  闭轮时填充记录本体（`put_snapshot` 只填预占槽位，不覆写既有记录）。
- `AuditEventCollector`：五类关键决策证据——version-scope DFX-001 的 MUST：
  安全决策、不可逆工具调用、审批决策、跨边界交接、生命周期迁移。

## 五类决策点的挂点（逐一点名，事件源闭环）

| 决策类型 | 观察点 | 记录内容 |
|---|---|---|
| 安全决策 | 由调用方显式上报（`record_security_decision`——回调鉴权/URL 校验两侧调用点） | decision（allow/deny）、resource、reason、tenant、traceId |
| 不可逆工具调用 | 由轨迹 rail 的 `after_tool_call` 上报（`record_tool_call`） | toolName、args 摘要、耗时、成败 |
| 审批决策 | 轮次闭轮态为 input-required（发起）与开轮 seq>1（恢复） | 审批点摘要、发起/恢复时间、run_id |
| 跨边界交接 | 影子 Task save（`RunTreeTaskStoreDecorator` 的边采集点） | delegation 四元组（源 run、目标 agent、目标 run、toolCallId） |
| 生命周期迁移 | 轮次闭轮（终态） | fromState→toState、时间、run_id |

## 在途轮次上下文按 task_id 键控（不是 conversation_id）

一轮执行属于一个 Task（run_id={taskId}#{roundSeq}）；会话只是它的归属桶。
同一会话下两个 Task 并发开轮是合法形态（A2A 多任务会话）——按会话键控时
后一次 `on_round_open` 会原位覆盖前一次未闭轮的上下文，前者整轮的工具调用/
委托证据凭空消失。故内存面按 task_id 键控；会话键只用于两处：快照/决策的
存储桶（key 空间按会话归集）与显式上报面的兜底反查（`record_tool_call`
优先按 rail 透传的 task_id 直查，缺失时才退回该会话**最近开轮**的在途
轮次——单任务会话即唯一命中，语义不变）。

## 热路径说明

节点/边/快照/决策的写入经 `AsyncTrajectoryWriter` 入队，但 **seq 预占是
热路径上的同步段**（有界等待，默认 2s；内部为 hint 读 + ≤3 次 SETNX，
hint 全撞才回落槽位前缀扫描，latest 索引 best-effort 写）——后续所有
记录都按预占到的 seq 落键，它不同步拿到就无处可挂。超时/失败按预占失败
降级（丢弃本轮 + WARN），绝不影响执行。**与 Java 的形态差异如实登记**：
Java 侧 latest 指针推进是异步的，本侧为同步段内的 best-effort 写（该值
不参与正确性，仅供跨租户存在性判定扫描与非权威 hint）。
"""
from __future__ import annotations

import logging
from datetime import datetime, timezone
from typing import Any, Optional

from agent_runtime.adapters.trajectory_context import get_carrier

_logger = logging.getLogger(__name__)

_SUMMARY_LIMIT = 512


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _summarize(value: Any) -> str:
    text = value if isinstance(value, str) else repr(value)
    return text[:_SUMMARY_LIMIT]


class AuditEventCollector:
    """五类决策证据的汇聚点（写经 AsyncTrajectoryWriter 入队）。

    轮次上下文按 task_id 键控（模块说明）；决策记录挂到会话桶的轮次 key 空间
    （`runtime:audit-dec:{tenant}:{conv}:{seq}:{dseq}`）。
    """

    def __init__(self, store: Any, writer: Any, *, ttl_s: int = 604800,
                 memory_capacity: int = 4096, claim_timeout_s: float = 2.0) -> None:
        self._store = store
        self._writer = writer
        self._ttl_s = ttl_s
        #: W4：seq 预占的有界等待——它在 save 热路径上同步等待（hint 读 +
        #: ≤3 次 SETNX，hint 全撞才扫描兜底），Redis 慢/挂时无界等待会把
        #: 任务保存一起拖住。超时按预占失败处理（丢弃本轮 + WARN，与竞争
        #: 超限同一条降级路径）。
        self._claim_timeout_s = claim_timeout_s
        # W2：内存面有界——会话数随部署时长单调增长，无界字典是内存泄漏形态。
        # OrderedDict 逐出最旧；轮次上下文被逐出的代价只是该轮闭轮时快照缺失
        # （WARN 降级），与 Redis 故障同级，不影响执行。
        from collections import OrderedDict

        self._rounds: "OrderedDict[str, dict]" = OrderedDict()  # task_id → 轮次上下文
        self._decision_seqs: "OrderedDict[str, int]" = OrderedDict()  # 会话桶 → 当前 dseq
        self._memory_capacity = memory_capacity

    # ── 轮次生命周期（由 RunTreeTaskStoreDecorator 回调）──
    async def on_round_open(self, *, task_id: str, run_id: str, round_seq: int,
                            conversation_id: str, tenant_id: str, trace_id: str) -> None:
        import asyncio  # noqa: PLC0415

        conv = conversation_id or task_id
        try:
            seq = await asyncio.wait_for(
                self._store.claim_snapshot_seq(
                    tenant_id or "_", conv, ttl_s=self._ttl_s
                ),
                timeout=self._claim_timeout_s,
            )
        except asyncio.TimeoutError:
            _logger.warning(
                "快照 seq 预占有界等待超时（%ss，%s/%s）——本轮快照丢弃",
                self._claim_timeout_s, tenant_id, conversation_id,
            )
            return
        if seq <= 0:
            return
        self._bound_put(self._rounds, task_id, {
            "seq": seq, "runId": run_id, "round_seq": round_seq,
            "tenantId": tenant_id, "traceId": trace_id,
            "conversationId": conv,
            "startedAt": _now_iso(),
            "tool_calls": [], "delegations": [],
        })
        if round_seq > 1:
            # 审批恢复（续轮=新一轮执行）
            self._put_decision(conv, {
                "type": "approval",
                "action": "resume",
                "at": _now_iso(),
                "runId": run_id,
                "traceId": trace_id,
            }, tenant_id=tenant_id, seq=seq)

    async def on_round_close(self, *, task_id: str, run_id: str, round_seq: int,
                             final_state: str) -> None:
        round_ctx = self._rounds.pop(task_id, None)
        if round_ctx is None:
            # 放弃必须可观测（全仓降级路径的同一纪律）——常见成因：开轮时 seq
            # 预占失败降级、内存面逐出、进程重启（内存态不持久）。
            _logger.warning(
                "闭轮时在途轮次上下文缺失（task=%s, run=%s）——本轮审计快照放弃",
                task_id, run_id,
            )
            return
        conv_key = round_ctx["conversationId"]
        carrier = get_carrier()
        # 快照字段形态按设计 §5.3：camelCase（与 Java 批二跨端可读）。
        snapshot = {
            "seq": round_ctx["seq"],
            "runId": run_id,
            "traceId": round_ctx.get("traceId", ""),
            "traceDegraded": bool(carrier.degraded) if carrier is not None else False,
            "startedAt": round_ctx["startedAt"],
            "endedAt": _now_iso(),
            "finalState": final_state,
            "toolCalls": round_ctx["tool_calls"],
            "delegations": round_ctx["delegations"],
            "userQuery": "",
            "agentAnswer": "",
            "tenantId": round_ctx.get("tenantId", ""),
        }
        ttl = self._ttl_s
        self._writer.enqueue(
            lambda: self._store.put_snapshot(
                round_ctx.get("tenantId", "") or "_", conv_key,
                round_ctx["seq"], snapshot, ttl_s=ttl,
            )
        )
        # 生命周期迁移决策。**seq 显式取自已捕获的 round_ctx**——round_ctx 已在本
        # 方法开头 pop 出 `_rounds`，让 `_put_decision` 内部取序会恒得 0，
        # lifecycle/approval-initiate 两类决策就落到错的 seq 0 键位。沿革见台账 NAR-0425。
        self._put_decision(conv_key, {
            "type": "lifecycle",
            "from_state": "working",
            "to_state": final_state,
            "at": _now_iso(),
            "runId": run_id,
        }, tenant_id=round_ctx.get("tenantId", ""), seq=round_ctx["seq"])
        if final_state == "input-required":
            # 审批发起
            self._put_decision(conv_key, {
                "type": "approval",
                "action": "initiate",
                "at": _now_iso(),
                "runId": run_id,
            }, tenant_id=round_ctx.get("tenantId", ""), seq=round_ctx["seq"])

    # ── 跨边界交接（由影子边采集点回调）──
    async def on_cross_boundary(self, *, parent_run_id: str, run_id: str, edge: dict) -> None:
        parent_task_id = parent_run_id.split("#", 1)[0]
        round_ctx = self._rounds.get(parent_task_id)
        conv_key = round_ctx["conversationId"] if round_ctx is not None else parent_task_id
        if round_ctx is not None:
            round_ctx["delegations"].append({
                "agentName": edge.get("agentName", ""),
                "remoteRunId": run_id,
                # 边记录不写 resultCategory（影子快照无此数据源，不虚报）——
                # 读到即空串；保留该键是为快照契约（§5.3 delegations 四元组）留位。
                "resultCategory": edge.get("resultCategory", ""),
            })
        self._put_decision(conv_key, {
            "type": "cross_boundary",
            "from_run_id": parent_run_id,
            "to_agent": edge.get("agentName", ""),
            "to_run_id": run_id,
            "toolCallId": edge.get("toolCallId", ""),
            "at": _now_iso(),
        }, tenant_id=edge.get("tenantId", ""),
         seq=round_ctx["seq"] if round_ctx is not None else None)

    # ── 显式上报面（安全决策与不可逆工具）──
    def record_security_decision(self, *, conversation_id: str, decision: str,
                                 resource: str, reason: str = "",
                                 tenant_id: str = "") -> None:
        """安全决策上报（回调鉴权 allow/deny、回调 URL 校验拒绝等调用点）。"""
        carrier = get_carrier()
        self._put_decision(conversation_id, {
            "type": "security",
            "decision": decision,
            "resource": resource,
            "reason": _summarize(reason),
            "tenantId": tenant_id,
            "traceId": carrier.trace_id if carrier is not None else "",
            "at": _now_iso(),
        }, tenant_id=tenant_id)

    def record_tool_call(self, *, conversation_id: str, tool_name: str,
                         args_summary: str = "", elapsed_ms: int = 0,
                         success: bool = True, error: str = "",
                         task_id: str = "") -> None:
        """不可逆工具调用上报（轨迹 rail 的 after_tool_call 调用点）。

        **归属判据 task_id 优先**：rail 按请求绑定、持有本请求的 task_id——
        同会话多 Task 并发在途时，「该会话最近开轮」的启发式会把较早开轮
        Task 的工具调用错记到较晚开轮 Task 名下（复核轮实证）；task_id
        缺失才退回启发式（单任务会话语义不变）。tenant_id 随轮次上下文
        传出——遗漏时决策落空租户哨兵桶，与快照分桶（评审二轮实证）。

        **归属校验（防伪造归属）**：task_id 直查命中时先比对轮次上下文的
        会话标识与本次上报的会话——不符即拒判（WARN）并退回会话启发式。
        task→会话的绑定是服务端建立的，客户端捏造的 task_id 不能据此把
        证据挂到别会话的轮次名下（自动化安全评审 MEDIUM 的闭环）。
        """
        round_ctx = None
        if task_id:
            candidate = self._rounds.get(task_id)
            if candidate is not None:
                if candidate.get("conversationId") == conversation_id:
                    round_ctx = candidate
                else:
                    _logger.warning(
                        "工具上报归属拒判：task %s 属会话 %s，上报会话 %s——退回会话启发式",
                        task_id, candidate.get("conversationId"), conversation_id,
                    )
        if round_ctx is None:
            round_ctx = self._latest_round_of(conversation_id)
        if round_ctx is not None:
            round_ctx["tool_calls"].append({
                "name": tool_name, "status": "ok" if success else "error",
                "elapsedMs": elapsed_ms,
            })
        self._put_decision(conversation_id, {
            "type": "irreversible_tool",
            "tool_name": tool_name,
            "args_summary": _summarize(args_summary),
            "elapsed_ms": elapsed_ms,
            "success": success,
            "error": _summarize(error) if error else "",
            "at": _now_iso(),
        }, tenant_id=round_ctx.get("tenantId", "") if round_ctx is not None else "",
         # **seq 必须随已归属的轮次上下文显式传出**——不传则 _put_decision
         # 内部按「该会话最近开轮」重算，快照侧按 task_id 归对了、落盘的
         # 决策键却挂到另一 Task 的 seq 名下（复核三轮实证，对照写法见
         # on_round_close 的显式传 seq）。
         seq=round_ctx["seq"] if round_ctx is not None else None)

    # ── 内部 ──
    def _bound_put(self, table: Any, key: str, value: Any) -> None:
        """有界写入（W2）：满容量逐出最旧；既有键原位更新并置新。"""
        if key in table:
            table[key] = value
            table.move_to_end(key)
            return
        while len(table) >= self._memory_capacity:
            evicted, _ = table.popitem(last=False)
            _logger.warning("审计内存面已满（%d），逐出最旧条目（%s）",
                            self._memory_capacity, evicted)
        table[key] = value

    def _latest_round_of(self, conversation_id: str) -> Optional[dict]:
        """该会话最近开轮的在途轮次上下文（显式上报面的归属反查）。"""
        for ctx in reversed(list(self._rounds.values())):
            if ctx.get("conversationId") == conversation_id:
                return ctx
        return None

    def _put_decision(self, conversation_id: str, record: dict, *,
                      tenant_id: str = "", seq: Optional[int] = None) -> None:
        if self._writer is None:
            return
        if seq is None:
            # 轮次上下文在时取本轮 seq；不在（显式上报面/闭轮后）为 0。
            # 闭轮路径的调用方必须显式传 seq——round_ctx 已 pop，取序恒得 0（N1）。
            round_ctx = self._latest_round_of(conversation_id) or {}
            seq = int(round_ctx.get("seq") or 0)
        dseq = self._decision_seqs.get(conversation_id, 0) + 1
        self._bound_put(self._decision_seqs, conversation_id, dseq)
        payload = dict(record)
        payload.setdefault("tenantId", tenant_id)
        ttl = self._ttl_s

        async def _write() -> None:
            landed = await self._store.put_decision(
                tenant_id or "_", conversation_id, seq, dseq, payload, ttl_s=ttl,
            )
            # **计数器随落盘结果回正**（顺移/扫描恢复后的真实值）——不学的话
            # 恢复路径是粘性的：此后每条决策都重撞窗口再重扫（复核三轮实证）。
            # 写队列单线程顺序执行，此处无并发。回正同样走 `_bound_put`——
            # 直接下标赋值会绕过有界内存面的 LRU 位次纪律（复核四轮收口）。
            if landed:
                self._bound_put(self._decision_seqs, conversation_id, max(
                    self._decision_seqs.get(conversation_id, 0), landed
                ))

        self._writer.enqueue(_write)


#: AuditSnapshotStore 即 collector 的轮次存储面——合并进 AuditEventCollector
#:（快照的 seq 预占/填充/回放全在 `TrajectoryStore` 端口上，
#: 查询端点直接消费端口，无需再包一层）。
