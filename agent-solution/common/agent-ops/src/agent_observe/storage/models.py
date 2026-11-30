"""平台存储模型：显式携带 project_id，落库前统一序列化。

模型即 schema 契约：表名由 ClassVar table 声明，列即字段顺序。
"""

from __future__ import annotations

import json
from datetime import datetime
from enum import Enum
from typing import Annotated, Any, ClassVar, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field

from ..common.errors import ErrorCode, ObserveError
from ..common.timeutil import Granularity, to_utc, utc_now

UtcDateTime = Annotated[datetime, AfterValidator(to_utc)]


class RowModel(BaseModel):
    """一行平台数据的基类。"""

    model_config = ConfigDict(extra="forbid", frozen=True)

    table: ClassVar[str] = ""

    @classmethod
    def columns(cls) -> tuple[str, ...]:
        return tuple(cls.model_fields)

    @classmethod
    def table_name(cls) -> str:
        if not cls.table:
            raise ObserveError(
                ErrorCode.MODEL_INVALID,
                f"{cls.__name__} 未声明 table",
            )
        return cls.table

    def to_row(self) -> dict[str, Any]:
        row: dict[str, Any] = {}
        for name in self.columns():
            value = getattr(self, name)
            if isinstance(value, Enum):
                value = value.value
            elif isinstance(value, (dict, list)):
                value = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
            row[name] = value
        return row


class TraceRecord(RowModel):
    """一次完整 Agent 执行（trace）。"""

    table: ClassVar[str] = "traces"

    trace_id: str
    project_id: str
    workspace_id: str = "default"
    agent_id: str = ""
    agent_version: str = ""
    session_id: str | None = None
    user_ref: str | None = None
    status: Literal["ok", "error", "running"] = "ok"
    start_time: UtcDateTime
    end_time: UtcDateTime | None = None
    duration_ms: float = Field(default=0.0, ge=0)
    span_count: int = Field(default=0, ge=0)
    input_tokens: int = Field(default=0, ge=0)
    output_tokens: int = Field(default=0, ge=0)
    cost: float = Field(default=0.0, ge=0)
    input_ref: str | None = None
    output_ref: str | None = None
    pipeline_version: str = ""
    tags: dict[str, str] = Field(default_factory=dict)
    attributes: dict[str, Any] = Field(default_factory=dict)
    created_at: UtcDateTime = Field(default_factory=utc_now)


class SpanRecord(RowModel):
    """trace 内的一个执行片段（LLM 调用 / 工具调用 / 检索等）。"""

    table: ClassVar[str] = "spans"

    trace_id: str
    span_id: str
    project_id: str
    workspace_id: str = "default"
    parent_span_id: str | None = None
    name: str
    kind: Literal["llm", "tool", "agent", "retrieval", "other"] = "other"
    status: Literal["ok", "error"] = "ok"
    model: str = ""
    start_time: UtcDateTime
    end_time: UtcDateTime | None = None
    duration_ms: float = Field(default=0.0, ge=0)
    input_tokens: int = Field(default=0, ge=0)
    output_tokens: int = Field(default=0, ge=0)
    cost: float = Field(default=0.0, ge=0)
    attributes: dict[str, Any] = Field(default_factory=dict)
    created_at: UtcDateTime = Field(default_factory=utc_now)


class EventRecord(RowModel):
    """trace / span 上的离散事件。"""

    table: ClassVar[str] = "events"

    project_id: str
    trace_id: str
    span_id: str | None = None
    name: str
    level: Literal["debug", "info", "warn", "error"] = "info"
    payload: dict[str, Any] = Field(default_factory=dict)
    timestamp: UtcDateTime = Field(default_factory=utc_now)
    created_at: UtcDateTime = Field(default_factory=utc_now)


class MetricPoint(RowModel):
    """指标时序点：一个时间窗口 + 一组维度上的聚合值。"""

    table: ClassVar[str] = "metric_points"

    project_id: str
    metric: str
    granularity: Granularity
    window_start: UtcDateTime
    window_end: UtcDateTime
    dims: dict[str, str] = Field(default_factory=dict)
    value: float
    unit: str = ""
    created_at: UtcDateTime = Field(default_factory=utc_now)


class EvalSample(RowModel):
    """评估样本：输入、期望输出与元数据。"""

    table: ClassVar[str] = "eval_samples"

    sample_id: str
    project_id: str
    dataset_id: str
    trace_id: str | None = None
    input_ref: str = ""
    expected_ref: str = ""
    metadata: dict[str, Any] = Field(default_factory=dict)
    created_at: UtcDateTime = Field(default_factory=utc_now)


class ScoreRecord(RowModel):
    """评估得分。"""

    table: ClassVar[str] = "scores"

    score_id: str
    project_id: str
    trace_id: str
    span_id: str | None = None
    eval_run_id: str = ""
    evaluator: str
    score: float
    label: str = ""
    rationale: str = ""
    created_at: UtcDateTime = Field(default_factory=utc_now)


__all__ = [
    "EvalSample",
    "EventRecord",
    "Granularity",
    "MetricPoint",
    "RowModel",
    "ScoreRecord",
    "SpanRecord",
    "TraceRecord",
    "UtcDateTime",
]
