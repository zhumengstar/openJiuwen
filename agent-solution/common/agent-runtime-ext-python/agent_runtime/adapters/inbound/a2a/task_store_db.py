# coding: utf-8
"""A2A Task 快照的**数据库档**：把快照放进通用键值两层存储（缓存 + 数据库）。

## 它为什么存在

存量有这一档，默认关（`.legacy-oracle/applications/a2a_service/config.py` 的
`runtime_db_enabled` 默认假），开启后 Task 快照经 `TaskStoreAdapter` 走
`KvAdapter(namespace="task")` 落进两层存储；Redis 故障时快照仍在库里。
**丢了存量的功能特性就谈不上平滑替换升级**（用户裁定：可以领先上游，存量功能不能丢）。

## 与纯 Redis 档的关系

两档互斥，由配置 `runtime_db.enabled` 决定装配哪一个；**默认仍是纯 Redis**，
既有部署的行为逐字不变。开启后：写先库后缓存、读缓存未命中回源并回填、删先库后缓存
（这套语义由 `CachedStateStore` 承担，本件不重复实现）。

## 落盘形态逐字取存量

| 项 | 取值 | 存量出处 |
|---|---|---|
| 命名空间 | `task` | `TaskStoreAdapter` 的构造注释（`KvAdapter(namespace="task")`） |
| 键 | 任务标识 | 同上 |
| `task_blob` | Task 序列化字节的 base64 | `TaskStoreAdapter.save` |
| `status_state` | 状态枚举的字符串 | 同上 |
| `context_id` | 会话标识 | 同上 |
| 记录元数据 | `codec=a2a-protobuf-base64`、`schema_version=1` | 同上 |

**读侧保留存量的两条回落**：载荷被包了一层 `value`、以及更早的「整个 Task 存成字典」
形态。平滑替换时库里可能已有存量写下的行，读不回来就等于升级即丢数据。

## 已知限制（存量同形，登记而非修复）

`list` 返回空响应——存量的同名适配件就是这么写的（`TaskStoreAdapter.list`）。
后果是本档下按会话列举拿不到任务，REST 绑定件的寻址退回进程内表。
纯 Redis 档有会话索引、不受影响。**要改它就是偏离存量**，须先裁定。沿革见台账 NAR-0073。
"""
from __future__ import annotations

import base64
import json
import logging
from typing import Any, Optional

from a2a.server.tasks.task_store import TaskStore
from a2a.types.a2a_pb2 import ListTasksResponse, Task
from google.protobuf.json_format import ParseDict

from agent_runtime.application.kv_namespace import KvNamespace

_logger = logging.getLogger(__name__)

#: 命名空间与记录元数据，逐字取存量。
TASK_NAMESPACE = "task"
_CODEC = "a2a-protobuf-base64"
_SCHEMA_VERSION = "1"


class DbTaskStore(TaskStore):
    """经通用键值两层存储读写 Task 快照。

    构造参数 kv：`task` 命名空间的读写件。**取的是应用层的命名空间视图而不是具体存储**——
    两层存储的组装归组合根，本件只认那个视图，故进站适配层不依赖任何出站实现。
    """

    #: 本档的 `list` 恒返回空（与存量同形，见下），不能按会话列举：会话重置的清理件据此不静默报成功
    #: （`adapters/inbound/a2a/conversation_cleanup.py`）。改列举属偏离存量，须先裁定。
    LISTS_CONVERSATION_TASKS = False

    def __init__(self, kv: KvNamespace) -> None:
        self._kv = kv

    async def save(self, task: Task, context: Any = None) -> None:  # noqa: ANN401
        payload = {
            "task_blob": base64.b64encode(task.SerializeToString()).decode("ascii"),
            "status_state": str(task.status.state),
            "context_id": str(task.context_id or ""),
        }
        await self._kv.put(
            task.id,
            payload,
            metadata={"codec": _CODEC, "schema_version": _SCHEMA_VERSION},
        )

    async def get(self, task_id: str, context: Any = None) -> Optional[Task]:  # noqa: ANN401
        if not task_id:
            return None
        payload = await self._kv.get(task_id)
        if payload is None:
            return None
        payload = _unwrap(payload)
        blob = str(payload.get("task_blob") or "") if isinstance(payload, dict) else ""
        if blob:
            task = Task()
            task.ParseFromString(base64.b64decode(blob))
            return task
        # **存量的两条读回落**：升级前库里可能已有存量写下的行。
        legacy = payload.get("task") if isinstance(payload, dict) else None
        if legacy is None and isinstance(payload, dict) and isinstance(payload.get("value"), dict):
            legacy = payload["value"]
        if isinstance(legacy, dict):
            task = Task()
            ParseDict(legacy, task)
            return task
        _logger.warning("任务快照读回失败：既无 task_blob 也无可解析的字典形态（任务=%s）", task_id)
        return None

    async def delete(self, task_id: str, context: Any = None) -> None:  # noqa: ANN401
        await self._kv.delete(task_id)

    async def list(self, params: Any = None, context: Any = None) -> ListTasksResponse:  # noqa: ANN401
        """**空响应，与存量同形**（见模块说明的已知限制）。

        不是「未实现」的占位：存量的同名适配件返回的就是空响应，
        本档要与它逐字一致。改它属偏离存量，须先裁定。
        """
        return ListTasksResponse()


def _unwrap(payload: Any) -> Any:  # noqa: ANN401
    """剥掉存量可能多包的一层，以及被存成字符串的情形。"""
    if isinstance(payload, dict) and isinstance(payload.get("value"), dict):
        return payload["value"]
    if isinstance(payload, str):
        try:
            parsed = json.loads(payload)
        except Exception:  # noqa: BLE001  不可解析就按原样交给上面判空
            return {"value": payload}
        return parsed if isinstance(parsed, dict) else {"value": parsed}
    return payload


__all__ = ["TASK_NAMESPACE", "DbTaskStore"]
