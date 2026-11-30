"""假目标 Agent 夹具：可编程的 A2A 服务器，用于 FEAT-002 契约测试。

行为按 Query 文本中的标记（marker 子串）编程：

- ``{"type": "labels", "labels": [...], "delay": 秒}``：返回结构化标签 Data Part；
- ``{"type": "no_match"}``：返回 NO_MATCH 显式标记；
- ``{"type": "slow", "sleep": 秒, "labels": [...]}``：先睡眠再返回（超时场景）；
- ``{"type": "ratelimit", "times": N, "labels": [...]}``：前 N 次请求 HTTP 429，之后正常返回；
- ``{"type": "fail_task"}``：Task 以 FAILED 终态结束（业务错误场景）；
- ``{"type": "bad_payload"}``：返回缺 schema_version 的 Data Part（载荷契约违反）。

夹具记录：收到的调用载荷（contextId/taskId/文本）、被取消的 taskId、
并发在调峰值与限流命中次数，供测试断言。
"""

from __future__ import annotations

import asyncio
import json
import socket
from typing import Any

import httpx
import uvicorn
from starlette.responses import Response


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _extract_message_text(body: bytes) -> str:
    try:
        payload = json.loads(body.decode("utf-8"))
        message = (payload.get("params") or {}).get("message") or {}
        for part in message.get("parts") or []:
            text = part.get("text")
            if text:
                return str(text)
    except (ValueError, AttributeError):
        pass
    return ""


class _RateLimitAsgiMiddleware:
    """纯 ASGI 中间件：对命中限流标记的请求返回 429（其余原样转发）。"""

    def __init__(self, app: Any, owner: FakeTargetAgent) -> None:
        self.app = app
        self.owner = owner

    async def __call__(self, scope: dict, receive: Any, send: Any) -> None:
        if scope.get("type") != "http" or scope.get("method") != "POST":
            await self.app(scope, receive, send)
            return
        body = b""
        while True:
            message = await receive()
            if message["type"] != "http.request":
                await self.app(scope, receive, send)
                return
            body += message.get("body", b"")
            if not message.get("more_body"):
                break
        if self.owner.should_ratelimit(_extract_message_text(body)):
            response = Response(status_code=429, content="rate limited by fixture")
            await response(scope, receive, send)
            return
        replayed = False

        async def replay_receive() -> dict:
            nonlocal replayed
            if not replayed:
                replayed = True
                return {"type": "http.request", "body": body, "more_body": False}
            return {"type": "http.request", "body": b"", "more_body": False}

        await self.app(scope, replay_receive, send)


class FakeTargetAgent:
    """可编程假目标 Agent（真实 A2A 服务器，非桩替换）。"""

    def __init__(self, behaviors: dict[str, dict[str, Any]], *, port: int | None = None) -> None:
        self.behaviors = behaviors
        self.port = port or free_port()
        self.rpc_url = f"http://127.0.0.1:{self.port}/a2a/jsonrpc/"
        self.card_url = f"http://127.0.0.1:{self.port}/.well-known/agent-card.json"
        self.requests: list[dict[str, Any]] = []
        self.cancelled_task_ids: list[str] = []
        self.ratelimit_hits: dict[str, int] = {}
        self.ratelimit_seen: dict[str, int] = {}
        self._inflight = 0
        self.max_inflight = 0
        self._server: Any = None
        self._task: asyncio.Task | None = None
        self._uvicorn: Any | None = None

    # ------------------------------------------------------------ 行为匹配

    def _behavior_for(self, text: str) -> dict[str, Any]:
        for marker, behavior in self.behaviors.items():
            if marker in text:
                return behavior
        return {"type": "labels", "labels": ["未配置意图"]}

    def should_ratelimit(self, text: str) -> bool:
        for marker, behavior in self.behaviors.items():
            if marker in text and behavior.get("type") == "ratelimit":
                seen = self.ratelimit_seen.get(marker, 0) + 1
                self.ratelimit_seen[marker] = seen
                if seen <= int(behavior.get("times", 1)):
                    self.ratelimit_hits[marker] = self.ratelimit_hits.get(marker, 0) + 1
                    return True
                return False
        return False

    # ------------------------------------------------------------ 服务端

    async def _stream_handler(self, payload: dict[str, Any]):
        from openjiuwen.core.controller.schema.task import TaskStatus
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        from evaluation_agent.contracts import encode_prediction

        task_id = str(payload.get("task_id") or "")
        session_id = str(payload.get("sessionId") or "")
        text = str(payload.get("query") or "")
        self.requests.append({"task_id": task_id, "context_id": session_id, "text": text})
        behavior = self._behavior_for(text)
        self._inflight += 1
        self.max_inflight = max(self.max_inflight, self._inflight)
        try:
            delay = float(behavior.get("delay", behavior.get("sleep", 0.0)) or 0.0)
            if delay > 0:
                await asyncio.sleep(delay)
            kind = behavior.get("type", "labels")
            if kind == "fail_task":
                yield AgentResult(
                    task_id=task_id,
                    sessionId=session_id,
                    status=TaskStatus.FAILED,
                    artifacts=[Artifact(artifactId="err", name="error", parts=[Part(text="fixture business failure")])],
                )
                return
            if kind == "bad_payload":
                data: dict[str, Any] = {"labels": ["缺版本载荷"]}
            elif kind == "no_match":
                data = encode_prediction([], no_match=True)
            else:
                data = encode_prediction(list(behavior.get("labels") or ["未配置意图"]))
            yield AgentResult(
                task_id=task_id,
                sessionId=session_id,
                status=TaskStatus.COMPLETED,
                artifacts=[Artifact(artifactId="prediction", name="prediction", parts=[Part(data=data)])],
            )
        except asyncio.CancelledError:
            self.cancelled_task_ids.append(task_id)
            raise
        finally:
            self._inflight -= 1

    async def __aenter__(self) -> FakeTargetAgent:
        from openjiuwen.core.single_agent.schema.agent_card import AgentCard
        from openjiuwen.extensions.a2a.a2a_server import A2AServer

        card = AgentCard(
            id="fake-target-agent",
            name="fake-target-agent",
            description="FEAT-002 契约测试夹具",
            interface_url=self.rpc_url,
            input_params={"type": "object"},
            output_params={"type": "object"},
        )
        self._server = A2AServer(
            agent_card=card,
            adapter_id="fake-target-a2a",
            invoke_handler=None,
            stream_handler=self._stream_handler,
            interface_url=self.rpc_url,
        )
        app = self._server.build_app()
        wrapped = _RateLimitAsgiMiddleware(app, self)
        uvicorn_server = uvicorn.Server(uvicorn.Config(wrapped, host="127.0.0.1", port=self.port, log_level="warning"))
        self._task = asyncio.create_task(uvicorn_server.serve())
        self._uvicorn = uvicorn_server
        async with httpx.AsyncClient() as client:
            for _ in range(150):
                try:
                    await client.get(self.card_url, timeout=1.0)
                    return self
                except httpx.HTTPError:
                    await asyncio.sleep(0.1)
        raise RuntimeError("fake target agent did not start")

    async def __aexit__(self, *exc: Any) -> None:
        if self._uvicorn is not None:
            self._uvicorn.should_exit = True
        if self._task is not None:
            try:
                await asyncio.wait_for(self._task, timeout=10.0)
            except Exception:  # noqa: BLE001
                self._task.cancel()
                try:
                    await self._task
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
