# -*- coding: utf-8 -*-
"""FEAT-20261026-43（R30 §4 / 原 FEAT-36）：A2A 双本地进程互操作服务端。

官方 a2a-sdk 1.2.2 服务端栈（真实双进程合同）：
- DefaultRequestHandler + InMemoryTaskStore + REST routes（/message:send 等）
- PbaA2AExecutor 包装 PBA 真实确定性引擎（liquidity-1，mock 模式不依赖 LLM）

用法（独立进程）：
    python -m pba_backend.a2a_server --port 8153

探测结论（写死在实现中的 SDK 合同）：
- 卡片 AgentInterface 须显式 protocol_binding="HTTP+JSON"、protocol_version="1.0"
  （"0.4.0" 会被客户端 is_legacy_version 判 legacy 走 v0.3 transport → 路径不匹配）。
- executor 须先 enqueue Task 创建任务（context.current_task 初始 None）。
- 产物走 TaskArtifactUpdateEvent(artifact=Artifact(...))（Artifact 本体无 task_id）。
- 终态无 final 字段——state ∈ TERMINAL_TASK_STATES 即终（COMPLETED/CANCELED/FAILED/…）。
"""
from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import uuid

# a2a-sdk 1.2.2 服务端导入
from a2a.server.agent_execution.agent_executor import AgentExecutor
from a2a.server.agent_execution.request_context_builder import RequestContext
from a2a.server.events.event_queue import EventQueue
from a2a.server.request_handlers import DefaultRequestHandler
from a2a.server.routes.agent_card_routes import create_agent_card_routes
from a2a.server.routes.rest_routes import create_rest_routes
from a2a.server.tasks import InMemoryTaskStore
from a2a.utils.error_handlers import build_rest_error_payload
from a2a.utils.errors import VersionNotSupportedError
from a2a.types import (
    AgentCapabilities,
    AgentCard,
    AgentInterface,
    AgentSkill,
    Artifact,
    Message,
    Part,
    Role,
    Task,
    TaskArtifactUpdateEvent,
    TaskState,
    TaskStatus,
    TaskStatusUpdateEvent,
)

AGENT_NAME = "pba-a2a-agent"
AGENT_VERSION = "1.0.0"


def build_card(base_url: str) -> AgentCard:
    return AgentCard(
        name=AGENT_NAME,
        description="PBA 私行顾问 Agent（A2A 本地互操作端：确定性引擎 liquidity-1）",
        version=AGENT_VERSION,
        supported_interfaces=[
            AgentInterface(url=base_url.rstrip("/") + "/", protocol_version="1.0", protocol_binding="HTTP+JSON")
        ],
        capabilities=AgentCapabilities(streaming=True),
        default_input_modes=["text"],
        default_output_modes=["text"],
        skills=[
            AgentSkill(id="liquidity", name="liquidity", description="12个月流动性压力引擎", tags=["pba"]),
        ],
    )


class PbaA2AExecutor(AgentExecutor):
    """PBA 真实能力的 A2A 投影：liquidity-1 确定性引擎（无 LLM 依赖）。

    输入合同：Message.parts[0].text 为 JSON 文本：
    {
        "intent": "liquidity" | "slow_task" | "bad_request",
        "payload": { ... LiquidityRequest 同构 ... }
    }
    - liquidity：真实引擎计算 → artifact 承载结果 → COMPLETED
    - slow_task：WORKING 后挂起（供取消/流合同），收到本消息不会被取消打断自身
    - bad_request / 非法 JSON：任务 FAILED（错误在任务状态承载，服务端不崩溃）
    """

    SLOW_SECONDS = float(os.environ.get("PBA_A2A_SLOW_SECONDS", "30"))

    async def _failed(self, event_queue: EventQueue, tid: str, cid: str, error: str) -> None:
        await event_queue.enqueue_event(
            TaskStatusUpdateEvent(
                task_id=tid,
                context_id=cid,
                status=TaskStatus(
                    state=TaskState.TASK_STATE_FAILED,
                    message=Message(message_id=str(uuid.uuid4()), role=Role.ROLE_AGENT, parts=[Part(text=error)]),
                ),
            )
        )

    async def execute(self, context: RequestContext, event_queue: EventQueue) -> None:
        text = context.get_user_input() or ""
        task = context.current_task
        if task is None:
            task = Task(
                id=context.task_id or str(uuid.uuid4()),
                context_id=context.context_id or str(uuid.uuid4()),
                status=TaskStatus(state=TaskState.TASK_STATE_SUBMITTED),
            )
            await event_queue.enqueue_event(task)
        tid, cid = task.id, task.context_id

        # 解析意图
        try:
            body = json.loads(text)
            intent = body.get("intent", "")
            payload = body.get("payload") or {}
        except (json.JSONDecodeError, AttributeError):
            intent, payload = "bad_request", {}

        await event_queue.enqueue_event(
            TaskStatusUpdateEvent(task_id=tid, context_id=cid, status=TaskStatus(state=TaskState.TASK_STATE_WORKING))
        )

        if intent == "bad_request":
            await self._failed(
                event_queue, tid, cid, "bad request: input must be JSON with intent in {liquidity, slow_task}"
            )
            return

        if intent == "slow_task":
            # cancel() 走 executor.cancel 通道；sleep 被打断的 CancelledError 直接上抛由框架收尾
            await asyncio.sleep(self.SLOW_SECONDS)
            await event_queue.enqueue_event(
                TaskStatusUpdateEvent(
                    task_id=tid, context_id=cid, status=TaskStatus(
                        state=TaskState.TASK_STATE_COMPLETED))
            )
            return

        if intent == "liquidity":
            from .engines import liquidity as liq

            try:
                events = [
                    liq.CashflowEvent(
                        event_id=e["event_id"],
                        month=int(e["month"]),
                        amount=float(e["amount"]),
                        category=e.get("category", "other"),
                        certainty=e.get("certainty", "confirmed"),
                        probability=float(e.get("probability", 1.0)),
                        description=e.get("description", ""),
                        revision=int(e.get("revision", 0)),
                        supersedes=e.get("supersedes"),
                    )
                    for e in payload.get("events", [])
                ]
                result = liq.run_liquidity(
                    liq.LiquidityRequest(
                        as_of_date=payload.get("as_of_date", "2026-01-01"),
                        starting_cash=float(payload.get("starting_cash", 0)),
                        events=events,
                        liquidatable_assets=payload.get("liquidatable_assets", []),
                        horizon_months=int(payload.get("horizon_months", 12)),
                        gap_threshold=float(payload.get("gap_threshold", 0)),
                    )
                )
                summary = {
                    "engine_version": liq.ENGINE_VERSION,
                    "first_gap_month": result.first_gap_month,
                    "max_gap_amount": result.max_gap_amount,
                    "total_gap_amount": result.total_gap_amount,
                    "cashflow_12m": result.cashflow_12m,
                    "asset_haircut": result.asset_haircut,
                    "months": len(result.months),
                }
            except Exception as e:  # noqa: BLE001
                await self._failed(event_queue, tid, cid, f"liquidity engine error: {e}")
                return
            await event_queue.enqueue_event(
                TaskArtifactUpdateEvent(
                    task_id=tid,
                    context_id=cid,
                    artifact=Artifact(
                        artifact_id="liquidity-result",
                        name="liquidity_result",
                        parts=[Part(text=json.dumps(summary, ensure_ascii=False))],
                    ),
                )
            )
            await event_queue.enqueue_event(
                TaskStatusUpdateEvent(
                    task_id=tid, context_id=cid, status=TaskStatus(
                        state=TaskState.TASK_STATE_COMPLETED))
            )
            return

        # 未知意图
        await self._failed(event_queue, tid, cid, f"unknown intent: {intent!r}")

    async def cancel(self, context: RequestContext, event_queue: EventQueue) -> None:
        task = context.current_task
        tid = task.id if task else (context.task_id or "")
        cid = task.context_id if task else (context.context_id or "")
        await event_queue.enqueue_event(
            TaskStatusUpdateEvent(
                task_id=tid,
                context_id=cid,
                status=TaskStatus(state=TaskState.TASK_STATE_CANCELED),
            )
        )


SUPPORTED_PROTOCOL_MINOR = "1.0"


def _declared_major_minor(version: str) -> str:
    """取声明的 Major.Minor（补丁位不属于版本合同；缺位补 0）。"""
    parts = [p for p in (version or "").strip().split(".") if p != ""]
    while len(parts) < 2:
        parts.append("0")
    return ".".join(parts[:2])


class _VersionBoundaryMiddleware:
    """应用适配边界：按实际声明的 Major.Minor 校验 ``A2A-Version``。

    R43/A2A-MINOR-VERSION-ACCEPTANCE（REQ-0009）：官方 SDK 的
    ``validate_version`` 只比较 major，故 ``1.1`` / ``1.999`` 会被放行；
    本中间件在 REST 路由（含 ``Mount('/{tenant}')`` 副本与流式入口）之前
    以 Major.Minor 为准拒绝，返回标准 ``VersionNotSupported`` 载荷
    （400 / FAILED_PRECONDITION / VERSION_NOT_SUPPORTED），不改 site-packages。
    缺头仍交给 SDK 处理（SDK 视为 0.3 → 同一标准拒绝载荷）。
    """

    def __init__(self, app, supported: str = SUPPORTED_PROTOCOL_MINOR):
        self.app = app
        self.supported = supported

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http" or (scope.get("path") or "").startswith("/.well-known/"):
            await self.app(scope, receive, send)
            return
        headers = {
            k.decode("latin-1").lower(): v.decode("latin-1") for k, v in scope.get("headers") or []
        }
        declared = headers.get("a2a-version")
        if declared is None or _declared_major_minor(declared) == self.supported:
            await self.app(scope, receive, send)
            return
        payload = build_rest_error_payload(
            VersionNotSupportedError(
                f"A2A-Version {declared} 不受支持：服务端声明 {self.supported}（要求 Major.Minor 匹配）"
            )
        )
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        await send(
            {
                "type": "http.response.start",
                "status": int(payload["error"]["code"]),
                "headers": [(b"content-type", b"application/json")],
            }
        )
        await send({"type": "http.response.body", "body": body})


def build_app(base_url: str = "http://127.0.0.1:8153") -> "FastAPI":
    from fastapi import FastAPI

    card = build_card(base_url)
    handler = DefaultRequestHandler(agent_executor=PbaA2AExecutor(), task_store=InMemoryTaskStore(), agent_card=card)
    app = FastAPI(title="pba-a2a-server")
    app.add_middleware(_VersionBoundaryMiddleware)
    app.routes.extend(create_agent_card_routes(card))
    app.routes.extend(create_rest_routes(handler))
    return app


def main() -> None:
    parser = argparse.ArgumentParser(description="PBA A2A server (a2a-sdk 1.2.2, dual-process interop)")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8153)
    args = parser.parse_args()

    import uvicorn

    logging.basicConfig(level=logging.INFO, format="%(message)s")
    app = build_app(f"http://{args.host}:{args.port}")
    logging.getLogger(__name__).info("[pba-a2a-server] listening on http://%s:%s", args.host, args.port)
    uvicorn.run(app, host=args.host, port=args.port, log_level="warning")


if __name__ == "__main__":
    main()
