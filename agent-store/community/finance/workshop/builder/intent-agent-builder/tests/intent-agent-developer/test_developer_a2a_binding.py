"""FEAT-005 / T002（TEST-002）：Intent Agent Developer A2A 服务端薄绑定契约测试。

真实装配形态：``create_a2a_server`` 产出的真实 openjiuwen A2AServer（非桩
替换协议层），经 Orchestrator 生产同款 ``SpecialistA2AClient`` 真实调用，
验证 A2A 调用到达业务实例（VER-001 前段）且五态/反问映射正确：

- COMPLETED：成功业务返回，携带结构化 Data Part（过通信层完成门禁）；
- INPUT_REQUIRED：业务 NEEDS_INPUT → 等待输入（反问列出缺失输入）；
- FAILED：业务异常如实映射（文本只含异常类型名），不伪装为成功；
- CANCELED：协议原生取消传播到在途业务调用（producer task 取消语义）；
- WORKING：流式首帧为工作中进度。

PR #27 评审修正（Major A）回归：受信工作区与材料引用接线——
``workspace_root`` 缺失/非绝对/不存在显式拒绝（反问，业务不被调用）；
``material_refs`` 经安全解析（拒绝绝对路径/逃逸）落到业务输入
（``material_refs``/``workspace_root``/``artifact_root`` 字段与 query
附录的相对引用清单）；绝对路径只进程内使用，不进入 query 与响应。
"""

from __future__ import annotations

import asyncio
import socket
import uuid
from pathlib import Path
from typing import Any

import httpx
import pytest
from developer.a2a_binding import create_a2a_server

from orchestrator.a2a.client import (
    DownstreamCallFailedError,
    DownstreamState,
    SpecialistA2AClient,
)
from orchestrator.config import DownstreamAgentsSection
from orchestrator.session.state import AGENT_ID_INTENT_AGENT_DEVELOPER

AGENT_ROOT = Path(__file__).resolve().parents[2]


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


class RecordingDeveloperAgent:
    """业务实例替身：记录调用到达（真实实例的到达证明见 test_real_*）。"""

    def __init__(self) -> None:
        self.calls: list[tuple[dict[str, Any], Any]] = []
        self.cancelled = False
        self.scripted: dict[str, Any] = {}
        self.hang_on: set[str] = set()

    async def invoke(self, inputs: dict[str, Any], *, session: Any = None) -> Any:
        self.calls.append((dict(inputs), session))
        query = str(inputs.get("query") or "")
        if query in self.hang_on or any(query.startswith(k) for k in self.hang_on):
            try:
                await asyncio.Event().wait()
            except asyncio.CancelledError:
                self.cancelled = True
                raise
        if query in self.scripted:
            return self.scripted[query]
        for key, value in self.scripted.items():
            if query.startswith(key):
                return value
        return {"status": "SUCCESS", "output": {"artifact": "agents/demo"}}


class RunningA2AServer:
    """测试内进程级真实 A2A 服务端句柄（与 FEAT-003 夹具同一形态）。"""

    def __init__(self, server: Any, port: int) -> None:
        self.server = server
        self.port = port
        self.interface_url = f"http://127.0.0.1:{port}/a2a/jsonrpc/"
        self.card_url = f"http://127.0.0.1:{port}/.well-known/agent-card.json"
        self._task: asyncio.Task | None = None

    async def __aenter__(self) -> RunningA2AServer:
        self._task = asyncio.create_task(self.server.start(host="127.0.0.1", port=self.port, log_level="warning"))
        deadline = asyncio.get_event_loop().time() + 15.0
        async with httpx.AsyncClient() as client:
            while asyncio.get_event_loop().time() < deadline:
                try:
                    await client.get(self.card_url, timeout=1.0)
                    return self
                except httpx.HTTPError:
                    await asyncio.sleep(0.1)
        raise RuntimeError("a2a server did not start")

    async def __aexit__(self, *exc: Any) -> None:
        await self.server.stop()
        if self._task is not None:
            try:
                await asyncio.wait_for(self._task, timeout=10.0)
            except Exception:  # noqa: BLE001
                self._task.cancel()


@pytest.fixture()
def workspace(tmp_path: Path) -> Path:
    root = tmp_path / "workspace"
    root.mkdir()
    (root / "requirements").mkdir()
    (root / "requirements" / "intents.csv").write_text(
        "intent_name,intent_description\npay_bill,Pay a bill\n", encoding="utf-8"
    )
    return root


@pytest.fixture()
def agent() -> RecordingDeveloperAgent:
    return RecordingDeveloperAgent()


@pytest.fixture()
async def running(agent: RecordingDeveloperAgent):
    port = _free_port()
    server = create_a2a_server(agent, interface_url=f"http://127.0.0.1:{port}/a2a/jsonrpc/")
    async with RunningA2AServer(server, port) as handle:
        yield handle


@pytest.fixture()
async def client(running: RunningA2AServer):
    client = SpecialistA2AClient(
        endpoints=DownstreamAgentsSection.model_validate({"intent_agent_developer": {"url": running.interface_url}}),
        request_timeout_seconds=15.0,
    )
    yield client
    await client.aclose()


async def test_agent_card_served(running: RunningA2AServer) -> None:
    async with httpx.AsyncClient() as http:
        response = await http.get(running.card_url, timeout=5.0)
    assert response.status_code == 200
    assert response.json()["name"] == "intent-agent-developer"


async def test_a2a_call_reaches_business_instance_with_workspace_context(
    agent: RecordingDeveloperAgent, client: SpecialistA2AClient, workspace: Path
) -> None:
    """COMPLETED + Major A：材料引用经受信工作区解析后到达业务输入。

    - ``inputs["material_refs"]``：相对 locator + 进程内绝对 path（工作区内）；
    - ``inputs["workspace_root"]``/``inputs["artifact_root"]``：受信工作区与
      产物写入根目录（``agents/``，绝对路径只进程内使用）；
    - query 附录携带相对引用清单，不含服务端绝对路径。
    """
    event = await client.call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="组装 Intent Agent 产物",
        session_id="bs-t002-build",
        workspace_root=str(workspace),
        material_refs=[{"kind": "workspace-path", "locator": "requirements/intents.csv"}],
        extra_metadata={"router_type": "vector_similarity"},
    )
    assert event.state is DownstreamState.COMPLETED
    assert event.handover.data_parts, "COMPLETED 必须携带结构化 Data Part"
    assert event.handover.data_parts[0]["status"] == "SUCCESS"

    inputs, session = agent.calls[0]
    # sessionId 映射为真实 openJiuwen Session 对象（业务 invoke 只接受 Session）。
    assert session is not None and session.get_session_id() == "bs-t002-build"
    # 非传输键并入业务 inputs（既有 data 合并语义）。
    assert inputs["router_type"] == "vector_similarity"
    # Major A：材料引用到达业务输入（locator + 工作区内绝对 path）。
    assert inputs["material_refs"] == [
        {
            "kind": "workspace-path",
            "locator": "requirements/intents.csv",
            "path": str((workspace / "requirements" / "intents.csv").resolve()),
        }
    ]
    assert inputs["workspace_root"] == str(workspace)
    assert inputs["artifact_root"] == str(workspace / "agents")
    # query 附录：相对引用清单；绝对路径不进入 query（不进 prompt/消息）。
    assert "requirements/intents.csv" in inputs["query"]
    assert "agents/" in inputs["query"]
    assert str(workspace) not in inputs["query"]


async def test_a2a_missing_workspace_root_is_rejected_without_business_call(
    agent: RecordingDeveloperAgent, client: SpecialistA2AClient
) -> None:
    """Major A：workspace_root 缺失 → 显式拒绝（反问），业务不被调用。"""
    event = await client.call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="组装 Intent Agent 产物",
        session_id="bs-t002-no-workspace",
    )
    assert event.state is DownstreamState.WAITING_INPUT
    assert "workspace" in event.text
    assert not agent.calls, "缺受信工作区时业务不得被调用"


async def test_a2a_forged_workspace_root_is_rejected(
    agent: RecordingDeveloperAgent, client: SpecialistA2AClient, workspace: Path
) -> None:
    """Major A：伪造 workspace_root（非绝对/不存在）→ 显式拒绝，业务不被调用。"""
    relative = await client.call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="组装",
        session_id="bs-t002-relative-ws",
        workspace_root="relative/fake-workspace",
    )
    assert relative.state is DownstreamState.WAITING_INPUT
    missing = await client.call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="组装",
        session_id="bs-t002-missing-ws",
        workspace_root=str(workspace / "does-not-exist"),
    )
    assert missing.state is DownstreamState.WAITING_INPUT
    assert not agent.calls, "伪造工作区时业务不得被调用"


async def test_a2a_unsafe_material_ref_rejected_over_raw_protocol(
    agent: RecordingDeveloperAgent, running: RunningA2AServer, workspace: Path
) -> None:
    """Major A：逃逸材料引用经原始协议直达（绕过客户端校验）也被显式拒绝。"""
    message = {
        "role": "user",
        "parts": [{"kind": "text", "text": "组装"}],
        "messageId": uuid.uuid4().hex,
        "contextId": "bs-t002-escape",
        "kind": "message",
        "metadata": {
            "workspace_root": str(workspace),
            "material_refs": [{"kind": "workspace-path", "locator": "../escape.txt"}],
        },
    }
    async with httpx.AsyncClient() as http:
        response = await http.post(
            running.interface_url,
            json={
                "jsonrpc": "2.0",
                "id": uuid.uuid4().hex,
                "method": "message/send",
                "params": {"message": message},
            },
            timeout=15.0,
        )
    payload = response.json()
    assert "error" not in payload, payload
    state = payload["result"]["status"]["state"]
    assert state in ("input-required", "TASK_STATE_INPUT_REQUIRED", "INPUT_REQUIRED"), state
    assert not agent.calls, "逃逸材料引用时业务不得被调用"


async def test_a2a_needs_input_maps_to_waiting_with_question(
    agent: RecordingDeveloperAgent, client: SpecialistA2AClient, workspace: Path
) -> None:
    """INPUT_REQUIRED：业务 NEEDS_INPUT → 等待输入（反问列出缺失输入）。"""
    agent.scripted["缺输入"] = {
        "status": "NEEDS_INPUT",
        "missing_inputs": ["router.type", "standard_intents.jsonl"],
    }
    event = await client.call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="缺输入",
        session_id="bs-t002-clarify",
        workspace_root=str(workspace),
    )
    assert event.state is DownstreamState.WAITING_INPUT
    assert "router.type" in event.text
    assert agent.calls, "调用必须到达业务实例"


async def test_a2a_business_error_maps_to_failed(workspace: Path) -> None:
    """FAILED：业务异常如实映射为失败终态（客户端上抛），不伪装为成功。"""

    class RaisingAgent(RecordingDeveloperAgent):
        async def invoke(self, inputs, *, session=None):
            raise RuntimeError("boom")

    port = _free_port()
    server = create_a2a_server(RaisingAgent(), interface_url=f"http://127.0.0.1:{port}/a2a/jsonrpc/")
    async with RunningA2AServer(server, port) as handle:
        raising_client = SpecialistA2AClient(
            endpoints=DownstreamAgentsSection.model_validate({"intent_agent_developer": {"url": handle.interface_url}}),
            request_timeout_seconds=15.0,
        )
        try:
            with pytest.raises(DownstreamCallFailedError) as captured:
                await raising_client.call(
                    AGENT_ID_INTENT_AGENT_DEVELOPER,
                    goal="触发异常",
                    session_id="bs-t002-failed",
                    workspace_root=str(workspace),
                )
            assert "RuntimeError" in str(captured.value.detail.message)
        finally:
            await raising_client.aclose()


async def test_a2a_stream_reports_working_then_terminal(
    agent: RecordingDeveloperAgent, client: SpecialistA2AClient, workspace: Path
) -> None:
    """WORKING：流式调用首帧为工作中进度，随后到达终态。"""
    states: list[DownstreamState] = []
    async for event in client.stream_call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="组装",
        session_id="bs-t002-stream",
        workspace_root=str(workspace),
    ):
        states.append(event.state)
    assert states[0] is DownstreamState.WORKING
    assert states[-1] is DownstreamState.COMPLETED


async def test_a2a_cancel_propagates_to_business_call(
    agent: RecordingDeveloperAgent, client: SpecialistA2AClient, workspace: Path
) -> None:
    """CANCELED：协议原生取消传播到在途业务调用（producer task 取消语义）。"""
    agent.hang_on.add("挂起构建")
    task_id = ""
    terminal: DownstreamState | None = None
    async for event in client.stream_call(
        AGENT_ID_INTENT_AGENT_DEVELOPER,
        goal="挂起构建",
        session_id="bs-t002-cancel",
        workspace_root=str(workspace),
    ):
        if event.task_id and not task_id:
            task_id = event.task_id
            assert await client.cancel_task(AGENT_ID_INTENT_AGENT_DEVELOPER, task_id)
        if event.state is not DownstreamState.WORKING:
            terminal = event.state
    assert terminal is DownstreamState.CANCELLED
    assert agent.cancelled, "取消未传播到在途业务调用"


async def test_a2a_produced_artifact_handed_over_as_relative_ref(
    workspace: Path,
) -> None:
    """Major A/B 前段：业务调用期间工作区 agents/ 下新生成的产物以相对引用交接。

    用真实文件副作用的业务替身（在受信工作区真实写入产物目录）验证绑定的
    产物交接映射；真实 Developer 全链路产物生成见 E2E（VER-001）。
    """

    class WritingAgent(RecordingDeveloperAgent):
        async def invoke(self, inputs, *, session=None):
            await super().invoke(inputs, session=session)
            artifact = Path(inputs["artifact_root"]) / "demo-v1"
            artifact.mkdir(parents=True)
            (artifact / "config").mkdir()
            (artifact / "config" / "intent-agent.yaml").write_text("schema_version: '1'\n", encoding="utf-8")
            return {"status": "SUCCESS"}

    port = _free_port()
    server = create_a2a_server(WritingAgent(), interface_url=f"http://127.0.0.1:{port}/a2a/jsonrpc/")
    async with RunningA2AServer(server, port) as handle:
        client = SpecialistA2AClient(
            endpoints=DownstreamAgentsSection.model_validate({"intent_agent_developer": {"url": handle.interface_url}}),
            request_timeout_seconds=15.0,
        )
        try:
            event = await client.call(
                AGENT_ID_INTENT_AGENT_DEVELOPER,
                goal="组装",
                session_id="bs-t002-artifact",
                workspace_root=str(workspace),
            )
        finally:
            await client.aclose()
    assert event.state is DownstreamState.COMPLETED
    locators = [ref.locator for ref in event.handover.refs]
    assert "agents/demo-v1" in locators, locators
    assert "agents/demo-v1" in event.text
    assert str(workspace) not in event.text


async def test_real_developer_agent_assembles_into_a2a_server(workspace: Path) -> None:
    """真实工厂产物可装配进 A2A 服务端；调用到达真实业务实例（无模型配置时 真实 invoke 失败 → 如实 FAILED，证明到达的是真实业务实例而非替身）。"""
    from developer import create_developer_agent

    agent = create_developer_agent(AGENT_ROOT)
    port = _free_port()
    server = create_a2a_server(agent, interface_url=f"http://127.0.0.1:{port}/a2a/jsonrpc/")
    async with RunningA2AServer(server, port) as handle:
        client = SpecialistA2AClient(
            endpoints=DownstreamAgentsSection.model_validate({"intent_agent_developer": {"url": handle.interface_url}}),
            request_timeout_seconds=15.0,
        )
        try:
            with pytest.raises(DownstreamCallFailedError):
                await client.call(
                    AGENT_ID_INTENT_AGENT_DEVELOPER,
                    goal="组装 Intent Agent",
                    session_id="bs-t002-real",
                    workspace_root=str(workspace),
                )
        finally:
            await client.aclose()


def test_augment_query_lists_references_without_catalog_content(tmp_path):
    """纯引用通道（所有者决策）：query 附录只含相对引用与用法说明。

    清单内容不内联进业务消息上下文——LLM 经 @workspace: 引用传参、
    服务端受信解析（真实联调曾依赖内联通道，按更大清单规模下的
    可扩展性收敛为纯引用通道）。
    """
    from developer.a2a_binding import _augment_query

    catalog = tmp_path / "requirements"
    catalog.mkdir()
    jsonl = catalog / "intents.jsonl"
    jsonl.write_text('{"intent_name": "财富", "intent_description": "财富管理"}\n', encoding="utf-8")

    materials = [
        {"kind": "workspace-path", "locator": "requirements/intents.jsonl", "path": str(jsonl)},
    ]
    text = _augment_query("构建意图 Agent", materials)
    assert "requirements/intents.jsonl" in text, "相对引用应列出"
    assert "@workspace:" in text, "应说明引用形态用法"
    assert "财富管理" not in text, "清单内容不得进入 query 文本"
