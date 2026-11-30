"""Feat-Func-037b §4.7.3 活跃任务查询（托管外壳自注册，取代旧路由工厂那条）。

`GET /v1/current_active_tasks[?agentId=]`，响应字段顺序与结构不变
（`maxConcurrentTasks`、`currentActiveTasks`、`tasks[]`）。判定次序固定：

    未配置并发特性（全实例无跟踪器）：无参 → 200 降级体；带参 → 404 无体。
    配置了：
      agentId 重复出现（即便值相同） → 400，体 {"error":"agentId must be a single value"}
      agentId 单个空白               → 400，体 {"error":"agentId must not be blank"}
      合法已登记                      → 只读目标跟踪器（计数取该实例列表条数）
      未登记或语法非法                → 404 无体
      无参                            → 各实例按登记顺序拼接；计数读进程闸一次（无闸取列表和）

实例已清理（目录关闭）同未登记 → 404。旧入口仍用旧工厂，本件只服务托管外壳。
"""

from __future__ import annotations

from typing import Any

from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from agent_runtime.adapters.inbound.a2a.hosted_ingress import is_valid_agent_id
from agent_runtime.adapters.outbound.concurrency.task_quota import (
    HostedActiveTaskAggregator,
)


async def handle_active_task_query(
    request: Request, *, catalog: Any, aggregator: HostedActiveTaskAggregator
) -> Response:
    """托管活跃任务查询处理函数（§4.7.3 固定次序）。"""
    values = request.query_params.getlist("agentId")
    # **空白参数先判**（照 Java `ActiveTaskController.getCurrentActTask`：`agentId` 给了却空白即 400，
    # 之后才看查询提供者；C33）：先走无跟踪器分支会对 `?agentId=` 回 404 空体。
    if len(values) == 1 and values[0].strip() == "":
        return JSONResponse({"error": "agentId must not be blank"}, status_code=400)
    if not aggregator.has_any_tracker:
        # 未配置并发特性：无参 200 降级体，带参 404 无体（沿旧「ext 未加载」分支）。
        if not values:
            return JSONResponse(
                {"maxConcurrentTasks": -1, "currentActiveTasks": 0, "tasks": []},
                status_code=200,
            )
        return Response(status_code=404)

    if len(values) > 1:
        return JSONResponse(
            {"error": "agentId must be a single value"}, status_code=400
        )

    live = catalog.instances() if catalog.is_published else []

    if len(values) == 1:
        agent_id = values[0]
        if agent_id.strip() == "":
            return JSONResponse(
                {"error": "agentId must not be blank"}, status_code=400
            )
        if not is_valid_agent_id(agent_id) or agent_id not in live:
            return Response(status_code=404)
        result = await aggregator.single(agent_id, live)
        if result is None:
            return Response(status_code=404)
        return JSONResponse(result, status_code=200)

    result = await aggregator.aggregate(live)
    return JSONResponse(result, status_code=200)


def hosted_active_task_route(
    catalog: Any, aggregator: HostedActiveTaskAggregator
) -> Route:
    """托管外壳的 `GET /v1/current_active_tasks` 路由。"""

    async def _serve(request: Request) -> Response:
        return await handle_active_task_query(
            request, catalog=catalog, aggregator=aggregator
        )

    return Route("/v1/current_active_tasks", _serve, methods=["GET"])
