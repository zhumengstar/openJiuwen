"""Agent Session 恢复隔离探针与单 Agent 重置边界（T003，VER-001/005）。

语义（Builder Session 契约）：

- Agent Session 存储相互隔离：两个 Agent 在同一 Builder Session 下各自写入
  可辨识状态后，分别恢复时只能读回各自状态，任何一方都读不到另一方的
  Session State；
- 重置单个 Agent Session 只清理该 Agent 在当前 Builder Session 下的上下文；
  其他 Agent 的 Session State、Builder Session 关联与工作区文件不受影响；
- Runtime 不维护中央 Session 映射：探针按受信 ``builder_session_id`` 直接
  读取各 Agent 自己的持久化存储（与 Evaluation 的 ``SessionStateStore``
  同一读取路径），不做任何 ``session_id → agent`` 登记。
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Any, Protocol

from deployment.context.adapter import (
    TrustedBuilderContext,
    inject_agent_app_reset,
)


class SessionStateReader(Protocol):
    """Agent 自身持久化 Session State 的读取协议（只读，不修改 Agent 代码）。"""

    async def load(self, session_id: str) -> dict[str, Any] | None:
        ...


def evaluation_state_reader(config: Any) -> Any:
    """构造 Evaluation Agent 自身持久化存储的只读读取器。

    复用 ``evaluation_agent.session.checkpointer.SessionStateStore``（与该
    Agent 运行时同一条 SQLite KV 读取路径）；惰性导入以保持本包与具体
    Agent 的依赖方向显式。其他 Agent 接入时提供各自的 reader。
    """
    from evaluation_agent.session.checkpointer import SessionStateStore

    return SessionStateStore.for_config(config)


@dataclass(frozen=True, slots=True)
class AgentSessionHandle:
    """一个真实运行 Agent 的探针句柄（会话入口 + 自身持久化读取器）。"""

    name: str
    app_base_url: str | None
    state_reader: SessionStateReader


@dataclass(frozen=True, slots=True)
class IsolationEvidence:
    """恢复隔离证据：同一 Builder Session 下各 Agent 读回的各自状态。"""

    session_id: str
    states: dict[str, dict[str, Any] | None]


@dataclass(frozen=True, slots=True)
class ResetBoundaryEvidence:
    """单 Agent 重置边界证据（全部布尔/状态均为真实读回值）。"""

    session_id: str
    reset_agent: str
    reset_acknowledged: bool
    reset_agent_state_after: dict[str, Any] | None
    other_states_after: dict[str, dict[str, Any] | None]
    workspace_file_intact: bool | None


async def persisted_session_state(reader: SessionStateReader, session_id: str) -> dict[str, Any] | None:
    """读取某 Agent 持久化的 Session State；不存在返回 None。"""
    return await reader.load(session_id)


async def reset_agent_session(handle: AgentSessionHandle, context: TrustedBuilderContext) -> bool:
    """经 AgentApp 既有 ``/reset_conversation`` 入口重置该 Agent 的此 Session。"""
    if handle.app_base_url is None:
        raise ValueError(f"agent {handle.name} exposes no agent-app endpoint")
    return await inject_agent_app_reset(handle.app_base_url, context)


async def verify_restore_isolation(
    handles: dict[str, AgentSessionHandle],
    context: TrustedBuilderContext,
) -> IsolationEvidence:
    """按 Builder Session 关联分别恢复各 Agent 的状态（互不可读的判定证据）。"""
    states: dict[str, dict[str, Any] | None] = {}
    for name, handle in handles.items():
        states[name] = await persisted_session_state(handle.state_reader, context.session_id)
    return IsolationEvidence(session_id=context.session_id, states=states)


async def verify_reset_boundary(
    *,
    reset_handle: AgentSessionHandle,
    other_handles: dict[str, AgentSessionHandle],
    context: TrustedBuilderContext,
    workspace_file: Path | None = None,
    workspace_file_content: str | None = None,
) -> ResetBoundaryEvidence:
    """重置单个 Agent Session 并读回边界证据。

    只重置 ``reset_handle``；随后真实读回：被重置 Agent 的状态、其他 Agent
    的状态、工作区保留文件。不断言——断言由调用方（测试）完成。
    """
    acknowledged = await reset_agent_session(reset_handle, context)
    reset_state = await persisted_session_state(reset_handle.state_reader, context.session_id)
    other_states: dict[str, dict[str, Any] | None] = {}
    for name, handle in other_handles.items():
        other_states[name] = await persisted_session_state(handle.state_reader, context.session_id)
    intact: bool | None = None
    if workspace_file is not None:
        intact = workspace_file.is_file() and (
            workspace_file_content is None or workspace_file.read_text(encoding="utf-8") == workspace_file_content
        )
    return ResetBoundaryEvidence(
        session_id=context.session_id,
        reset_agent=reset_handle.name,
        reset_acknowledged=acknowledged,
        reset_agent_state_after=reset_state,
        other_states_after=other_states,
        workspace_file_intact=intact,
    )
