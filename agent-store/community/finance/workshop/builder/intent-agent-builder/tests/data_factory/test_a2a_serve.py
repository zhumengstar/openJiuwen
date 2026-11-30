"""Unit tests for openjiuwen A2A HTTP serve bridge (Agent Message)."""

from __future__ import annotations

from pathlib import Path

import pytest

from data_factory.a2a.adapter import AgentMessageReceiver
from data_factory.a2a.runtime_serve import (
    _make_agent_result,
    a2a_serve_available,
    build_agent_card,
    to_a2a_task_status,
)
from data_factory.agent import DataFactoryAgent
from data_factory.deployment_config import DeploymentConfig


def _make_config(tmp_path: Path) -> DeploymentConfig:
    ws = tmp_path / "workspace"
    ws.mkdir(parents=True, exist_ok=True)
    return DeploymentConfig.from_dict(
        {
            "server": {"host": "127.0.0.1", "port": 8765},
            "agent_llm": {"api_key": "sk-test", "model": "__YOUR_MODEL_ID__", "base_url": "http://localhost:9999/v1"},
            "synthesis_llm": {
                "api_key": "sk-synth",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "inspection_llm": {
                "api_key": "sk-insp",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "embedding": {"api_key": "sk-emb", "model": "text-embedding-test"},
            "workspace": {"root": str(ws)},
        }
    )


def test_a2a_serve_available_checks_deps() -> None:
    ok, hint = a2a_serve_available()
    if not ok:
        assert hint is not None
        assert "missing" in hint.lower()
    else:
        assert ok is True


def test_build_agent_card(tmp_path: Path) -> None:
    pytest.importorskip("openjiuwen")
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    card = build_agent_card(interface_url="http://127.0.0.1:8765/a2a/jsonrpc/", agent=agent)
    assert card.id == "data-factory-agent"
    assert card.name == "data-factory-agent"
    assert card.interface_url == "http://127.0.0.1:8765/a2a/jsonrpc/"


def test_agent_message_receiver_validates(tmp_path: Path) -> None:
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    receiver = AgentMessageReceiver(agent)

    raw = {
        "natural_language": "test",
        "workspace_paths": ["intents/catalog.csv"],
    }
    msg = receiver.build_agent_message(raw)
    validation = receiver.validate(msg)
    assert validation.ok is True


def test_agent_message_receiver_control_message(tmp_path: Path) -> None:
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    receiver = AgentMessageReceiver(agent)

    response = receiver.handle_control_message(
        {
            "type": "session_cleanup",
            "session_id": "nonexistent",
        }
    )
    assert response["ok"] is True
    assert response["cleaned"] is False  # session doesn't exist, nothing to clean


def test_create_a2a_server_fails_without_a2a_sdk(tmp_path: Path) -> None:
    """VER-B1: create_a2a_server raises RuntimeError when a2a-sdk is not installed.

    This test verifies that the A2A server import path is correct and that
    a clear error is raised when the required dependency is missing.
    """
    import importlib.util

    from data_factory.a2a.runtime_serve import create_a2a_server

    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)

    # If a2a-sdk is installed, the server should be creatable
    # If not installed, we expect RuntimeError with a clear message
    a2a_available = importlib.util.find_spec("a2a") is not None

    import asyncio

    async def _run():
        try:
            server = await create_a2a_server(
                agent=agent,
                interface_url="http://127.0.0.1:8765/a2a/jsonrpc/",
            )
            return server
        except RuntimeError as exc:
            if not a2a_available:
                # Expected: a2a-sdk is not installed
                assert "a2a-sdk" in str(exc).lower()
                return None
            raise

    result = asyncio.run(_run())
    if a2a_available:
        assert result is not None, "A2A server should be creatable when a2a-sdk is installed"
        # Verify the server has start() method
        assert hasattr(result, "start"), "A2AServer must have a start() method"
        assert hasattr(result, "build_app"), "A2AServer must have a build_app() method"


def test_a2a_task_status_mapping() -> None:
    assert to_a2a_task_status("running") == "working"
    assert to_a2a_task_status("waiting_input") == "input-required"
    assert to_a2a_task_status("cancelled") == "canceled"
    assert to_a2a_task_status("completed_with_issues") == "completed"
    assert to_a2a_task_status(False) == "failed"


def test_completed_result_contains_data_and_file_parts() -> None:
    result = _make_agent_result(
        session_id="session-1",
        status="completed",
        metadata={
            "type": "status",
            "status": "completed",
            "metadata": {
                "pipeline_result": {
                    "result": "success",
                    "artifacts": {
                        "testsets": [
                            "testsets/qualified_samples.xlsx",
                            "testsets/inspection_report.xlsx",
                        ]
                    },
                }
            },
        },
    )

    parts = result.artifacts[0].parts
    assert parts[0].data["pipeline_result"]["result"] == "success"
    assert [part.url for part in parts[1:]] == [
        "testsets/qualified_samples.xlsx",
        "testsets/inspection_report.xlsx",
    ]
