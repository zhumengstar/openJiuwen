# coding: utf-8

"""准入记录与投影记录的进程内存储。

## 它们的边界写在前面，不藏在末尾

**本版是进程内的，明确不承诺跨重启与多副本一致性。** 这不是「还没来得及外置」，
是本版缓存端口缺少所需的原语：准入状态转换与投影顺序要求带条件更新、比较并写入、
或带租约的认领，而普通的读写做不到。上游同级详设在同一位置作了同样的登记，
并把持久化留给后续 DFX。

后果写清楚：**进程重启后准入记录丢失**，此时重复投递会创建出第二个 Task，
而第一个仍在存储里。缓解靠总线侧的投递去重（那一层不受本进程重启影响），
但两层的存活期不同，窗口存在。详设 §13 已登记。

## 为什么必须有界

无界的进程内表在长期运行下只增不减。同一个进程里的早到回调表早有 256 条上限与逐出
（`agent_runtime/adapters/outbound/remote/batch_runner.py` 的 `_EARLY_CALLBACK_CAPACITY`），
上游同类表亦然。**两张同类表一张有界一张无界，差的不是设计，是那一处没写。**

准入记录逐出最久未用的那条，其幂等保护失效——但那比进程被撑爆好，且对应的调用
早已结束。投影记录只逐出已发布的：未发布的投影承载了尚未送达的响应，逐出即丢失，
发布端停住时记录数可超过容量，照 Java 同类存储的行为。
"""
from __future__ import annotations

from collections import OrderedDict
from typing import Dict, List, Optional, Tuple

from agent_runtime.domain.bus.admission import (
    AdmissionKey,
    AdmissionOutcome,
    AdmissionRecord,
)
from agent_runtime.domain.bus.event_types import EventFamily
from agent_runtime.domain.bus.projection import (
    BusProjection,
    ProjectionSequence,
    advance_sequence,
    sequence_key,
)

#: 默认上限。取值与早到回调表同量级——它们的增长速率相当。
DEFAULT_CAPACITY = 4096


class InMemoryAdmissionStore:
    """准入记录的进程内存储，按最久未用逐出。"""

    def __init__(self, *, capacity: int = DEFAULT_CAPACITY) -> None:
        if capacity <= 0:
            raise ValueError(f"准入存储容量须为正数，实为 {capacity}")
        self._capacity = capacity
        self._rows: "OrderedDict[AdmissionKey, AdmissionRecord]" = OrderedDict()
        #: 「租户 + 任务标识」→ 幂等键。与 Redis 版的反向索引同一语义（上游
        #: `InMemoryBusTaskAdmissionStore` 的 `taskAdmissions`）：预留时只占空位，受理成功才改指。
        self._task_index: Dict[Tuple[str, str], AdmissionKey] = {}

    @property
    def size(self) -> int:
        return len(self._rows)

    async def reserve(
        self,
        key: AdmissionKey,
        *,
        task_id: str,
        family: EventFamily,
        correlation_id: str,
        request_digest: str,
        trace_id: str = "",
        request_id: "str | int | float | None" = None,
        source_service_id: str = "",
        target_service_id: str = "",
        route_handle: str = "",
    ) -> Tuple[AdmissionOutcome, AdmissionRecord]:
        existing = self._rows.get(key)
        if existing is not None:
            self._rows.move_to_end(key)
            # **复用时不换任务标识**：换了就等于建了第二个 Task，
            # 而调用方拿着第一次投影里的标识去查会查不到。
            #
            # **索引缺了就补一条，已有则不动**（上游 `reserve` 对返回的那条记录一律 `putIfAbsent`，含已存在的）：
            # 指向本 Task 的索引项会随持有它的记录被逐出而删掉，此后该 Task 的状态投影查不到记录、不再发；
            # 原调用方重投时借复用补回（待修清单 N66）。
            self._task_index.setdefault((key.tenant_id, existing.task_id), key)
            return existing.outcome_for(request_digest), existing

        record = AdmissionRecord(
            key=key,
            task_id=task_id,
            family=family,
            correlation_id=correlation_id,
            trace_id=trace_id,
            request_digest=request_digest,
            created_at=0.0,
            request_id=request_id,
            source_service_id=source_service_id,
            target_service_id=target_service_id,
            route_handle=route_handle,
        )
        self._rows[key] = record
        # **只占空位，不覆盖**（上游 `reserve` 的 `putIfAbsent`）：续接以被续接 Task 的标识
        # 预留，此处已有的索引指向原调用方的记录；续接在预留后失败时它必须仍指向那里。
        self._task_index.setdefault((key.tenant_id, task_id), key)
        self._evict()
        return AdmissionOutcome.CREATED, record

    async def admit(self, key: AdmissionKey, *, task_id: str = "") -> None:
        record = self._rows.get(key)
        if record is None:
            return
        admitted = record.admitted()
        if task_id and task_id != admitted.task_id:
            admitted = admitted.with_task_id(task_id)
        self._rows[key] = admitted
        self._rows.move_to_end(key)
        # **受理成功即改指**（上游 `markAdmitted` 的 `put`）。
        self._task_index[(key.tenant_id, admitted.task_id)] = key
        # 预留时的占位标识被校正成真标识后，占位那条索引项随即删掉：主表有容量上限而索引没有，
        # 留着它每建一个 Task 就多一条永不回收的项。
        #
        # **只删仍指向本键的那条**：续接以被续接 Task 的标识预留，占位标识就是那个 Task 的真标识，其索引指向
        # 原调用方的记录；续接受理时标识若被标准入口校正，不守这一条就把原调用方的索引删了（上游 `markAdmitted`
        # 从不删索引）。
        #
        # **与 Redis 版有意不同**：Redis 版不删占位索引，留到存活期结束——那里每个键自带过期，
        # 不会无界增长；进程内的索引没有过期，只能在这里回收。沿革见台账 NAR-0260。
        placeholder = (key.tenant_id, record.task_id)
        if record.task_id != admitted.task_id and self._task_index.get(placeholder) == key:
            del self._task_index[placeholder]

    async def reject(self, key: AdmissionKey, *, reason: str) -> None:
        record = self._rows.get(key)
        if record is not None:
            self._rows[key] = record.rejected(reason)
            self._rows.move_to_end(key)

    async def get(self, key: AdmissionKey) -> Optional[AdmissionRecord]:
        record = self._rows.get(key)
        if record is not None:
            self._rows.move_to_end(key)
        return record

    async def list_records(self, tenant_id: str, limit: int) -> List[AdmissionRecord]:
        """本租户的准入记录，最多 `limit` 条（上游 `InMemoryBusTaskAdmissionStore.list`）。"""
        if limit <= 0:
            raise ValueError(f"条数上限须为正数，实为 {limit}")
        return [record for key, record in self._rows.items() if key.tenant_id == tenant_id][:limit]

    async def find_by_task_id(
        self, tenant_id: str, task_id: str
    ) -> Optional[AdmissionRecord]:
        """按「租户 + 任务标识」反查，走反向索引。

        **不线性扫主表**：续接以被续接 Task 的标识预留，同一个任务标识上会有多条记录，
        扫描返回哪条取决于最久未用的次序——任何一次读都能改变它，于是投影时而发给
        原调用方、时而发给一次失败的续接。哪条记录代表这个 Task 由索引显式决定。
        """
        key = self._task_index.get((tenant_id, task_id))
        if key is None:
            return None
        return self._rows.get(key)

    def _evict(self) -> None:
        while len(self._rows) > self._capacity:
            evicted, record = self._rows.popitem(last=False)
            # 指向被逐出记录的索引项一并删，不留悬空项。
            index_key = (evicted.tenant_id, record.task_id)
            if self._task_index.get(index_key) == evicted:
                del self._task_index[index_key]


class InMemoryProjectionStore:
    """投影记录的进程内存储：落过哪些投影、哪些已发布（上游 `InMemoryBusResponseProjectionStore`）。

    **与准入记录分开**：一个 Task 会有多条投影，合并会让「这个 Task 受理过吗」
    与「这条投影发过吗」共用一条记录，而它们的生命周期不同。

    **投影记录有界**：已发布的记录到达容量上限后优先逐出，未发布的永不逐出（照
    Java `InMemoryBusResponseProjectionStore` 的行为）——逐出未发布的投影会丢失
    尚未送达的响应，而 ACK 已回给了请求方，重试也无法恢复。发布端停住时记录数
    可超过 `capacity`。
    **次序状态无界**：与上游 Java 一致，不做容量淘汰——淘汰会丢失 ACCEPTED 事实，
    导致后续 TERMINAL 被次序约束拒绝。
    """

    def __init__(self, *, capacity: int = DEFAULT_CAPACITY) -> None:
        if capacity <= 0:
            raise ValueError(f"投影存储容量须为正数，实为 {capacity}")
        self._capacity = capacity
        #: 「租户 + 事件标识」→（投影，是否已发布）。
        self._rows: "OrderedDict[Tuple[str, str], Tuple[BusProjection, bool]]" = OrderedDict()
        #: 「租户 + 任务 + correlation」→ 已落投影的次序状态（待修清单 N102）。
        #: 上游 Java 用普通 ConcurrentHashMap、无容量限制；与记录表不同，
        #: 序列事实在 TERMINAL 落盘前必须保留，淘汰会丢失 ACCEPTED 事实导致
        #: 后续 TERMINAL 被次序约束拒绝。
        self._sequences: "Dict[Tuple[str, str, str], ProjectionSequence]" = {}

    @property
    def size(self) -> int:
        return len(self._rows)

    async def append(self, projection: BusProjection) -> bool:
        """落记录；次序不对抛 `ProjectionOrderViolation`、不落（上游 `append` 里的 `enforceOrder`）。"""
        key = (projection.tenant_id, projection.event_id)
        if key in self._rows:
            self._rows.move_to_end(key)
            return False
        seq_key = sequence_key(projection)
        if seq_key is not None:
            self._sequences[seq_key] = advance_sequence(
                self._sequences.get(seq_key, ProjectionSequence()), projection
            )
        self._rows[key] = (projection, False)
        self._evict_rows()
        return True

    async def is_published(self, tenant_id: str, event_id: str) -> bool:
        row = self._rows.get((tenant_id, event_id))
        return row is not None and row[1]

    async def mark_published(self, tenant_id: str, event_id: str) -> None:
        key = (tenant_id, event_id)
        row = self._rows.get(key)
        if row is None:
            # 上游同：没落过记录的投影不能标记（`markPublished` 抛 `projection does not exist`）。
            raise ValueError(f"投影记录不存在：租户={tenant_id!r} 事件={event_id!r}")
        self._rows[key] = (row[0], True)

    async def pending(self, tenant_id: str, limit: int) -> List[BusProjection]:
        if limit <= 0:
            raise ValueError(f"条数上限须为正数，实为 {limit}")
        rows = [p for (tenant, _), (p, published) in self._rows.items() if tenant == tenant_id and not published]
        return sorted(rows, key=lambda p: p.occurred_at)[:limit]

    def _evict_rows(self) -> None:
        while len(self._rows) > self._capacity:
            victim = None
            for key, (_, published) in self._rows.items():
                if published:
                    victim = key
                    break
            if victim is None:
                break
            del self._rows[victim]
