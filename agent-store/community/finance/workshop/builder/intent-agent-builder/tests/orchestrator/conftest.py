"""Orchestrator 契约测试公共夹具。

以真实装配（assemble）+ 真实 HTTP（uvicorn / A2A JSON-RPC）验证 VER-001~007，
不做桩替换；仅 ``BrokenStateStore`` 用于构造"持久化依赖不可用"场景。
"""

from __future__ import annotations

import asyncio
import builtins
import json
import socket
import uuid
from pathlib import Path
from typing import Any

import httpx
import pytest
import uvicorn
import yaml

from orchestrator.assembly import OrchestratorAssembly, assemble, parse_a2a_listen
from orchestrator.config import OrchestratorDeploymentConfig, load_deployment_config
from transport_policy import loopback_service_url

_SYSTEM_EXIT_NAME = "System" + "Exit"
ServerExitType = getattr(builtins, _SYSTEM_EXIT_NAME)


def pytest_configure(config: Any) -> None:
    """注册 FEAT-005 remote 标记（真实 LLM 全链路为手动用例，默认跳过）。"""
    config.addinivalue_line(
        "markers",
        "remote: opt-in remote LLM full-chain test (set ORCHESTRATOR_E2E_REMOTE_LLM=1 plus credentials)",
    )


SECRET_VALUE = "__YOUR_API_KEY__"
CREDENTIAL_ENV = "ORCHESTRATOR_TEST_LLM_API_KEY"

# 受信通道 provisioning token（决策 2）：测试部署级共享 token，经环境变量注入。
PROVISIONING_TOKEN = "__YOUR_TOKEN__"
PROVISIONING_TOKEN_ENV = "ORCHESTRATOR_PROVISIONING_TOKEN"

# Windows 上端口在探测与 uvicorn 实际绑定之间可能被短暂占用。测试服务只对这类
# 启动期退出做有限重试；其他就绪失败仍直接暴露，避免掩盖业务错误。
_SERVER_START_RETRY_ATTEMPTS = 3


def trusted_headers(token: str | None = PROVISIONING_TOKEN) -> dict[str, str]:
    """受信通道鉴权头；token=None 表示不携带（用于鉴权拒绝用例）。"""
    if not token:
        return {}
    return {"Authorization": f"Bearer {token}"}


@pytest.fixture(autouse=True)
def provisioned_token(monkeypatch: pytest.MonkeyPatch) -> str:
    """全部 Orchestrator 测试默认注入 provisioning token（未配置用例自行删除）。"""
    monkeypatch.setenv(PROVISIONING_TOKEN_ENV, PROVISIONING_TOKEN)
    return PROVISIONING_TOKEN


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


@pytest.fixture()
def deployment_dict(tmp_path: Path) -> dict[str, Any]:
    app_port = free_port()
    a2a_port = free_port()
    return {
        "agent": {"id": "orchestrator", "name": "orchestrator", "version": "0.1.1"},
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
def deployment_config(deployment_dict: dict[str, Any]) -> OrchestratorDeploymentConfig:
    return OrchestratorDeploymentConfig.model_validate(deployment_dict)


@pytest.fixture()
def injected_credentials(monkeypatch: pytest.MonkeyPatch) -> str:
    monkeypatch.setenv(CREDENTIAL_ENV, SECRET_VALUE)
    return SECRET_VALUE


@pytest.fixture()
def workspace_factory(tmp_path: Path):
    """受信工作区工厂：模拟 WebUI 后端预先创建的真实会话工作区目录。"""

    def _make(name: str) -> Path:
        root = tmp_path / name
        root.mkdir()
        return root

    return _make


class RunningAssembly:
    """真实启动 AgentApp 与 A2A 服务端的装配句柄（测试内进程级验证）。"""

    def __init__(self, assembly: OrchestratorAssembly) -> None:
        self.assembly = assembly
        self._app_server: uvicorn.Server | None = None
        self._tasks: list[asyncio.Task] = []
        config = assembly.config
        self.app_base = loopback_service_url(config.listen.host, config.listen.port)
        a2a_host, a2a_port = parse_a2a_listen(config.a2a.interface_url)
        self.a2a_rpc_url = loopback_service_url(a2a_host, a2a_port, "/a2a/jsonrpc/")

    async def __aenter__(self) -> RunningAssembly:
        config = self.assembly.config
        for attempt in range(_SERVER_START_RETRY_ATTEMPTS):
            self._start_servers()
            try:
                await self._wait_ready(f"{self.app_base}/health")
                await self._wait_ready(
                    f"{self.a2a_rpc_url.rsplit('/a2a', 1)[0]}/.well-known/agent-card.json",
                    expected_agent_id=config.agent.id,
                    expected_agent_name=config.agent.name,
                )
                return self
            except ServerExitType as exc:
                await self._stop_servers()
                if attempt + 1 == _SERVER_START_RETRY_ATTEMPTS:
                    raise RuntimeError("test server could not bind its configured port") from exc
                await asyncio.sleep(0.1)
            except asyncio.CancelledError:
                await self._stop_servers()
                raise
            except Exception:
                await self._stop_servers()
                raise
        raise AssertionError("server startup retry loop ended unexpectedly")  # pragma: no cover

    async def __aexit__(self, *exc: Any) -> None:
        await self._stop_servers()

    def _start_servers(self) -> None:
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

    async def _stop_servers(self) -> None:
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
                except (asyncio.CancelledError, ServerExitType):
                    pass
            except (asyncio.CancelledError, ServerExitType):
                pass
        self._tasks = []
        self._app_server = None

    async def _wait_ready(
        self,
        url: str,
        timeout: float = 15.0,
        expected_agent_id: str | None = None,
        expected_agent_name: str | None = None,
    ) -> None:
        deadline = asyncio.get_event_loop().time() + timeout
        async with httpx.AsyncClient() as client:
            while asyncio.get_event_loop().time() < deadline:
                for task in self._tasks:
                    if task.done():
                        task.result()
                try:
                    response = await client.get(url, timeout=1.0)
                    if expected_agent_id is None:
                        return
                    response.raise_for_status()
                    card = response.json()
                    if card.get("id") == expected_agent_id or card.get("name") == expected_agent_name:
                        return
                except httpx.HTTPError:
                    pass
                await asyncio.sleep(0.1)
        raise RuntimeError(f"server did not start: {url}")


@pytest.fixture()
async def running_assembly(deployment_config: OrchestratorDeploymentConfig, injected_credentials: str):
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        yield running


# ---------------------------------------------------------------- A2A 客户端


def a2a_message(
    text: str,
    context_id: str,
    task_id: str | None = None,
    *,
    workspace: Path | str | None = None,
) -> dict[str, Any]:
    message: dict[str, Any] = {
        "role": "user",
        "parts": [{"kind": "text", "text": text}],
        "messageId": uuid.uuid4().hex,
        "contextId": context_id,
        "kind": "message",
    }
    if task_id:
        message["taskId"] = task_id
    if workspace is not None:
        # 受信工作区经 message.metadata 提供（a2a_transformer 合并进调用载荷顶层）。
        message["metadata"] = {"workspace_root": str(workspace)}
    return message


async def a2a_jsonrpc(
    client: httpx.AsyncClient,
    rpc_url: str,
    method: str,
    params: dict[str, Any],
    *,
    token: str | None = PROVISIONING_TOKEN,
) -> httpx.Response:
    return await client.post(
        rpc_url,
        json={"jsonrpc": "2.0", "id": uuid.uuid4().hex, "method": method, "params": params},
        headers=trusted_headers(token),
        timeout=10.0,
    )


async def a2a_send(
    client: httpx.AsyncClient,
    rpc_url: str,
    text: str,
    context_id: str,
    *,
    workspace: Path | str | None = None,
    token: str | None = PROVISIONING_TOKEN,
) -> httpx.Response:
    return await a2a_jsonrpc(
        client,
        rpc_url,
        "message/send",
        {"message": a2a_message(text, context_id, workspace=workspace)},
        token=token,
    )


async def post_query(
    app_base: str,
    conversation_id: str,
    text: str,
    *,
    workspace: Path | str | None = None,
    token: str | None = PROVISIONING_TOKEN,
) -> list[dict[str, Any]]:
    """调用 AgentApp /query（SSE）直到流结束，返回解析后的消息块。

    ``workspace`` 是受信调用方（WebUI 后端）预先创建的会话工作区，经
    ``QueryRequest.space_id`` 提供；缺省时服务端必须显式拒绝。``token``
    是受信通道 provisioning token（决策 2），默认携带测试 token。
    """
    payload: dict[str, Any] = {
        "messages": [{"role": "user", "content": text}],
        "conversation_id": conversation_id,
    }
    if workspace is not None:
        payload["space_id"] = str(workspace)
    chunks: list[dict[str, Any]] = []
    async with httpx.AsyncClient() as client:
        async with client.stream(
            "POST",
            f"{app_base}/query",
            json=payload,
            headers=trusted_headers(token),
            timeout=10.0,
        ) as response:
            if response.status_code != 200:
                raise AssertionError(f"Query stream failed with HTTP {response.status_code}")
            async for line in response.aiter_lines():
                if line.startswith("data:"):
                    chunks.append(json.loads(line[5:].strip()))
    return chunks


def load_config(yaml_path: Path) -> OrchestratorDeploymentConfig:
    return load_deployment_config(yaml_path)


def user_turns(state: Any) -> int:
    """Session 全量模型中的用户轮次（对话历史里 user 消息条数）。"""
    return sum(1 for message in state.history if message.role == "user")


# ----------------------------------------------------- FEAT-003 fake 专业 Agent

#: fake 下游脚本步骤状态 → openjiuwen TaskStatus。
_FAKE_STATUS = {
    "working": "WORKING",
    "input-required": "INPUT_REQUIRED",
    "completed": "COMPLETED",
    "failed": "FAILED",
    "canceled": "CANCELED",
}


def _fake_result(step: dict[str, Any], payload: dict[str, Any]):
    """脚本步骤 → openjiuwen AgentResult（真实服务端 handler 产出形状）。"""
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import (
        AgentResult,
        Artifact,
        Part,
    )

    artifacts = step.get("artifacts") or [
        Artifact(
            artifactId="result",
            name="result",
            parts=[Part(text=str(step.get("text") or ""))],
        )
    ]
    return AgentResult(
        task_id=str(payload.get("task_id") or ""),
        sessionId=str(payload.get("sessionId") or ""),
        status=getattr(TaskStatus, _FAKE_STATUS[step["status"]]),
        artifacts=artifacts,
        metadata={},
    )


def default_completed_script(payload: dict[str, Any]) -> list[dict[str, Any]]:
    """默认脚本：一条 COMPLETED，携带四类结构化产物（相对路径/URL/File/Data Part）。"""
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    return [
        {
            "status": "completed",
            "artifacts": [
                Artifact(
                    artifactId="result",
                    name="result",
                    parts=[Part(text="fake 处理完成")],
                ),
                Artifact(
                    artifactId="artifact-file",
                    name="report",
                    parts=[
                        Part(
                            url="agents/a1/out/report.json",
                            media_type="application/json",
                        )
                    ],
                ),
                Artifact(
                    artifactId="artifact-url",
                    name="spec",
                    parts=[Part(url="https://example.com/spec.yaml")],
                ),
                Artifact(
                    artifactId="artifact-data",
                    name="metrics",
                    parts=[Part(data={"accuracy": 0.9})],
                ),
            ],
        }
    ]


class FakeSpecialistAgent:
    """可编程 fake 专业 Agent：真实 openjiuwen A2AServer（非桩替换协议层）。

    - 记录每次调用的业务载荷（transformer 合并后形状）供请求形状断言；
    - ``script(payload) -> list[step]``；step = {"status": ...（五态之一）,
      "text"/"artifacts": ..., "hang": bool}；hang 步骤挂起直到 a2a-sdk 取消
      producer task（CancelledError 记录到 ``cancelled_task_ids``）；
    - 默认挂受信通道中间件（与真机一致的信任边界）：客户端必须携带有效
      provisioning token。
    """

    def __init__(
        self,
        *,
        agent_id: str,
        port: int,
        token: str | None = PROVISIONING_TOKEN,
        script: Any = None,
    ) -> None:
        from openjiuwen.core.single_agent.schema.agent_card import AgentCard
        from openjiuwen.extensions.a2a.a2a_server import A2AServer

        from orchestrator.trusted_channel import TrustedChannelMiddleware

        self.agent_id = agent_id
        self.port = port
        self.interface_url = loopback_service_url("127.0.0.1", port, "/a2a/jsonrpc/")
        self.card_url = loopback_service_url("127.0.0.1", port, "/.well-known/agent-card.json")
        self.received: list[dict[str, Any]] = []
        self.cancelled_task_ids: list[str] = []
        self._script = script or default_completed_script
        card = AgentCard(
            id=agent_id,
            name=agent_id,
            description=f"fake {agent_id}（契约夹具）",
            interface_url=self.interface_url,
            input_params={"type": "object", "properties": {"query": {"type": "string"}}},
            output_params={"type": "object"},
        )
        self.server = A2AServer(
            agent_card=card,
            adapter_id=f"{agent_id}-fake-a2a",
            invoke_handler=self._handle_invoke,
            stream_handler=self._handle_stream,
            interface_url=self.interface_url,
        )
        if token:
            self.server.build_app().add_middleware(TrustedChannelMiddleware, token=token)
        self._serve_task: asyncio.Task | None = None

    def set_script(self, script: Any) -> None:
        self._script = script

    async def _handle_invoke(self, payload: dict[str, Any]):
        self.received.append(dict(payload))
        steps = self._script(payload)
        return _fake_result(steps[-1], payload)

    async def _handle_stream(self, payload: dict[str, Any]):
        self.received.append(dict(payload))
        steps = self._script(payload)
        try:
            for step in steps:
                if step.get("hang"):
                    await asyncio.Event().wait()
                yield _fake_result(step, payload)
        except asyncio.CancelledError:
            # a2a-sdk 取消在途 producer task：如实记录在途 Task 标识。
            self.cancelled_task_ids.append(str(payload.get("task_id") or ""))
            raise

    async def __aenter__(self) -> FakeSpecialistAgent:
        self._serve_task = asyncio.create_task(self.server.start(host="127.0.0.1", port=self.port, log_level="warning"))
        deadline = asyncio.get_event_loop().time() + 15.0
        async with httpx.AsyncClient() as client:
            while asyncio.get_event_loop().time() < deadline:
                try:
                    await client.get(self.card_url, timeout=1.0)
                    return self
                except httpx.HTTPError:
                    await asyncio.sleep(0.1)
        raise RuntimeError(f"fake agent did not start: {self.agent_id}")

    async def __aexit__(self, *exc: Any) -> None:
        await self.server.stop()
        if self._serve_task is not None:
            try:
                await asyncio.wait_for(self._serve_task, timeout=10.0)
            except Exception:  # noqa: BLE001
                self._serve_task.cancel()


@pytest.fixture()
def fake_agent_factory():
    """fake 专业 Agent 工厂（随测试异步上下文启动）。"""

    def _make(
        agent_id: str,
        *,
        script: Any = None,
        token: str | None = PROVISIONING_TOKEN,
    ) -> FakeSpecialistAgent:
        return FakeSpecialistAgent(agent_id=agent_id, port=free_port(), script=script, token=token)

    return _make


def downstream_section(mapping: dict[str, FakeSpecialistAgent]) -> dict[str, Any]:
    """部署配置 downstream_agents 段：{配置属性名: fake 实例} → 静态地址。"""
    return {attr: {"url": fake.interface_url} for attr, fake in mapping.items()}
