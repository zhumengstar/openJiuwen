"""轨迹查询接口的响应模型。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, ConfigDict

# 列表/详情共用字段，避免返回 tags、attributes 等大字段
TRACE_COLUMNS: tuple[str, ...] = (
    "trace_id",
    "project_id",
    "workspace_id",
    "agent_id",
    "agent_version",
    "session_id",
    "status",
    "start_time",
    "end_time",
    "duration_ms",
    "span_count",
    "input_tokens",
    "output_tokens",
    "cost",
)


class TraceOut(BaseModel):
    """一条 trace 的对外视图。"""

    model_config = ConfigDict(extra="ignore")

    trace_id: str
    project_id: str
    workspace_id: str = "default"
    agent_id: str = ""
    agent_version: str = ""
    session_id: str | None = None
    status: str
    start_time: datetime
    end_time: datetime | None = None
    duration_ms: float = 0.0
    span_count: int = 0
    input_tokens: int = 0
    output_tokens: int = 0
    cost: float = 0.0
