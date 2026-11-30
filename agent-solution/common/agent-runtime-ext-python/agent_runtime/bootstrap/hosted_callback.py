"""Feat-Func-037b §4.4.4 定向回调。

`POST /a2a/push-notifications/callback/{agent_id}` 与旧路径
`POST /a2a/push-notifications/callback` 共用一个处理函数。在不改变既有接收器
次序的前提下，把实例选择夹在「通知标识校验」与「判重」之间：

    接收器未装配 → 501（进程级，全实例一致）
    体不是合法 JSON → 400
    体不是 JSON 对象 → 400（托管路径新增；旧入口对非对象体回 500，旧路径不改）
    鉴权先行（进程级，鉴权件共享）：未配鉴权件 → 403、鉴权未过 → 403，触碰存储之前
    通知标识缺失或头体不一致 → 400
    实例选择：非法名 → 400、未知名 → 404、未就绪 → 503，体 `{"error","notificationId"}`
    受理后复用目标实例接收器的判重、回灌与失败回滚。

不扫描其他实例，不回退默认。鉴权的安全观察记录归默认实例的链路（定向路径同旧
路径处理）。
"""

from __future__ import annotations

from typing import Any, Optional

from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from agent_runtime.adapters.inbound.a2a.hosted_ingress import (
    HostedCatalog,
    SelectionError,
    is_valid_agent_id,
)
from agent_runtime.adapters.inbound.a2a.push_receiver import CallbackRejected

CALLBACK_NOT_ENABLED_MESSAGE = "push notification callback is not enabled"


async def handle_push_callback(
    request: Request,
    *,
    catalog: HostedCatalog,
    instances: dict[str, Any],
    default_agent_id: str,
    agent_id: Optional[str],
) -> Response:
    """定向回调处理函数（§4.4.4 固定次序）。"""
    # **能力判定是进程级的**（照 Java `hostedPushCapabilityGate` 只取进程开关）：任一实例装了接收器
    # 即开启。不能拿默认实例的接收器当开关——默认实例不配远端时，别的实例的有效回调会被 501 挡掉。
    # 预检（鉴权与通知标识）用哪个接收器都一样：鉴权件进程共享，优先取默认实例的。
    default_instance = instances.get(default_agent_id)
    receivers = [
        inst.callback_receiver for inst in instances.values() if inst.callback_receiver is not None
    ]
    if not receivers:
        return JSONResponse({"error": CALLBACK_NOT_ENABLED_MESSAGE}, status_code=501)
    default_receiver = (
        default_instance.callback_receiver
        if default_instance is not None and default_instance.callback_receiver is not None
        else receivers[0]
    )

    try:
        body = await request.json()
    except Exception:  # noqa: BLE001  请求体非法 JSON 是协议层错误，不进接收器
        return JSONResponse({"error": "请求体不是合法 JSON"}, status_code=400)
    if not isinstance(body, dict):
        return JSONResponse({"error": "请求体必须是 JSON 对象"}, status_code=400)

    # —— 进程级 precheck（鉴权 + 通知标识）；安全观察归默认实例链路 ——
    try:
        notification_id = await default_receiver.precheck(dict(request.headers), body)
    except CallbackRejected as rejected:
        return JSONResponse({"error": rejected.reason}, status_code=rejected.status)

    # **JSON-RPC 结果形态在选路、判重之前校验**（照 Java `handleCallback`：`isJsonRpcResult` 与
    # `callbackTask`）：非法报文不得进判重存储占住通知标识，更不得触发续跑。
    rejected_shape = _callback_shape_error(body)
    if rejected_shape is not None:
        return JSONResponse(
            {"error": rejected_shape, "notificationId": notification_id}, status_code=400
        )

    # —— 实例选择：夹在通知标识校验与判重之间 ——
    if agent_id is not None and not is_valid_agent_id(agent_id):
        return JSONResponse(
            {"error": "Invalid agent ID", "notificationId": notification_id},
            status_code=400,
        )
    try:
        target = catalog.resolve(agent_id)
    except SelectionError as exc:
        if exc.status == 503:
            return JSONResponse(
                {"error": exc.message, "notificationId": notification_id},
                status_code=503,
            )
        return JSONResponse(
            {"error": exc.message, "notificationId": notification_id},
            status_code=exc.status,
        )

    target_receiver = target.callback_receiver
    if target_receiver is None:
        # 目标实例无推送绑定：不回灌（a 不变），按 Java 回 404。
        return _binding_not_found(notification_id)
    try:
        result = await target_receiver.accept(body, notification_id)
    except CallbackRejected as rejected:
        return JSONResponse({"error": rejected.reason}, status_code=rejected.status)
    # **没有回灌即 404**（照 Java `handleValidatedCallback`：`isHandled` 为假回
    # `NOT_FOUND "callback binding not found"`）：投递方按 2xx 判成功，回 200 会把未完成的回灌
    # 报成投递成功。判重吸收（`duplicate`）照旧 200。
    if result.get("status") == "accepted" and not result.get("backfilled"):
        return _binding_not_found(notification_id)
    return JSONResponse(result, status_code=200)


def _binding_not_found(notification_id: str) -> Response:
    return JSONResponse(
        {"error": "callback binding not found", "notificationId": notification_id},
        status_code=404,
    )


def _callback_shape_error(body: dict) -> Optional[str]:
    """JSON-RPC 回调形态校验，文案逐字照 Java；合格返回 `None`。"""
    result = body.get("result")
    if body.get("jsonrpc") != "2.0" or not isinstance(result, dict):
        return "callback body must contain a JSON-RPC result"
    task = result.get("task")
    if not isinstance(task, dict):
        return "callback result.task is required"
    task_id = task.get("id")
    if not isinstance(task_id, str) or not task_id.strip():
        return "callback result.task.id is required"
    return None


def hosted_push_callback_routes(
    catalog: HostedCatalog, instances: dict[str, Any], default_agent_id: str
) -> list[Route]:
    """定向回调（按实例）与旧路径（默认实例）两条路由（§4.4.1）。"""

    async def _with_agent(request: Request) -> Response:
        return await handle_push_callback(
            request,
            catalog=catalog,
            instances=instances,
            default_agent_id=default_agent_id,
            agent_id=request.path_params.get("agent_id"),
        )

    async def _default(request: Request) -> Response:
        return await handle_push_callback(
            request,
            catalog=catalog,
            instances=instances,
            default_agent_id=default_agent_id,
            agent_id=None,
        )

    return [
        Route(
            "/a2a/push-notifications/callback/{agent_id}",
            _with_agent,
            methods=["POST"],
        ),
        Route("/a2a/push-notifications/callback", _default, methods=["POST"]),
    ]
