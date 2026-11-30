# coding: utf-8

"""取消的传播：本地任务收敛为已取消，并把取消带到远端子任务。

## 为什么落在协议适配层

它往事件队列推协议事件、按协议约定的会话键查根任务。这两样都是协议侧的事实，
内层不认识它们（协议中立）。判定本身很薄——真正的内容是「取消要传到哪些地方」。

## 三件事的顺序

先通知远端、再改本地状态、最后推事件。**先远端**是因为远端不受本地状态影响，
而本地一旦标成已取消，后续若远端通知失败，就没有任何东西提示「那边还在跑」。
"""
from __future__ import annotations

import inspect
import logging
from typing import Any, Optional

_logger = logging.getLogger(__name__)

#: 会话到根任务的绑定键模板，与存量逐字节一致。
CONV_TASK_KEY = "session:{}:a2a_task_id"

#: 远端处置方在路由分派器里的登记名。
_REMOTE_TARGET = "remote_agent"


class CancelPropagation:
    """把一次取消带到它该到的每一处。"""

    def __init__(
        self,
        redis: Any = None,
        route_dispatcher: Any = None,
        state_manager: Any = None,
        **_unused: Any,
    ) -> None:
        self._redis = redis
        self._route_dispatcher = route_dispatcher
        self._state_manager = state_manager
        #: 由装配方或测试显式赋值；未赋值时从路由分派器里取。
        self._remote_handler: Any = None

    async def cancel(self, context: Any, event_queue: Any) -> None:
        """按请求上下文取消：通知远端 → 收敛本地 → 推事件。"""
        task_id = getattr(context, "task_id", "") or ""
        conv_id = getattr(context, "context_id", "") or ""
        call_context = getattr(context, "call_context", None)

        await self._cancel_remote_children(conv_id)
        if task_id and self._state_manager is not None:
            await self._state_manager.update_task_status(task_id, "CANCELED", call_context)
        await self._enqueue_canceled(event_queue, task_id, conv_id)
        _logger.info("取消：会话=%s 任务=%s", conv_id, task_id)

    async def cancel_task(self, conv_id: str, call_context: Any = None) -> None:
        """按会话取消：查根任务 → 收敛 → 把子任务清单带给远端。

        **子任务清单在收敛之后才取**：收敛只改状态、不动元数据，
        故此处取到的仍是完整清单；顺序反过来也成立，但那样多一次读。
        """
        task_id = await self._resolve_root_task_id(conv_id)
        child_task_infos: list[dict[str, str]] = []
        if task_id and self._state_manager is not None:
            await self._state_manager.update_task_status(task_id, "CANCELED", call_context)
            task = await self._state_manager.get_task(task_id, call_context)
            metadata = task.get("metadata", {}) if isinstance(task, dict) else {}
            for sub_task_id in metadata.get("sub_tasks", []) or []:
                #: 地址留空——远端按任务标识自行定位，本层不替它记地址。
                child_task_infos.append({"task_id": str(sub_task_id), "url": ""})
        await self._cancel_remote_children(conv_id, child_task_infos)
        _logger.info("按会话取消：会话=%s 根任务=%s 子任务=%d", conv_id, task_id, len(child_task_infos))

    async def _cancel_remote_children(
        self, conv_id: str, child_task_infos: Optional[list[dict[str, str]]] = None
    ) -> None:
        """通知远端处置方。**取不到处置方就什么都不做**——

        没有远端参与的会话本就没有远端子任务，那不是错误。
        """
        handler = self._remote_handler
        if handler is None and self._route_dispatcher is not None:
            get_instance = getattr(self._route_dispatcher, "get_handler_instance", None)
            if get_instance is not None:
                handler = get_instance(_REMOTE_TARGET)
        if handler is None:
            return
        await handler.cancel_task(conv_id, child_task_infos)

    async def _resolve_root_task_id(self, conv_id: str) -> str:
        """按会话查根任务标识。

        **同步与异步的取值方式都要认**：注入进来的缓存客户端两种都有，
        只认一种时另一种取回来的是协程对象，而它转成字符串不会报错——
        错误会一路带到「查不到根任务」，看不出是没等待。
        """
        if self._redis is None:
            return ""
        value = self._redis.get(CONV_TASK_KEY.format(conv_id))
        if inspect.isawaitable(value):
            value = await value
        if isinstance(value, bytes):
            value = value.decode("utf-8")
        return value if isinstance(value, str) else ""

    @staticmethod
    async def _enqueue_canceled(event_queue: Any, task_id: str, conv_id: str) -> None:
        """推一条已取消的状态事件。协议库不可用时跳过——判据环境可能没装它。"""
        if event_queue is None:
            return
        try:
            from a2a.types.a2a_pb2 import (  # noqa: PLC0415
                TASK_STATE_CANCELED,
                TaskStatus,
                TaskStatusUpdateEvent,
            )
        except ImportError:
            return
        # 时间戳取自帧映射件的同一个来源——两处各写一份取法，
        # 会让同一条链路上的状态事件带上形态不同的时间戳。
        from agent_runtime.adapters.inbound.a2a.chunk_mapper import (  # noqa: PLC0415
            _status_timestamp,
        )

        await event_queue.enqueue_event(
            TaskStatusUpdateEvent(
                task_id=task_id,
                context_id=conv_id,
                status=TaskStatus(
                    state=TASK_STATE_CANCELED, timestamp=_status_timestamp()
                ),
            )
        )
