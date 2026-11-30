# coding: utf-8

"""总线投影的线上形态：A2A JSON-RPC 响应体与投影事件的内联载荷。

逐字照上游两件（agent-solution `origin/common`，`agent-service-bus-consumer`）：

- `A2aJsonRpcResponseSerializer`：`sendMessage`（创建类阻塞调用的结果，
  `result` 下包一层 `task`／`message`）、`queryResult`（查询的结果，`result` 即 Task 本身）、
  `terminalFacts`（终态只留标识、contextId 与不带消息的状态）、
  `streamingEvent`（等待输入带整个 Task）。
- `AgentBusProjectionJsonCodec.encode`：投影事件的内联载荷，字段依次为 `schemaVersion`、
  `projectionKind`、`revision`、`taskId`、`status`、`idempotencyResult`、`streamRef`、`errorCode`、
  `reason`、`retryable`、`a2aResponse`，编完按投影类别校验必填项，总长至多 64 KiB。

期望形态以上游源码与 Java 协议库 1.0.0.Final（JDK 17）的实际输出为准。**放在适配层根**：
进站的控制面桥与出站的状态投影器都要用它，放在任一侧会形成同层横向依赖。沿革见台账 NAR-0002。
"""
from __future__ import annotations

import json
import re
from typing import Any, Dict, Mapping, Optional

from agent_runtime.domain.bus.event_types import ProjectionKind
from agent_runtime.domain.bus.projection import BusProjection
from agent_runtime.domain.interrupt_anchor import is_blank_text

#: 投影线上载荷的 schema 版本与总长上限（上游 `SCHEMA_VERSION`、`MAX_INLINE_BYTES`）。
SCHEMA_VERSION = "1.0"
MAX_INLINE_BYTES = 64 * 1024

_LONE_SURROGATE_RE = re.compile('[\ud800-\udfff]')

#: 上游 `STATUS` 与 `TERMINAL_STATUS`。
_STATUSES = frozenset({"input_required", "completed", "failed", "canceled", "rejected"})
_TERMINAL_STATUSES = frozenset({"completed", "failed", "canceled", "rejected"})

RequestId = Optional[object]


def task_json(task: Any) -> Dict[str, Any]:
    """Task 的 A2A JSON 形态（协议库对象走 protobuf 的 JSON 映射，字段名小驼峰、枚举写名字、时间戳 RFC 3339）。

    **与上游的差异**：空列表字段 protobuf 映射不写，上游 Java 协议库写成 `[]`，两者解出来是同一个 Task；
    数字保留 protobuf 的双精度表示（`7` 写成 `7.0`），与上游一致。
    不是协议库对象时（替身）按属性取标识、contextId 与状态。
    """
    if hasattr(task, "DESCRIPTOR"):
        from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

        mapped: Dict[str, Any] = dict(MessageToDict(task))
        mapped_status = mapped.get("status")
        if isinstance(mapped_status, dict) and isinstance(mapped_status.get("state"), int):
            # protobuf 的 JSON 映射对版本之外的枚举值写整数，上游 Java 协议库写常量名 `UNRECOGNIZED`
            mapped_status["state"] = state_name(mapped_status["state"])
        return mapped
    status = getattr(task, "status", None)
    state = getattr(status, "state", None)
    body: Dict[str, Any] = {"id": str(getattr(task, "id", "") or "")}
    context_id = getattr(task, "context_id", None) or getattr(task, "contextId", None)
    if context_id:
        body["contextId"] = str(context_id)
    if state is not None:
        body["status"] = {"state": state_name(state)}
    return body


def state_name(state: Any) -> str:
    """状态的协议枚举名（`TASK_STATE_*`）；认不出的整数写 `UNRECOGNIZED`（上游协议库同名常量）。"""
    if isinstance(state, str):
        return state
    from a2a.types.a2a_pb2 import TaskState  # noqa: PLC0415

    try:
        return str(TaskState.Name(state))
    except (ValueError, TypeError):
        return "UNRECOGNIZED"


def _response(request_id: RequestId, result: Any) -> Dict[str, Any]:
    return {"jsonrpc": "2.0", "id": request_id, "result": result}


def send_message_response(request_id: RequestId, result: Any) -> Dict[str, Any]:
    """上游 `sendMessage(requestId, result)`：`result` 下按结果类型包一层 `task` 或 `message`。"""
    key = "task" if hasattr(result, "status") else "message"
    return _response(request_id, {key: task_json(result)})


def query_result(request_id: RequestId, task: Any) -> Dict[str, Any]:
    """上游 `queryResult(requestId, task)`：`result` 即 Task 本身。"""
    return _response(request_id, task_json(task))


def terminal_facts(request_id: RequestId, task: Any) -> Dict[str, Any]:
    """上游 `terminalFacts`：先建只含标识、contextId、状态和时间戳的 Task，再序列化。

    排除的消息、artifacts、history、metadata 不进入序列化器；其中的非有限数或深层数据不能阻断终态通知。
    原 Task 保持不变，完整业务结果仍归查询和响应路径。
    """
    if hasattr(task, "DESCRIPTOR"):
        from a2a.types.a2a_pb2 import Task  # noqa: PLC0415

        minimal = Task(id=task.id, context_id=task.context_id)
        minimal.status.state = task.status.state
        if task.status.HasField("timestamp"):
            minimal.status.timestamp.CopyFrom(task.status.timestamp)
        full = task_json(minimal)
    else:
        full = task_json(task)
    facts: Dict[str, Any] = {key: full[key] for key in ("id", "contextId") if key in full}
    status = dict(full.get("status") or {})
    status.pop("message", None)
    facts["status"] = status
    return _response(request_id, {"task": facts})


def streaming_event(request_id: RequestId, task: Any) -> Dict[str, Any]:
    """上游 `streamingEvent(requestId, task)`：`result` 下包一层 `task`，带整个 Task。"""
    return _response(request_id, {"task": task_json(task)})


def encode_projection(projection: BusProjection) -> str:
    """投影事件的内联载荷（上游 `AgentBusProjectionJsonCodec.encode`），不合规抛 `ValueError`。

    投影里的数据从三处取：类别、修订号、任务标识、流引用、错误码、可重试取投影字段；`taskState`、
    `idempotencyResult`、`a2aResponse` 取内联载荷。拒绝投影的错误码写 `reason`、失败投影写 `errorCode`
    （上游 `rejected` 与 `failed` 各自的数据键）。

    **调用方是宿主的发布端**：发布端口 `BusResponsePublisher.publish` 收投影对象，发回总线那一跳归宿主（broker
    细节不进 runtime，`CL-fb7d2e87b0a9`），宿主在交生产者之前调本函数得到事件内联载荷，与上游
    `AgentBusResponsePublisher` 同序。参考宿主 `deploy-e2e/e2e_bus_server.py` 的发布端即如此。
    **与 `redis_admission.encode_projection` 不是一回事**：那个同名函数编的是 Redis 投影记录（本 runtime 自己的
    存储格式、字段全集），不上总线。
    """
    data: Mapping[str, Any] = projection.inline_payload or {}
    kind = projection.kind
    if projection.revision < 0:
        raise ValueError("revision must be non-negative")
    root: Dict[str, Any] = {
        "schemaVersion": SCHEMA_VERSION,
        "projectionKind": kind.value,
        "revision": projection.revision,
    }
    _put_text(root, "taskId", projection.task_id)
    state = data.get("taskState")
    _put_text(root, "status", _normalize_state(state) if isinstance(state, str) else data.get("status"))
    _put_text(root, "idempotencyResult", data.get("idempotencyResult"))
    _put_text(root, "streamRef", projection.stream_ref)
    if kind is ProjectionKind.FAILED:
        _put_text(root, "errorCode", projection.error_code)
    if kind is ProjectionKind.REJECTED:
        _put_text(root, "reason", projection.error_code)
    if kind in (ProjectionKind.FAILED, ProjectionKind.REJECTED):
        root["retryable"] = bool(projection.retryable)
    response = data.get("a2aResponse")
    if response is not None:
        root["a2aResponse"] = json.loads(response) if isinstance(response, str) else response
    _validate(root, kind)
    text = json.dumps(root, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    if _LONE_SURROGATE_RE.search(text):
        text = _LONE_SURROGATE_RE.sub(lambda m: '\\u{:04x}'.format(ord(m.group())), text)
    if len(text.encode("utf-8")) > MAX_INLINE_BYTES:
        raise ValueError("projection payload exceeds 64 KiB")
    return text


def _put_text(root: Dict[str, Any], name: str, value: Any) -> None:
    if isinstance(value, str) and not is_blank_text(value):
        root[name] = value


def _normalize_state(state: str) -> str:
    """上游 `normalizeState`：去掉 `TASK_STATE_` 前缀、转小写。"""
    upper = state.upper()
    return (state[len("TASK_STATE_"):] if upper.startswith("TASK_STATE_") else state).lower()


def _validate(root: Mapping[str, Any], kind: ProjectionKind) -> None:
    """上游 `validateKnownTypes`、`validateKind`、`validateJsonRpc` 的编码侧子集。"""
    status = root.get("status")
    if status is not None and status not in _STATUSES:
        raise ValueError("status is not a supported wire value")
    response = root.get("a2aResponse")
    required = {
        ProjectionKind.ACCEPTED: ("taskId", "idempotencyResult"),
        ProjectionKind.INPUT_REQUIRED: ("taskId", "status", "a2aResponse"),
        ProjectionKind.STREAM_READY: ("taskId", "streamRef"),
        ProjectionKind.TERMINAL: ("taskId", "status", "a2aResponse"),
        ProjectionKind.RESPONSE: ("a2aResponse",),
        ProjectionKind.FAILED: ("errorCode",),
        ProjectionKind.REJECTED: ("reason",),
    }[kind]
    missing = [name for name in required if name not in root]
    if missing:
        raise ValueError(f"{kind.value} requires {missing}")
    if kind is ProjectionKind.INPUT_REQUIRED and status != "input_required":
        raise ValueError("INPUT_REQUIRED requires status input_required")
    if kind is ProjectionKind.TERMINAL and status not in _TERMINAL_STATUSES:
        raise ValueError("TERMINAL requires a terminal status")
    if response is None:
        return
    if not isinstance(response, Mapping) or response.get("jsonrpc") != "2.0":
        raise ValueError("a2aResponse must be a JSON-RPC 2.0 object")
    has_result = response.get("result") is not None
    has_error = response.get("error") is not None
    if has_result == has_error:
        raise ValueError("a2aResponse must contain exactly one of result or error")
    request_id = response.get("id")
    valid_id = isinstance(request_id, str) or (
        isinstance(request_id, (int, float)) and not isinstance(request_id, bool)
    ) or (has_error and request_id is None)
    if not valid_id:
        raise ValueError("a2aResponse id must be a non-null string or number")
    result = response.get("result")
    task = result.get("task", result) if isinstance(result, Mapping) else None
    response_task_id = task.get("id") if isinstance(task, Mapping) else None
    if isinstance(response_task_id, str) and not is_blank_text(response_task_id):
        projection_task_id = root.get("taskId")
        if projection_task_id is not None and projection_task_id != response_task_id:
            raise ValueError("a2aResponse Task id does not match projection taskId")
        if projection_task_id is None and kind is ProjectionKind.RESPONSE:
            raise ValueError("RESPONSE carrying a Task requires taskId")
