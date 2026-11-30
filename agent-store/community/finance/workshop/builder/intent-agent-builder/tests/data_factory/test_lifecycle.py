"""TEST-004/005: cancel lifecycle (Agent Message)."""

from __future__ import annotations

import asyncio
import uuid
from pathlib import Path

from data_factory.agent import DataFactoryAgent
from data_factory.boundary.agent_message import AgentMessage
from data_factory.deployment_config import DeploymentConfig
from tests.data_factory.helpers import stub_pipeline_writes_testsets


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


def _make_agent(tmp_path: Path) -> DataFactoryAgent:
    agent = DataFactoryAgent(config=_make_config(tmp_path), require_core=False)
    stub_pipeline_writes_testsets(agent)
    return agent


def _touch_file(agent: DataFactoryAgent, session_id: str, path: str) -> None:
    p = agent.workspace.session_root(session_id) / path
    p.parent.mkdir(parents=True, exist_ok=True)
    if path.replace("\\", "/").lower().endswith(".csv"):
        p.write_text(
            "intent_name,intent_description\npay_bill,Pay a bill\n",
            encoding="utf-8",
        )
    else:
        p.write_bytes(b"dummy")


def test_cancel_sets_flag(tmp_path: Path) -> None:
    """Cancel sets cancel_requested flag on the session."""
    agent = _make_agent(tmp_path)
    session_id = str(uuid.uuid4())
    _touch_file(agent, session_id, "intents/catalog.csv")

    msg = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )
    result = asyncio.run(agent.invoke(msg, session_id))
    assert result["status"] == "completed"

    # Cancel after completion
    cancelled = agent.on_cancel(session_id)
    assert cancelled is True

    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.cancel_requested is True


def test_cancel_unknown_session_returns_false(tmp_path: Path) -> None:
    agent = _make_agent(tmp_path)
    assert agent.on_cancel("nonexistent-session") is False


def test_session_cleanup_removes_session(tmp_path: Path) -> None:
    agent = _make_agent(tmp_path)
    session_id = str(uuid.uuid4())
    _touch_file(agent, session_id, "intents/catalog.csv")

    msg = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )
    asyncio.run(agent.invoke(msg, session_id))

    cleanup = agent.on_session_cleanup(session_id)
    assert cleanup.cleaned is True

    ctx = agent.session_store.get(session_id)
    assert ctx is None


def test_reset_conversation(tmp_path: Path) -> None:
    agent = _make_agent(tmp_path)
    session_id = str(uuid.uuid4())
    _touch_file(agent, session_id, "intents/catalog.csv")

    msg = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )
    asyncio.run(agent.invoke(msg, session_id))

    result = agent.session_cleaner.reset_conversation(session_id)
    assert result.cleaned is True

    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.status == "running"
    assert ctx.history == []
