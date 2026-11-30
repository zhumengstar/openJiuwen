# coding: utf-8
"""存量 `orchestrator.state.task_state_manager` 的兼容外观。零逻辑。"""
from __future__ import annotations

from agent_runtime.application.legacy_routing.task_state import (
    META_KEY_REMOTE_TASK_ID,
    META_KEY_SOURCE_AGENT,
    META_KEY_SUB_TASKS,
    InputRequiredState,
    TaskStateManager,
)

#: 会话到任务的绑定键模板，与存量逐字节一致。
#: 模板含协议名，故取值落在装配层而非应用层（协议中立）。
CONV_TASK_KEY = "session:{}:a2a_task_id"

__all__ = [
    "CONV_TASK_KEY",
    "InputRequiredState",
    "META_KEY_REMOTE_TASK_ID",
    "META_KEY_SOURCE_AGENT",
    "META_KEY_SUB_TASKS",
    "TaskStateManager",
]
