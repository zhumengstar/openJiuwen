"""VER-001 / VER-002：装配后就绪语义与单实例共享的契约测试。"""

from __future__ import annotations

import asyncio
import json

import httpx
import uvicorn

from orchestrator.agent import OrchestratorAgent
from orchestrator.assembly import create_agent_app
from orchestrator.config import CredentialVault
from orchestrator.session.lifecycle import SessionLifecycle
from tests.orchestrator.conftest import (
    a2a_send,
    free_port,
    post_query,
)


class BrokenStateStore:
    """持久化依赖不可用的构造（ping/save/load/delete 全部失败）。"""

    async def ping(self) -> None:
        raise RuntimeError("storage backend unavailable")

    async def save(self, session_id, state) -> None:
        raise RuntimeError("storage backend unavailable")

    async def load(self, session_id):
        raise RuntimeError("storage backend unavailable")

    async def delete(self, session_id) -> None:
        raise RuntimeError("storage backend unavailable")


async def test_ver_001_health_ready_after_assembly(running_assembly):
    """VER-001 前段：按装配规范启动后 /health 返回 200，进程与持久化依赖均就绪。"""
    async with httpx.AsyncClient() as client:
        response = await client.get(f"{running_assembly.app_base}/health", timeout=5.0)
    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "healthy"
    assert body["checks"]["process"] == "ok"
    assert body["checks"]["persistence"] == "ok"


async def test_ver_001_health_not_ready_when_persistence_unavailable(
    deployment_config,
):
    """VER-001 后段：持久化依赖不可用时 /health 必须返回非 200。"""
    sessions: dict = {}
    lifecycle = SessionLifecycle(
        state_store=BrokenStateStore(),
        sessions=sessions,
    )
    instance = OrchestratorAgent(
        config=deployment_config,
        credentials=CredentialVault({}),
        state_store=BrokenStateStore(),
        lifecycle=lifecycle,
        sessions=sessions,
    )
    app = create_agent_app(instance)
    port = free_port()
    server = uvicorn.Server(uvicorn.Config(app.app, host="127.0.0.1", port=port, log_level="warning"))
    task = asyncio.create_task(server.serve())
    try:
        body: dict | None = None
        status = 0
        async with httpx.AsyncClient() as client:
            for _ in range(100):
                try:
                    response = await client.get(f"http://127.0.0.1:{port}/health", timeout=1.0)
                    status, body = response.status_code, response.json()
                    break
                except httpx.HTTPError:
                    await asyncio.sleep(0.1)
        assert status == 503, f"expected non-200 when not ready, got {status}: {body}"
        assert body is not None
        assert body["status"] == "not_ready"
        assert body["checks"]["process"] == "ok"
        assert body["checks"]["persistence"] != "ok"
    finally:
        server.should_exit = True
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


async def test_ver_002_agent_app_and_a2a_share_one_instance(running_assembly, workspace_factory):
    """VER-002：AgentApp 与 A2A 共享同一业务实例，/query 与 A2A 调用均到达实例。"""
    workspace = workspace_factory("w-probe")
    assembly = running_assembly.assembly
    instance = assembly.instance

    # 结构探针：AgentApp 持有的就是装配实例本身
    assert assembly.agent_app.agent is instance

    # AgentApp /query 探针（对外入口）：响应携带实例 token 与就绪回显
    chunks = await post_query(running_assembly.app_base, "bs-probe", "装配探针", workspace=workspace)
    assert chunks, "AgentApp /query 未返回任何消息块"
    app_tokens = {chunk.get("instance_token") for chunk in chunks}
    assert app_tokens == {instance.instance_token}
    final = chunks[-1]
    assert "已装配并就绪" in str(final.get("text", ""))
    assert final.get("stopped_by_disconnect") is False

    # A2A 调用探针（仅契约验证）：响应携带同一实例 token 与契约验证标注
    async with httpx.AsyncClient() as client:
        response = await a2a_send(
            client,
            running_assembly.a2a_rpc_url,
            "A2A 装配探针",
            "bs-probe",
            workspace=workspace,
        )
    assert response.status_code == 200
    payload = response.json()
    assert "error" not in payload, f"A2A 调用失败: {json.dumps(payload)[:300]}"
    wire = json.dumps(payload, ensure_ascii=False)
    assert instance.instance_token in wire
    assert "契约一致性验证" in wire

    entries = {(item["entry"], item["instance_token"]) for item in instance.probe_log}
    assert ("agent-app-query", instance.instance_token) in entries
    a2a_entries = {e for e in entries if e[0].startswith("a2a-")}
    assert a2a_entries, "A2A 调用未到达业务实例"
    assert all(token == instance.instance_token for _, token in a2a_entries)


def test_ver_001_config_fixture_loads(deployment_yaml):
    """最小 YAML 夹具可加载为部署配置（装配输入的真实来源）。"""
    from tests.orchestrator.conftest import load_config

    config = load_config(deployment_yaml)
    assert config.agent.id == "orchestrator"
    assert config.persistence.checkpointer_type == "persistence"
    assert config.credentials["llm_api_key"].required is True
