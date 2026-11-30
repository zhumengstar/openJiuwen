# coding: utf-8

"""执行树与审计快照的存储端口（DFX-001 批二，洋葱内圈，零框架依赖）。

`ports/__init__.py` 早已给 `TrajectorySink` 留名（"当前切片仅骨架"）——
本文件是它的落地形态。

## 为什么另立语义端口而不是直用 `RuntimeRedisClient`

命令端口是 bytes I/O（get/set/setnx/scan），键的选取、序列化、TTL 取值
明确不属于它（`ports/cache.py` 的模块说明）。执行树/审计快照的读写带着 key 空间
约定与 JSON 编码，是业务语义——照搬 `SessionRequestStore` 的
「语义端口架在命令端口之上」范式（`ports/session.py` 的同名类）。

**方法面只声明消费方需要什么**，不是把实现的全貌照抄一遍：
批二的消费方是写入侧（TaskStore 装饰器、审计收集器）与只读查询端点两侧。

## 故障隔离

实现方任何失败（Redis 不可达/序列化失败）只记 WARN 并降级——
轨迹与审计记录的缺失绝不影响 Agent 执行。
"""
from __future__ import annotations

from typing import Optional, Protocol, runtime_checkable


@runtime_checkable
class TrajectoryStore(Protocol):
    """执行树与审计快照的读写面。"""

    # ── 执行树节点与边 ──
    async def put_run_node(self, run_id: str, node: dict, *, ttl_s: int) -> None:
        """写入执行树节点（幂等覆盖——轮次收尾时更新同一节点）。

        node 字段（camelCase，对齐 Java 实现跨端可读）：parentRunId/kind/startedAt/endedAt/finalState/traceId/tenantId/conversationId。
        """
        ...

    async def put_run_node_if_absent(self, run_id: str, node: dict, *, ttl_s: int) -> bool:
        """节点不存在才写入（**必须以单命令原子完成**，如 setnx）；返回是否写入。

        「开轮首写赢」语义的正确形态——`SessionRequestStore.put_request_if_absent`
        的同款端口约束。GET 判空再 SET 的两步式在并发下双写覆证据，不得使用。
        """
        ...

    async def get_run_node(self, run_id: str) -> Optional[dict]:
        """按 run_id 读节点；不存在返回 None（不伪造）。"""
        ...

    async def put_run_edge(self, parent_run_id: str, run_id: str, edge: dict, *, ttl_s: int) -> None:
        """写入委托边（parent_run_id → run_id）。

        edge 字段（camelCase）：toolCallId/agentName/state/resultCategory。
        """
        ...

    async def index_run(self, run_id: str, *, trace_id: str, parent_run_id: str,
                        conversation_id: str, ttl_s: int) -> None:
        """写节点的三类索引（按链路/按父/按会话）。值空，供前缀扫描。"""
        ...

    async def list_runs_by_trace(self, trace_id: str) -> list[dict]:
        """按 trace_id 重建执行树（节点+边列表）；无结果返回空列表。"""
        ...

    # ── 审计快照（append-only） ──
    async def claim_snapshot_seq(self, tenant_id: str, conversation_id: str, *, ttl_s: int) -> int:
        """开轮即预占一个快照序号（返回分配到的 seq，从 1 递增）。

        实现的正确性由**槽位 SETNX 仲裁**（单命令原子）；latest 索引值只作
        非权威 hint 先行（O(1) 常见路径），hint 全撞才回落槽位扫描兜底。
        并发竞争时由实现有界重试（≤3 次/段），仍失败返回 0——调用方丢弃
        本轮并 WARN。
        """
        ...

    async def put_snapshot(self, tenant_id: str, conversation_id: str, seq: int,
                           snapshot: dict, *, ttl_s: int) -> None:
        """闭轮时填充快照记录本体（append-only：同 seq 不覆写——覆写即缺陷）。

        **未预占槽位的写入是允许的**：seq 预占失败（竞争超限/Redis 抖动/有界等待
        超时）时调用方按设计丢弃本轮，但实现不得把「槽位未经 setnx 预占」本身
        判为非法——append-only 的边界只有一条：**不得覆写非占位记录**。
        允许未预占写入是降级路径下的兜底（预占丢、闭轮补），不是常态。
        """
        ...

    async def list_snapshots(self, tenant_id: str, conversation_id: str) -> list[dict]:
        """按租户+会话回放快照（按 seq 排序；缺洞显式标记，不静默跳过）。

        租户不匹配返回空列表（调用方据此拒绝，不泄露他租户记录）。
        """
        ...

    async def audit_conversation_exists(self, conversation_id: str, *,
                                        exclude_tenant: str = "") -> bool:
        """该会话是否在**其他租户**下留有审计记录（跨租户存在性判定）。

        查询端点据此区分「会话不存在」（200 空）与「会话在他租户下」（403）——
        只回存在性布尔，不回任何记录内容（不泄露他租户数据本身）。
        """
        ...

    # ── 决策记录 ──
    async def put_decision(self, tenant_id: str, conversation_id: str, seq: int,
                           decision_seq: int, record: dict, *, ttl_s: int) -> Optional[int]:
        """写一条决策记录（五类决策点；**append-only**——目标键已存在不得覆写，
        实现侧顺移下一个空位，与快照「不得覆写非占位记录」同一条边界）。

        返回实际落盘的 decision_seq（丢弃返回 None）——调用侧的计数是进程
        内存值，与落盘脱节时靠返回值回正，否则恢复路径粘性（每次都重撞
        再重扫）。
        """
        ...

    # ── 会话重置清理 ──
    async def clear_conversation(self, conversation_id: str) -> None:
        """按反向索引清理该会话的节点/边/快照/决策/索引（手动清理能力）。

        **不挂自动调用点**（DRB 裁定：TTL 惰性清理，append-only 留证优先）——
        本方法供运维侧显式调用，装配层不得把它挂进 `reset_conversation`。沿革见台账 NAR-0708。
        """
        ...
