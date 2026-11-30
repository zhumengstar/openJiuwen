# coding: utf-8
"""会话 Task 清理端口（Feat-Func-004b 会话重置；照上游 `A2AEnabledServeOrchestrator.resetConversation`）。

**为什么另立端口而不是让编排器直接拿任务存储**：`ServeOrchestrator` 在应用层，协议库的
`TaskStore` 只出现在 adapters/bootstrap（`adapters/inbound/a2a/task_store.py` 模块说明），
应用层不得引用它，也不得引用 REST 适配层的 `TaskStoreUnavailable`。编排器要的只是
「把这个会话名下的 Task 清掉、告诉我清了几条」，怎么列举、怎么翻页、影子 Task 怎么找，
归适配层。

**失败类型由端口定义**：实现方把存储故障（列举失败、畸形页、页标记成环、删除失败）
包成 `ConversationTaskCleanupError` 上抛，编排器原样向上抛——不吞、不降级为成功。
上游详设 `Feat-Func-004` §3.6：重置须清理当前会话的父 Task 与影子 Task。

**调用上下文随调用传**：协议库的存储按调用上下文解析属主分区（开了认证即按用户分），
清理必须落在写入这些 Task 的那个分区里。端口只把它当不透明值透传，不引用协议库类型；
不传时实现取装配期的默认值（未认证形态）。上游 Java 的 `resetConversation(String)` 不带它，
是因为上游存储不按属主分区——这是 Python 协议库的结构性差异。
"""
from __future__ import annotations

from typing import Any, Protocol, runtime_checkable


class ConversationTaskCleanupError(RuntimeError):
    """会话 Task 清理失败（存储列举、翻页或删除出错）。重置不得当成功返回。"""


@runtime_checkable
class ConversationTaskCleanup(Protocol):
    """按会话清掉该会话名下全部 Task（父 Task 与影子 Task）。返回删除条数。"""

    async def purge_conversation_tasks(self, conversation_id: str, *, call_context: Any = None) -> int:
        ...


__all__ = ["ConversationTaskCleanup", "ConversationTaskCleanupError"]
