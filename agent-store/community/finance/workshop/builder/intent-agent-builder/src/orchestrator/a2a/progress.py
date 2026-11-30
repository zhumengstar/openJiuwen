"""下游流式进度包装透传（FEAT-003 / T004，VER-004）。

语义（L1 §3.4/§3.5 + 行为确认③）：下游专业 Agent 的流式 A2A 事件先回
Orchestrator，包装**阶段 + 目标 Agent + 状态**标识后经会话式入口
（AgentApp ``/query`` SSE）透传给 WebUI——如实透传、不节流、不聚合裁剪；
技术失败不伪装为业务成功（状态原样映射，文本只脱敏不改写语义）。
"""

from __future__ import annotations

from finance_builder_base.contracts import (
    ContractModel,
    sanitize_public_text,
)
from pydantic import Field

from orchestrator.a2a.client import DownstreamEvent, DownstreamState

#: 进度文本摘录上限（脱敏后的用户可读摘录，不是节流）。
_PROGRESS_TEXT_LIMIT = 300


class ProgressEvent(ContractModel):
    """对用户可见的聚合进度事件：当前阶段 + 目标 Agent + 五态状态。"""

    stage: str = ""
    agent_id: str = Field(min_length=1)
    state: DownstreamState
    task_id: str = ""
    text: str = ""


def wrap_downstream_event(event: DownstreamEvent, *, stage: str = "") -> ProgressEvent:
    """下游事件 → 进度事件（包装阶段/Agent/状态标识；文本只脱敏截断）。"""
    return ProgressEvent(
        stage=stage,
        agent_id=event.agent_id,
        state=event.state,
        task_id=event.task_id,
        text=sanitize_public_text(event.text)[:_PROGRESS_TEXT_LIMIT],
    )


def to_query_chunk(
    progress: ProgressEvent,
    *,
    conversation_id: str,
    instance_token: str,
) -> dict[str, object]:
    """进度事件的 /query SSE 块（公共安全：无凭据、无宿主绝对路径）。"""
    return {
        "type": "progress",
        "stage": progress.stage,
        "agent": progress.agent_id,
        "state": progress.state.value,
        "task_id": progress.task_id,
        "text": progress.text,
        "conversation_id": conversation_id,
        "instance_token": instance_token,
    }
