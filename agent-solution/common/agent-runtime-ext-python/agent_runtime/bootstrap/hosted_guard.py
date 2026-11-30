"""Feat-Func-037b §4.4.2 托管 JSON-RPC 守卫。

三条 RPC 路径（`POST /a2a/agents/{agent_id}`、`POST /a2a`、`POST /a2a/`）在托管模式
统一由本守卫承担：报文尺寸（外层中间件）之后，依次做 JSON 解析、信封、方法白名单
（仅实例路径）、tenant 拒绝、名字合法性（仅实例路径，先于目录就绪）、目录就绪与
登记、Task 存在性与会话归属（仅两个发送方法）、进程级准入，最后把请求交给目标
实例装配时建好的「受 Part 守卫的分发端点」。

校验次序是契约（§4.4.2）：改任何一步的位置都会改变「坏 tenant 加未知实例」这类
组合的答案。错误形态逐字对齐协议库与既有单实例入口：

- 空体或非法 JSON → ``-32700`` ``Parse error``；
- 信封不合法 → ``-32600`` ``Invalid Request``；
- 实例路径方法不在四方法 → ``-32601`` ``Method not found``；
- 非空/非字符串 tenant → ``-32602`` ``Hosted runtime does not support tenant
  selection``；
- 非法实例名 → ``-32602`` ``Invalid agent ID``（先于目录就绪）；
- 未就绪 → HTTP 503 ``{"type":"error","error":"Agent is not ready"}``（非 RPC 信封）；
- 未登记实例名 → HTTP 200 ``-32602`` ``Unknown agent``（不回落默认、不列举实例）；
- 显式 Task 在目标不存在 → ``-32001`` ``Task not found``；
- Task 会话标识不一致 → ``-32602`` ``Task context does not match message context``；
- 准入拒绝 → HTTP 503（与单实例 `/a2a` 同源同形，现行文案；Feat-DFX-002b 落地后
  随之演进）。

托管模式不安装旧准入中间件：三条路径统一由本守卫承担准入，避免双重占用。
"""

from __future__ import annotations

import json
import logging
from typing import Any, Optional

from a2a.server.routes import DefaultServerCallContextBuilder
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from agent_runtime.adapters.inbound.a2a.hosted_ingress import (
    HostedCatalog,
    SelectionError,
    is_valid_agent_id,
)
from agent_runtime.adapters.shadow import is_shadow
from agent_runtime.bootstrap.a2a_app import admit_task_creating_request

_logger = logging.getLogger(__name__)

#: 实例路径四方法白名单（§4.4.1 C03）。
_HOSTED_METHODS = frozenset({"SendMessage", "SendStreamingMessage", "GetTask", "SubscribeToTask"})
#: 两个发送方法：占进程级准入额度、做 Task 存在性与会话归属预检（§4.4.2）。
_SENDING_METHODS = frozenset({"SendMessage", "SendStreamingMessage"})


def _request_id(payload: Any) -> Any:
    """JSON-RPC 请求 ``id``：合法则原样回显，否则 null。"""
    if isinstance(payload, dict):
        value = payload.get("id")
        if value is None or (isinstance(value, (str, int, float)) and not isinstance(value, bool)):
            return value
    return None


def _message_field(message: dict, json_name: str, proto_name: str) -> Any:
    """取消息字段：两种字段名都认，与下游 protobuf JSON 解析同口径（驼峰名优先）。"""
    value = message.get(json_name)
    return value if value is not None else message.get(proto_name)


def _rpc_error(code: int, message: str, request_id: Any) -> JSONResponse:
    """HTTP 200 的 JSON-RPC 错误体（``id`` 回显，无 ``data``/``details``/``result``）。"""
    return JSONResponse(
        status_code=200,
        content={
            "jsonrpc": "2.0",
            "id": request_id,
            "error": {"code": code, "message": message},
        },
    )


def _not_ready() -> JSONResponse:
    """目录未就绪：HTTP 503，非 RPC 信封（§4.4.2 H、T50）。"""
    return JSONResponse(status_code=503, content={"type": "error", "error": "Agent is not ready"})


async def _guard(
    request: Request,
    *,
    catalog: HostedCatalog,
    shared: Any,
    agent_id: Optional[str],
    is_instance_path: bool,
) -> Response:
    """守卫本体（§4.4.2 固定次序）。"""
    raw = await request.body()
    if not raw:
        return _rpc_error(-32700, "Parse error", None)
    try:
        payload = json.loads(raw)
    except (TypeError, ValueError):
        return _rpc_error(-32700, "Parse error", None)
    if not isinstance(payload, dict):
        return _rpc_error(-32600, "Invalid Request", None)

    request_id = _request_id(payload)

    # —— 信封（均先于方法白名单与 tenant；HTTP 200；三条 RPC 路径一致）——
    if payload.get("jsonrpc") != "2.0":
        return _rpc_error(-32600, "Invalid Request", request_id)
    method = payload.get("method")
    if not isinstance(method, str) or method.strip() == "":
        return _rpc_error(-32600, "Invalid Request", request_id)
    id_value = payload.get("id")
    # `id` 接受字符串与任意数字（照 Java `A2aJsonRpcProtocol.hasValidId`：`isString() || isNumber()`；C34）。
    if id_value is not None and (
        isinstance(id_value, bool) or not isinstance(id_value, (str, int, float))
    ):
        return _rpc_error(-32600, "Invalid Request", request_id)
    # `params` 要么不写、要么是对象或数组（照 Java `isValidRequest`）：显式 `null` 在信封阶段即拒。
    if "params" in payload and not isinstance(payload.get("params"), (dict, list)):
        return _rpc_error(-32600, "Invalid Request", request_id)
    params = payload.get("params")
    params_dict = params if isinstance(params, dict) else None

    # —— 方法白名单：仅实例路径（`/a2a` 保持 Python 既有方法面，不加白名单）——
    if is_instance_path and method not in _HOSTED_METHODS:
        return _rpc_error(-32601, "Method not found", request_id)

    # —— tenant 拒绝：先于实例解析（§4.4.2 F；C05）——
    tenant = params_dict.get("tenant") if params_dict else None
    if tenant is not None and (not isinstance(tenant, str) or tenant != ""):
        return _rpc_error(-32602, "Hosted runtime does not support tenant selection", request_id)

    # —— 名字合法性：仅实例路径，先于目录就绪判定（§4.4.2 G）——
    if is_instance_path and not is_valid_agent_id(agent_id):
        return _rpc_error(-32602, "Invalid agent ID", request_id)

    # —— 目录就绪 + 登记（§4.4.2 H、J）——
    try:
        instance = catalog.resolve(agent_id)
    except SelectionError as exc:
        if exc.status == 503:
            return _not_ready()
        if exc.status == 404:
            return _rpc_error(-32602, "Unknown agent", request_id)
        return _rpc_error(-32602, exc.message, request_id)

    # —— Task 存在性与会话归属：仅两个发送方法且 message.taskId 非空（§4.4.2 K-L-M）——
    message = params_dict.get("message") if params_dict else None
    if method in _SENDING_METHODS and isinstance(message, dict):
        # **两种字段名都认**（C34）：下游按 protobuf 的 JSON 解析同时接受 `taskId` 与 `task_id`，预检
        # 必须判最终被执行的同一份语义，否则写 `context_id` 即可绕过会话归属校验。
        task_id = _message_field(message, "taskId", "task_id")
        # 影子任务前缀不在这里判：交给下游的对外视图统一拒绝（不支持的操作），预检若先读内部
        # 存储，存在与否、会话是否猜中都会经错误码泄露出去（C34）。
        if isinstance(task_id, str) and task_id != "" and not is_shadow(task_id):
            try:
                # 调用上下文与分发器同一个构造件：按属主分区的存储只认同一个用户（C34）。
                task = await instance.task_store.get(
                    task_id, DefaultServerCallContextBuilder().build(request)
                )
            except Exception:  # noqa: BLE001  存储读失败照协议回内部错误（照 Java handleJsonRpc）
                _logger.error(
                    "托管守卫读任务失败 agentId=%s", getattr(instance, "agent_id", "")
                )
                return _rpc_error(-32603, "Internal error", request_id)
            if task is None:
                return _rpc_error(-32001, "Task not found", request_id)
            context_id = _message_field(message, "contextId", "context_id")
            if (
                isinstance(context_id, str)
                and context_id != ""
                and getattr(task, "context_id", None) != context_id
            ):
                return _rpc_error(-32602, "Task context does not match message context", request_id)

    # —— 非发送方法：不占准入额度、不做 Task 预检，直接交目标实例分发器（§4.4.2）——
    if method not in _SENDING_METHODS:
        return await instance.dispatch_endpoint(request)

    # —— 两个发送方法：进程级准入 + 交目标实例分发器（§4.4.2 N）——
    msg = message if isinstance(message, dict) else {}
    diagnostic_id = str(msg.get("taskId") or msg.get("contextId") or request_id or "a2a-request")

    async def _invoke() -> Response:
        return await instance.dispatch_endpoint(request)

    return await admit_task_creating_request(
        shared.admission,
        instance.tracker,
        diagnostic_id=diagnostic_id,
        request_id=request_id,
        invoke=_invoke,
        # 租约放进本请求的作用域，目标实例分发端点的上下文构造件据此带给执行器（Feat-DFX-002b §4.5）。
        scope_state=request.scope.setdefault("state", {}),
    )


def hosted_instance_guard_route(catalog: HostedCatalog, shared: Any) -> Route:
    """``POST /a2a/agents/{agent_id}``：定向到该实例的 JSON-RPC 守卫（§4.4.1）。"""

    async def endpoint(request: Request) -> Response:
        return await _guard(
            request,
            catalog=catalog,
            shared=shared,
            agent_id=request.path_params.get("agent_id"),
            is_instance_path=True,
        )

    return Route("/a2a/agents/{agent_id}", endpoint, methods=["POST"])


def hosted_default_guard_routes(catalog: HostedCatalog, shared: Any) -> list[Route]:
    """``POST /a2a`` 与 ``POST /a2a/``：目标为默认实例（§4.4.1）。

    方法面保持 Python 既有（不加白名单）；tenant 检查适用。
    """

    async def endpoint(request: Request) -> Response:
        return await _guard(
            request,
            catalog=catalog,
            shared=shared,
            agent_id=None,
            is_instance_path=False,
        )

    return [
        Route("/a2a", endpoint, methods=["POST"]),
        Route("/a2a/", endpoint, methods=["POST"]),
    ]
