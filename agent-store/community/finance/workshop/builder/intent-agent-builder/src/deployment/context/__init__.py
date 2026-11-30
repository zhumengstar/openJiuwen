"""可信 Builder Context 注入适配层（Runtime FEAT-002）。

把 WebUI 后端 / Orchestrator 提供的可信 Builder Session 关联信息与
Workspace Context 接收、校验并注入目标 Agent：

- ``adapter``：可信 Builder Context 模型、来源校验、AgentApp/A2A 注入映射
  （``conversation_id``/``contextId`` 直接使用 ``builder_session_id``）与注入探针；
- ``workspace``：语义目录约定、相对路径交换、跨 Session 工作区隔离与越界拒绝；
- ``session_probe``：Agent Session 恢复隔离探针与单 Agent 重置边界验证。

Runtime 不创建 Builder Session、不保存 ``session_id → workspace_root`` 映射、
不提供工作区文件接口——这些属于 WebUI 后端。
"""

from deployment.context.adapter import (
    TRUSTED_SOURCE_ORCHESTRATOR,
    TRUSTED_SOURCE_WEBUI_BACKEND,
    TRUSTED_SOURCES,
    InjectionObservation,
    InjectionProbe,
    TrustedBuilderContext,
    TrustedContextError,
    a2a_context_id,
    a2a_send_envelope,
    agent_app_conversation_id,
    agent_app_query_payload,
    agent_app_reset_payload,
    inject_a2a_send,
    inject_agent_app_query,
    inject_agent_app_reset,
    receive_builder_context,
)
from deployment.context.session_probe import (
    AgentSessionHandle,
    IsolationEvidence,
    ResetBoundaryEvidence,
    evaluation_state_reader,
    persisted_session_state,
    reset_agent_session,
    verify_reset_boundary,
    verify_restore_isolation,
)
from deployment.context.workspace import (
    SEMANTIC_DIRECTORIES,
    SessionWorkspace,
)

__all__ = [
    "SEMANTIC_DIRECTORIES",
    "TRUSTED_SOURCES",
    "TRUSTED_SOURCE_ORCHESTRATOR",
    "TRUSTED_SOURCE_WEBUI_BACKEND",
    "AgentSessionHandle",
    "InjectionObservation",
    "InjectionProbe",
    "IsolationEvidence",
    "ResetBoundaryEvidence",
    "SessionWorkspace",
    "TrustedBuilderContext",
    "TrustedContextError",
    "a2a_context_id",
    "a2a_send_envelope",
    "agent_app_conversation_id",
    "agent_app_query_payload",
    "agent_app_reset_payload",
    "evaluation_state_reader",
    "inject_a2a_send",
    "inject_agent_app_query",
    "inject_agent_app_reset",
    "persisted_session_state",
    "receive_builder_context",
    "reset_agent_session",
    "verify_reset_boundary",
    "verify_restore_isolation",
]
