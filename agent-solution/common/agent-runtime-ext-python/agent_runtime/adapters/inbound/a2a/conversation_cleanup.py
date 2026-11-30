# coding: utf-8
"""基于协议库任务存储的会话 Task 清理件（`ports/conversation_cleanup.py` 的实现）。

照上游 `A2AEnabledServeOrchestrator.collectResetTaskIds`（核心 origin/develop 2f141994，
「fix resetConversation分页清理」）：

- **先逐页收齐、再删**：自定义存储的页标记可能按位置算，边删边翻会漏页。
- 页为空对象、`tasks` 为空、任务标识为空白：存储故障，抛错、一条不删。
- 末页判定照 Java `isBlank`：空标记或全空白标记即停；非空标记带空页照样翻。
- 页标记重复：抛错（防成环），一条不删。
- 任一页列举失败、任一次删除失败：原样包成端口的失败类型上抛，后续不再删。

**与 Java 的两处差别**（agent-runtime-java #129 在 Python 上的判定，`evidence/iter4/ITER-4-FIX/triage-reset-paging.md`）：

1. Python 的影子 Task 不带会话标识（`batch_runner._new_shadow` 只设标识），只按会话列举拿不到它们。
   这里对收集到的每个非影子 Task，按 `shadow_task_id(parent_task_id=<它的标识>, agent_id=<本地标识>)`
   推出影子标识，**先 `get` 确认存在再删**（多数父 Task 没有影子，不对不存在的键空删、也不把它计进条数）。
2. 存储声明不支持按会话列举（`LISTS_CONVERSATION_TASKS = False`，目前是数据库档）时**不静默成功**：
   记告警、返回 0——重置照常完成会话态清理，但 Task 留在存储里由过期策略回收。改数据库档的列举
   属偏离存量，另行裁定。

**用哪个存储**：交给批次执行件的那个**原始存储**（可带批二装饰，装饰器的 `delete` 透传），
不是 `OutwardTaskStoreView`——对外视图删影子 Task 会抛 `UnsupportedOperationError`。
**调用上下文**：协议库的内存存储按调用上下文分属主分区（`context.user.user_name`），开了认证时
请求链路写入的 Task 落在用户分区里。故清理用的上下文**随调用传**（`purge_conversation_tasks` 的
`call_context`，由 `ServeOrchestrator.reset_conversation` 透传宿主给的请求上下文），一次清理的列举、
读影子、删除都用同一个；不传时取构造期注入的默认值（缺省为未认证形态，`adapters/call_context.py`）。
走默认值且一条也没列到时记告警——认证宿主漏传上下文就是这个形态（在空串分区里列出 0 条），
不再静默当成「已清理」。
"""
from __future__ import annotations

import logging
from typing import Any, Callable, Optional

from a2a.types.a2a_pb2 import ListTasksRequest

from agent_runtime.adapters.call_context import MAX_PAGE_SIZE, system_call_context
from agent_runtime.adapters.shadow import is_shadow, shadow_task_id
from agent_runtime.domain.bus.envelope import is_java_blank
from agent_runtime.ports.conversation_cleanup import ConversationTaskCleanupError

_logger = logging.getLogger(__name__)


class TaskStoreConversationCleanup:
    """按会话逐页收齐 Task 标识（含推导出的影子标识）后逐个删除。"""

    def __init__(
        self,
        store: Any,
        *,
        local_agent_id: "str | Callable[[], str]",
        call_context: Optional[Callable[[], Any]] = None,
    ) -> None:
        self._store = store
        #: 本地标识：字符串，或延迟解析的取值函数（装配时编排器尚未建成，影子键的身份规则在编排器上）
        self._local_agent_id = local_agent_id
        self._call_context = call_context or system_call_context

    def _agent_id(self) -> str:
        return self._local_agent_id() if callable(self._local_agent_id) else self._local_agent_id

    @property
    def store(self) -> Any:
        """持有的存储实例（装配判据核它与批次执行件拿到的是同一个）。"""
        return self._store

    async def purge_conversation_tasks(self, conversation_id: str, *, call_context: Any = None) -> int:
        if getattr(self._store, "LISTS_CONVERSATION_TASKS", True) is False:
            _logger.warning(
                "会话 %s 重置：任务存储 %s 不支持按会话列举，Task 未清理、由过期策略回收",
                conversation_id, type(self._store).__name__,
            )
            return 0
        context = call_context if call_context is not None else self._call_context()
        listed = await self._collect(conversation_id, context)
        if not listed and call_context is None:
            _logger.warning(
                "会话 %s 重置：未传调用上下文，按默认属主分区未列到 Task；开了认证的宿主须传请求链路的调用上下文",
                conversation_id,
            )
        #: 先删影子、后删父 Task：影子只能由父 Task 推出，父先没了而影子删除失败，下一次重置就再也找不到它
        #: （镜像检视 2026-10-30）；父还在，则重试仍能由父推出影子补删。
        shadows = await self._existing_shadows(conversation_id, listed, context)
        task_ids = shadows + [t for t in listed if is_shadow(t)] + [t for t in listed if not is_shadow(t)]
        deleted = 0
        for task_id in task_ids:
            try:
                await self._store.delete(task_id, context)
            except Exception as exc:  # noqa: BLE001  包成端口的失败类型，不吞
                raise ConversationTaskCleanupError(
                    f"会话 {conversation_id} 重置：删除 Task {task_id} 失败（已删 {deleted} 条，其余未删）"
                ) from exc
            deleted += 1
        _logger.info("会话 %s 重置：清理 A2A Task %d 条", conversation_id, deleted)
        return deleted

    async def _existing_shadows(self, conversation_id: str, listed: "list[str]", context: Any) -> "list[str]":
        """按列举到的每个父 Task 推出影子标识，只留存储里确实存在、且不在列举结果里的那些。"""
        found: "list[str]" = []
        for task_id in listed:
            if is_shadow(task_id):
                continue
            shadow_id = shadow_task_id(parent_task_id=task_id, agent_id=self._agent_id())
            if shadow_id in listed:
                continue
            try:
                exists = await self._store.get(shadow_id, context)
            except Exception as exc:  # noqa: BLE001  包成端口的失败类型，不吞
                raise ConversationTaskCleanupError(f"会话 {conversation_id} 重置：读取影子 Task {shadow_id} 失败") from exc
            if exists is not None:
                found.append(shadow_id)
        return found

    async def _collect(self, conversation_id: str, context: Any) -> "list[str]":
        """逐页收齐该会话的 Task 标识，保序去重。"""
        ordered: "dict[str, None]" = {}
        seen_tokens: "set[str]" = set()
        page_token = ""
        while True:
            request = ListTasksRequest(context_id=conversation_id, page_size=MAX_PAGE_SIZE, page_token=page_token)
            try:
                page = await self._store.list(request, context)
            except Exception as exc:  # noqa: BLE001  包成端口的失败类型，不吞
                raise ConversationTaskCleanupError(f"会话 {conversation_id} 重置：按会话列举 Task 失败") from exc
            if page is None or getattr(page, "tasks", None) is None:
                raise ConversationTaskCleanupError(f"会话 {conversation_id} 重置：任务存储返回畸形的页")
            for task in page.tasks:
                task_id = getattr(task, "id", None) if task is not None else None
                if not task_id or is_java_blank(task_id):
                    raise ConversationTaskCleanupError(f"会话 {conversation_id} 重置：任务存储返回了没有标识的 Task")
                ordered.setdefault(task_id, None)
            page_token = getattr(page, "next_page_token", "") or ""
            if is_java_blank(page_token):
                break
            if page_token in seen_tokens:
                raise ConversationTaskCleanupError(f"会话 {conversation_id} 重置：任务存储重复返回同一页标记")
            seen_tokens.add(page_token)
        return list(ordered)


__all__ = ["TaskStoreConversationCleanup"]
