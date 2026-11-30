"""FEAT-011: real stage products land in session testsets/ (Fake LLM, no _run_stage stub)."""

from __future__ import annotations

import asyncio
import uuid
from pathlib import Path

import pytest

from data_factory.boundary.agent_message import AgentMessage
from tests.data_factory.fakes import (
    install_fake_llms,
    make_agent,
    make_config,
    touch_workspace_file,
)

pytestmark = pytest.mark.fake_llm


def test_full_pipeline_writes_testsets_xlsx(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Fails if Orchestrator stages do not write candidate/qualified/main xlsx under testsets/."""
    agent = make_agent(make_config(tmp_path))
    install_fake_llms(agent, monkeypatch, mode_reply="full_pipeline")
    session_id = str(uuid.uuid4())
    touch_workspace_file(agent, session_id, "intents/catalog.csv")
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="请基于意图清单生成全套数据",
                workspace_paths=["intents/catalog.csv"],
                data_part={"target_count": 2},
            ),
            session_id,
        )
    )
    assert result["status"] == "completed", result
    files = agent.workspace.list_dir(session_id, "testsets")
    assert "testsets/candidate_samples.xlsx" in files
    assert "testsets/qualified_samples.xlsx" in files
    assert "testsets/main_dataset.xlsx" in files
    for fp in result.get("file_parts") or []:
        assert str(fp).startswith("testsets/")
