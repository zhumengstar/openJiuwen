"""FEAT-005 / T001（TEST-001）：Intent Ingestion A2A 服务端薄绑定契约测试。

真实装配形态：``create_a2a_server`` 产出的真实 openjiuwen A2AServer（非桩
替换协议层），经 Orchestrator 生产同款 ``SpecialistA2AClient`` 真实调用，
验证 A2A 调用到达业务实例（VER-001 前段）且五态/反问映射正确：

- COMPLETED：成功业务响应，携带结构化 Data Part（过通信层完成门禁）；
- INPUT_REQUIRED：业务输入不足/材料问题 → 等待输入（反问，用户可读文本）；
- FAILED：集成失败如实映射，不伪装为成功；
- CANCELED：业务任务停止（``stopped``）如实映射为取消；
- WORKING：流式首帧为工作中进度。
"""

from __future__ import annotations

import asyncio
import csv
import socket
from pathlib import Path
from typing import Any

import httpx
import pytest

from intent_ingestion import IntentIngestionService
from intent_ingestion.runtime import AgentResponse, IntentIngestionAgent
from intent_ingestion.runtime.a2a_binding import create_a2a_server, main
from orchestrator.a2a.client import (
    DownstreamCallFailedError,
    DownstreamState,
    SpecialistA2AClient,
)
from orchestrator.config import DownstreamAgentsSection
from orchestrator.session.state import AGENT_ID_INTENT_INGESTION


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


class RecordingIngestionAgent(IntentIngestionAgent):
    """真实业务实例 + 调用记录（证明 A2A 调用到达业务实例）。"""

    def __init__(self, storage_root: Path, material_root: Path) -> None:
        super().__init__(
            IntentIngestionService(storage_root),
            allowed_material_roots=(material_root,),
        )
        self.calls: list[tuple[str, list[Any], dict[str, Any], str | None]] = []
        self.scripted: dict[str, AgentResponse] = {}

    async def handle(
        self,
        message: str,
        attachments=None,
        data=None,
        *,
        conversation_id: str | None = None,
    ) -> AgentResponse:
        self.calls.append((message, list(attachments or ()), dict(data or {}), conversation_id))
        if message in self.scripted:
            return self.scripted[message]
        return await super().handle(message, attachments, data, conversation_id=conversation_id)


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
def agent(tmp_path: Path) -> RecordingIngestionAgent:
    return RecordingIngestionAgent(tmp_path / "state", tmp_path)


@pytest.fixture()
async def running(agent: RecordingIngestionAgent):
    port = _free_port()
    server = create_a2a_server(agent, interface_url=f"http://127.0.0.1:{port}/a2a/jsonrpc/")
    async with RunningA2AServer(server, port) as handle:
        yield handle


@pytest.fixture()
async def client(running: RunningA2AServer):
    client = SpecialistA2AClient(
        endpoints=DownstreamAgentsSection.model_validate({"intent_ingestion": {"url": running.interface_url}}),
        request_timeout_seconds=15.0,
    )
    yield client
    await client.aclose()


def _write_intent_csv(path: Path) -> None:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerow(("卡业务", "银行卡相关服务", "卡业务"))


async def test_agent_card_served(running: RunningA2AServer) -> None:
    async with httpx.AsyncClient() as http:
        response = await http.get(running.card_url, timeout=5.0)
    assert response.status_code == 200
    card = response.json()
    assert card["name"] == "intent-ingestion"


async def test_a2a_call_reaches_business_instance_and_completes(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient, tmp_path: Path
) -> None:
    """COMPLETED：开始任务（关键词操作 + 材料引用映射），到达真实业务实例。"""
    source = tmp_path / "requirements" / "intents.csv"
    source.parent.mkdir(parents=True)
    _write_intent_csv(source)

    event = await client.call(
        AGENT_ID_INTENT_INGESTION,
        goal="开始任务：验收标准 Intent 清单",
        material_refs=[{"kind": "workspace-path", "locator": "requirements/intents.csv"}],
        session_id="bs-t001-start",
        workspace_root=str(tmp_path),
    )

    assert event.state is DownstreamState.COMPLETED
    # 结构化交接：Data Part 携带业务响应（通信层完成门禁要求）。
    assert event.handover.data_parts, "COMPLETED 必须携带结构化 Data Part"
    payload = event.handover.data_parts[0]
    assert payload["ok"] is True
    assert payload["operation"] == "start"
    assert payload["work_id"]
    # 到达业务实例：材料引用随受信 workspace_root 解析为材料根内路径。
    assert len(agent.calls) == 1
    message, attachments, _data, conversation_id = agent.calls[0]
    assert message == "开始任务：验收标准 Intent 清单"
    assert conversation_id == "bs-t001-start"
    assert attachments == [str(source)]


async def test_a2a_result_publishes_formal_catalog_to_session_workspace(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient, tmp_path: Path
) -> None:
    """正式结果必须成为 requirements/ 下可供后续 Agent 使用的工作区材料。"""

    work_id = "a" * 32
    private = tmp_path / "state" / "tasks" / work_id / "results" / "v002-b001" / "intents.csv"
    private.parent.mkdir(parents=True)
    content = b"intent_name,intent_description,layer\nwealth,wealth service,wealth\n"
    private.write_bytes(content)
    from hashlib import sha256

    agent.scripted["查看正式结果"] = AgentResponse(
        True,
        "result",
        work_id,
        "passed",
        result={
            "conclusion": "passed",
            "run_status": "complete",
            "input_version": 2,
            "baseline": 1,
            "active_findings": [],
            "resolved_findings": [],
            "reason": "passed",
            "formal_result": {
                "intent_list": f"tasks/{work_id}/results/v002-b001/intents.csv",
                "output_format": "csv",
                "sha256": sha256(content).hexdigest(),
                "report": None,
            },
        },
    )

    event = await client.call(
        AGENT_ID_INTENT_INGESTION,
        goal="查看正式结果",
        session_id="bs-formal-result",
        workspace_root=str(tmp_path),
    )

    assert event.state is DownstreamState.COMPLETED
    formal = event.handover.data_parts[0]["result"]["formal_result"]
    locator = f"requirements/intent-ingestion/{work_id}/v002-b001/intents.csv"
    assert formal["intent_list"] == locator
    assert (tmp_path / locator).read_bytes() == content
    assert [ref.locator for ref in event.handover.refs] == [locator]


async def test_a2a_result_without_workspace_keeps_direct_reference(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient, tmp_path: Path
) -> None:
    """无工作区的兼容调用不改变既有 transport-neutral 结果。"""

    work_id = "b" * 32
    private_ref = f"tasks/{work_id}/results/v001-b001/intents.csv"
    agent.scripted["查询兼容结果"] = AgentResponse(
        True,
        "result",
        work_id,
        "passed",
        result={
            "input_version": 1,
            "baseline": 1,
            "formal_result": {
                "intent_list": private_ref,
                "output_format": "csv",
                "sha256": "0" * 64,
                "report": None,
            },
        },
    )

    event = await client.call(
        AGENT_ID_INTENT_INGESTION,
        goal="查询兼容结果",
        session_id="bs-direct-result",
    )

    assert event.handover.data_parts[0]["result"]["formal_result"]["intent_list"] == private_ref
    assert event.handover.refs == []


async def test_a2a_input_required_maps_to_waiting_with_question(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient
) -> None:
    """INPUT_REQUIRED → 等待输入（反问）：查询缺 work_id 由业务如实拒绝。"""
    event = await client.call(
        AGENT_ID_INTENT_INGESTION,
        goal="查询任务",
        session_id="bs-t001-clarify",
    )
    assert event.state is DownstreamState.WAITING_INPUT
    assert event.text, "反问必须携带用户可读问题"
    assert agent.calls, "调用必须到达业务实例"


async def test_a2a_integration_failure_maps_to_failed(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient
) -> None:
    """FAILED：集成失败如实上抛（客户端 DownstreamCallFailedError），不伪装成功。"""
    agent.scripted["触发集成失败"] = AgentResponse(
        False,
        "start",
        None,
        "integration_failed",
        error={
            "material": "integration",
            "location": "online_agent",
            "reason": "RuntimeError",
            "action": "check Agent configuration and Runtime logs",
        },
    )
    with pytest.raises(DownstreamCallFailedError):
        await client.call(
            AGENT_ID_INTENT_INGESTION,
            goal="触发集成失败",
            session_id="bs-t001-failed",
        )


async def test_a2a_stopped_task_maps_to_cancelled(agent: RecordingIngestionAgent, client: SpecialistA2AClient) -> None:
    """CANCELED：业务停止终态（stopped）如实映射为取消。"""
    agent.scripted["停止任务"] = AgentResponse(
        True, "stop", "1" * 32, "stopped", result={"task": {"status": "stopped"}}
    )
    event = await client.call(
        AGENT_ID_INTENT_INGESTION,
        goal="停止任务",
        session_id="bs-t001-cancelled",
    )
    assert event.state is DownstreamState.CANCELLED


async def test_a2a_stream_reports_working_then_terminal(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient
) -> None:
    """WORKING：流式调用首帧为工作中进度，随后到达终态。"""
    states: list[DownstreamState] = []
    async for event in client.stream_call(
        AGENT_ID_INTENT_INGESTION,
        goal="查询任务",
        session_id="bs-t001-stream",
    ):
        states.append(event.state)
    assert states[0] is DownstreamState.WORKING
    assert states[-1] is DownstreamState.WAITING_INPUT


async def test_a2a_payload_data_passthrough_and_safe_error(
    agent: RecordingIngestionAgent, client: SpecialistA2AClient, tmp_path: Path
) -> None:
    """非传输键并入业务 data；缺材料由业务反问且不回显服务端绝对路径。"""
    event = await client.call(
        AGENT_ID_INTENT_INGESTION,
        goal="开始任务",
        session_id="bs-t001-boundary",
        extra_metadata={"message_option": "kept"},
        workspace_root=str(tmp_path),
    )
    # 未提供 Intent 清单材料：业务 INPUT_REQUIRED 反问（不如实拒绝即伪装）。
    assert event.state is DownstreamState.WAITING_INPUT
    _message, _attachments, data, _cid = agent.calls[-1]
    assert data.get("message_option") == "kept"
    assert str(tmp_path) not in event.text


def test_main_missing_model_env_exits_public_safe(monkeypatch, tmp_path: Path) -> None:
    """进程入口缺模型设置：公共安全消息退出（非零码，不含凭据）。"""
    monkeypatch.delenv("BUILDER_LLM_MODEL", raising=False)
    monkeypatch.delenv("BUILDER_LLM_API_BASE", raising=False)
    code = main(
        [
            "--port",
            "1",
            "--a2a-port",
            "2",
            "--state-root",
            str(tmp_path / "state"),
            "--material-root",
            str(tmp_path),
        ]
    )
    assert code != 0
