# coding: utf-8

"""投影事件：把 Task 状态翻译成总线响应事件的产物。

**投影只读，不写。** 它观察 Task 状态，不改写状态机——状态机归 a2a-sdk。
投影一旦能写状态，总线就成了第二个状态所有者，而权威
`Technical-AF/docs/develop/02-features/`CL-5fe539dfef59``
要的是同一个控制面。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping, Optional, Tuple

from agent_runtime.domain.bus.event_types import (
    EventFamily,
    ProjectionKind,
    projection_name,
)

#: 必须携带任务标识的五类（上游 §3.3 的字段表逐条）。
_TASK_ID_REQUIRED = frozenset(
    {
        ProjectionKind.ACCEPTED,
        ProjectionKind.RESPONSE,
        ProjectionKind.INPUT_REQUIRED,
        ProjectionKind.STREAM_READY,
        ProjectionKind.TERMINAL,
    }
)

#: 载荷里出现即判为流内容的键。**不得经总线发布**（`CL-81c3af3d3494`）——
#: 实时流由 A2A SSE 承载，总线上只有「流可订阅了」这个事实。
_STREAM_FLAVOURED_KEYS = frozenset({"chunks", "chunk", "delta", "sse", "frames", "event"})


@dataclass(frozen=True)
class BusProjection:
    """一条出站投影事件。"""

    kind: ProjectionKind
    family: EventFamily
    tenant_id: str
    event_id: str
    causation_message_id: str
    correlation_id: str
    trace_id: str
    occurred_at: float
    task_id: str = ""
    stream_ref: str = ""
    error_code: str = ""
    retryable: bool = False
    inline_payload: Optional[Mapping[str, Any]] = field(default=None)

    def __post_init__(self) -> None:
        if self.kind is ProjectionKind.REJECTED and self.task_id:
            raise ValueError(
                "拒绝投影不得携带任务标识——它表达「未创建 Task」，"
                "带上标识会让调用方去查一个不存在的 Task"
            )
        if self.kind in _TASK_ID_REQUIRED and not self.task_id:
            raise ValueError(f"{self.kind.value} 投影必须携带任务标识")
        if self.kind is ProjectionKind.STREAM_READY and not self.stream_ref:
            raise ValueError("流准备投影必须携带流引用")
        if self.inline_payload:
            leaked = _STREAM_FLAVOURED_KEYS & set(self.inline_payload)
            if leaked:
                raise ValueError(
                    f"投影载荷里出现流内容键 {sorted(leaked)}——"
                    "逐字流块与 SSE 帧不得经总线发布，实时流由 A2A SSE 承载"
                )

    @property
    def event_type(self) -> str:
        """wire 上的事件名，由类别与来源族拼出。"""
        return projection_name(self.kind, self.family)

    # 以下两个字段排在方法之后，仍是数据类字段（待修清单 N102 新增）。
    #: Task 状态修订号（状态投影器按快照时间戳取）；用例层自己发的投影为 0（上游 `ProjectionFact` 的 revision 同）。
    revision: int = 0
    #: 响应投影答的是哪类入站事件（上游 `projectResponse` 的 `data.operation`）。查询答复不推进 Task 的
    #: 投影次序，顺序约束据它豁免。
    operation: str = ""
    #: 回应的路由事实（上游 `BusResponseProjection` 的 `sourceServiceId`、`targetServiceId`、`routeHandle`、
    #: `idempotencyKey`）：来源是本 runtime、目标是发来请求的那一方，发布端据它把回应送回调用方（待修清单 N110）。
    source_service_id: str = ""
    target_service_id: str = ""
    route_handle: str = ""
    idempotency_key: str = ""


class ProjectionOrderViolation(ValueError):
    """
    投影次序违规：终态之后又来非终态、未受理先来等待输入或终态、修订号不增
    （上游 ``enforceOrder`` 抛的 ``IllegalStateException``）。
    """


@dataclass(frozen=True)
class ProjectionSequence:
    """同一「租户 + 任务 + correlation」下已落投影的次序状态（上游 `InMemoryBusResponseProjectionStore.Sequence`）。"""

    accepted: bool = False
    terminal: bool = False
    revision: int = 0


def sequence_key(projection: BusProjection) -> Optional[Tuple[str, str, str]]:
    """这条投影受哪条次序约束；不受约束返回 `None`（没有任务标识，或是查询答复）。

    查询答复描述已落盘的 Task，不推进创建那条生命周期（上游 `isTaskQueryResponse` 只豁免两类查询事件）。
    """
    from agent_runtime.domain.bus.event_types import (
        InboundEventType,  # noqa: PLC0415  保住既有豁免行号
    )

    if not projection.task_id:
        return None
    queries = (
        InboundEventType.CLIENT_INVOCATION_QUERY_REQUESTED.value,
        InboundEventType.A2A_CALL_QUERY_REQUESTED.value,
    )
    if projection.kind is ProjectionKind.RESPONSE and projection.operation in queries:
        return None
    return (projection.tenant_id, projection.task_id, projection.correlation_id)


def advance_sequence(sequence: ProjectionSequence, projection: BusProjection) -> ProjectionSequence:
    """按上游 `enforceOrder` 判这条投影能否落在这个次序之后，能则返回新次序，不能抛 `ProjectionOrderViolation`。

    照上游：终态之后只许再来终态；等待输入与终态须先有接受；修订号为正时须严格递增。

    严格对齐 Java，保留终态后复用补发被拒的已知问题（用户裁定）。
    查询答复由 `sequence_key` 豁免；接受与普通响应没有豁免。沿革见台账 NAR-0639。
    """
    kind = projection.kind
    if sequence.terminal and kind is not ProjectionKind.TERMINAL:
        raise ProjectionOrderViolation("projection after TERMINAL is not allowed")
    if kind in (ProjectionKind.INPUT_REQUIRED, ProjectionKind.TERMINAL) and not sequence.accepted:
        raise ProjectionOrderViolation(f"{kind.value} requires ACCEPTED first")
    if 0 < projection.revision <= sequence.revision:
        raise ProjectionOrderViolation("projection revision must increase")
    return ProjectionSequence(
        accepted=sequence.accepted or kind is ProjectionKind.ACCEPTED,
        terminal=sequence.terminal or kind is ProjectionKind.TERMINAL,
        revision=projection.revision if projection.revision > 0 else sequence.revision,
    )
