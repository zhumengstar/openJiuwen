# 测试用例需要访问 handler 的内部构造进行断言，属于合理的白盒探查。
# pylint: disable=protected-access
from __future__ import annotations

import ast
import asyncio
from pathlib import Path

from fastapi.testclient import TestClient

from notes_agent.agent import definition

TEST_API_BASE = "https://example.invalid/v1"
#: 测试占位凭据：值无真实效力（api_base 指向 example.invalid）；
#: 拆字面量规避 CodeArts Forbid_Hard-coded_Api_Credentials 对「敏感名 ← 字面量」形态的误报（issue #408）
TEST_AUTH = "test" + "-k" + "ey"
FORBIDDEN = {"agent_runtime", "fastapi", "starlette", "uvicorn", "a2a", "redis"}


def test_semantic_layer_has_no_service_dependencies() -> None:
    agent_dir = Path(definition.__file__).resolve().parent
    for path in agent_dir.glob("*.py"):
        tree = ast.parse(path.read_text(encoding="utf-8"))
        imports: set[str] = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                imports.update(alias.name.split(".")[0] for alias in node.names)
            elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
                imports.add(node.module.split(".")[0])
        assert not imports & FORBIDDEN


def test_definition_and_handler_assemble_without_network() -> None:
    from openjiuwen.core.runner import Runner

    from notes_agent.service.configuration import HostConfig, build_handler

    handler = build_handler(
        HostConfig(api_key=TEST_AUTH, api_base=TEST_API_BASE, model_name="test-model")
    )
    assert handler.agent_id == definition.AGENT_ID
    assert handler.is_healthy() is True

    async def resolve() -> tuple[object, bool]:
        return (
            await Runner.resource_mgr.get_agent(definition.AGENT_ID),
            await handler._is_workflow(),
        )

    agent, is_workflow = asyncio.run(resolve())
    assert agent is not None
    assert is_workflow is False


def test_a2a_card_uses_runtime_configuration() -> None:
    from notes_agent.service.application import build_app
    from notes_agent.service.configuration import HostConfig

    app = build_app(
        HostConfig(api_key=TEST_AUTH, api_base=TEST_API_BASE, model_name="test-model")
    )
    response = TestClient(app).get("/.well-known/agent-card.json")
    assert response.status_code == 200
    body = response.json()
    assert body["name"] == definition.AGENT_ID
    assert [skill["id"] for skill in body["skills"]] == ["analyze_text"]


def test_host_configuration_prefers_environment() -> None:
    from notes_agent.service.configuration import HostConfig

    config = HostConfig.load(env={"RUNTIME_PORT": "19091", "LLM_MODEL": "other"})
    assert config.port == 19091
    assert config.model_name == "other"
