"""Evaluation Agent 契约测试公共夹具。

以真实装配（assemble）+ 真实 HTTP（uvicorn / A2A JSON-RPC）验证 VER-001~007，
不做桩替换；仅 ``BrokenStateStore`` 用于构造"持久化依赖不可用"场景。
"""

from __future__ import annotations

import asyncio
import json
import socket
import uuid
from pathlib import Path
from typing import Any

import httpx
import pytest
import uvicorn
import yaml

from evaluation_agent.assembly import EvaluationAssembly, assemble, parse_a2a_listen
from evaluation_agent.config import EvaluationDeploymentConfig, load_deployment_config
from transport_policy import loopback_service_url

SECRET_VALUE = "__YOUR_API_KEY__"
CREDENTIAL_ENV = "EVALUATION_TEST_LLM_API_KEY"


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


@pytest.fixture()
def deployment_dict(tmp_path: Path) -> dict[str, Any]:
    app_port = free_port()
    a2a_port = free_port()
    return {
        "agent": {"id": "evaluation-agent", "name": "evaluation-agent", "version": "0.1.1"},
        "listen": {"host": "127.0.0.1", "port": app_port},
        "a2a": {"interface_url": loopback_service_url("127.0.0.1", a2a_port, "/a2a/jsonrpc/")},
        "persistence": {
            "state_root": str(tmp_path / "state"),
            "checkpointer_type": "persistence",
            "db_type": "sqlite",
        },
        "workspace_root": str(tmp_path / "workspace"),
        "credentials": {"llm_api_key": {"env": CREDENTIAL_ENV, "required": True}},
    }


@pytest.fixture()
def deployment_yaml(tmp_path: Path, deployment_dict: dict[str, Any]) -> Path:
    path = tmp_path / "deployment.yaml"
    path.write_text(yaml.safe_dump(deployment_dict, allow_unicode=True), encoding="utf-8")
    return path


@pytest.fixture()
def deployment_config(deployment_dict: dict[str, Any]) -> EvaluationDeploymentConfig:
    return EvaluationDeploymentConfig.model_validate(deployment_dict)


@pytest.fixture()
def injected_credentials(monkeypatch: pytest.MonkeyPatch) -> str:
    monkeypatch.setenv(CREDENTIAL_ENV, SECRET_VALUE)
    return SECRET_VALUE


class RunningAssembly:
    """真实启动 AgentApp 与 A2A 服务端的装配句柄（测试内进程级验证）。"""

    def __init__(self, assembly: EvaluationAssembly) -> None:
        self.assembly = assembly
        self._app_server: uvicorn.Server | None = None
        self._tasks: list[asyncio.Task] = []
        config = assembly.config
        self.app_base = loopback_service_url(config.listen.host, config.listen.port)
        a2a_host, a2a_port = parse_a2a_listen(config.a2a.interface_url)
        self.a2a_rpc_url = loopback_service_url(a2a_host, a2a_port, "/a2a/jsonrpc/")

    async def __aenter__(self) -> RunningAssembly:
        config = self.assembly.config
        self._app_server = uvicorn.Server(
            uvicorn.Config(
                self.assembly.agent_app.app,
                host=config.listen.host,
                port=config.listen.port,
                log_level="warning",
            )
        )
        a2a_host, a2a_port = parse_a2a_listen(config.a2a.interface_url)
        self._tasks = [
            asyncio.create_task(self._app_server.serve()),
            asyncio.create_task(self.assembly.a2a_server.start(host=a2a_host, port=a2a_port, log_level="warning")),
        ]
        await self._wait_ready(f"{self.app_base}/health")
        await self._wait_ready(f"{self.a2a_rpc_url.rsplit('/a2a', 1)[0]}/.well-known/agent-card.json")
        return self

    async def __aexit__(self, *exc: Any) -> None:
        if self._app_server is not None:
            self._app_server.should_exit = True
        await self.assembly.a2a_server.stop()
        for task in self._tasks:
            try:
                await asyncio.wait_for(task, timeout=10.0)
            except TimeoutError:
                task.cancel()
                try:
                    await task
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
            except (asyncio.CancelledError, Exception):  # noqa: BLE001
                pass

    @staticmethod
    async def _wait_ready(url: str, timeout: float = 15.0) -> None:
        deadline = asyncio.get_event_loop().time() + timeout
        async with httpx.AsyncClient() as client:
            while asyncio.get_event_loop().time() < deadline:
                try:
                    await client.get(url, timeout=1.0)
                    return
                except httpx.HTTPError:
                    await asyncio.sleep(0.1)
        raise RuntimeError(f"server did not start: {url}")


@pytest.fixture()
async def running_assembly(deployment_config: EvaluationDeploymentConfig, injected_credentials: str):
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        yield running


# ---------------------------------------------------------------- A2A 客户端


def a2a_message(text: str, context_id: str, task_id: str | None = None) -> dict[str, Any]:
    message: dict[str, Any] = {
        "role": "user",
        "parts": [{"kind": "text", "text": text}],
        "messageId": uuid.uuid4().hex,
        "contextId": context_id,
        "kind": "message",
    }
    if task_id:
        message["taskId"] = task_id
    return message


async def a2a_jsonrpc(client: httpx.AsyncClient, rpc_url: str, method: str, params: dict[str, Any]) -> httpx.Response:
    return await client.post(
        rpc_url,
        json={"jsonrpc": "2.0", "id": uuid.uuid4().hex, "method": method, "params": params},
        timeout=10.0,
    )


async def a2a_send(client: httpx.AsyncClient, rpc_url: str, text: str, context_id: str) -> httpx.Response:
    return await a2a_jsonrpc(client, rpc_url, "message/send", {"message": a2a_message(text, context_id)})


async def a2a_cancel(client: httpx.AsyncClient, rpc_url: str, task_id: str) -> httpx.Response:
    return await a2a_jsonrpc(client, rpc_url, "tasks/cancel", {"id": task_id})


async def a2a_stream_collect(
    client: httpx.AsyncClient,
    rpc_url: str,
    text: str,
    context_id: str,
    on_event: Any = None,
) -> str:
    """发起 message/stream 并收集 SSE 原文直到流结束。

    a2a-sdk 1.0.0 不允许为新 Task 预指派 taskId（TaskNotFoundError），
    Task 标识从流的首个事件（Task 快照）经 ``on_event`` 回调取出。
    """
    body = {
        "jsonrpc": "2.0",
        "id": uuid.uuid4().hex,
        "method": "message/stream",
        "params": {"message": a2a_message(text, context_id)},
    }
    chunks: list[str] = []
    async with client.stream("POST", rpc_url, json=body, timeout=httpx.Timeout(20.0, read=20.0)) as response:
        async for line in response.aiter_lines():
            if line.startswith("data:"):
                data = line[5:].strip()
                chunks.append(data)
                if on_event is not None:
                    try:
                        on_event(json.loads(data))
                    except json.JSONDecodeError:
                        pass
    return "\n".join(chunks)


def task_id_from_event(event: dict[str, Any]) -> str | None:
    """从 A2A 流事件中提取 Task 标识（Task 快照或状态/产物事件）。"""
    result = event.get("result")
    if not isinstance(result, dict):
        return None
    if result.get("kind") == "task" and isinstance(result.get("id"), str):
        return result["id"]
    task_id = result.get("taskId") or result.get("task_id")
    return task_id if isinstance(task_id, str) else None


async def post_query(app_base: str, conversation_id: str, text: str) -> list[dict[str, Any]]:
    """调用 AgentApp /query（SSE），返回解析后的消息块。"""
    chunks: list[dict[str, Any]] = []
    async with httpx.AsyncClient() as client:
        async with client.stream(
            "POST",
            f"{app_base}/query",
            json={"messages": [{"role": "user", "content": text}], "conversation_id": conversation_id},
            timeout=10.0,
        ) as response:
            if response.status_code != 200:
                raise AssertionError(f"evaluation query failed: {response.status_code}")
            async for line in response.aiter_lines():
                if line.startswith("data:"):
                    chunks.append(json.loads(line[5:].strip()))
    return chunks


def load_config(yaml_path: Path) -> EvaluationDeploymentConfig:
    return load_deployment_config(yaml_path)
