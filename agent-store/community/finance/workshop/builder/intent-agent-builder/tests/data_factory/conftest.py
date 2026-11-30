"""Shared fixtures for Data Factory Agent tests (0.1.1 Agent Message).

FEAT-009: Removed old RPC orchestrator fixtures. Replaced with
DeploymentConfig and AgentMessage test helpers.
"""

from __future__ import annotations

import uuid
from pathlib import Path
from typing import Any

import pytest

from data_factory.deployment_config import DeploymentConfig

# agent-store 不跟踪二进制文档；测试收集时生成固定 XLSX 夹具。
_INSPECTION_SAMPLES = Path(__file__).parent / "fixtures" / "acceptance_inspection_samples.xlsx"
if not _INSPECTION_SAMPLES.is_file():
    from tests.data_factory.build_inspection_fixture import write_acceptance_samples

    write_acceptance_samples(_INSPECTION_SAMPLES)


@pytest.fixture()
def test_config(tmp_path: Path) -> DeploymentConfig:
    """Minimal DeploymentConfig with temp workspace and mock API keys."""
    workspace = tmp_path / "workspace"
    workspace.mkdir(parents=True, exist_ok=True)
    return DeploymentConfig.from_dict(
        {
            "server": {"host": "127.0.0.1", "port": 8765},
            "agent_llm": {
                "api_key": "sk-test-agent",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "synthesis_llm": {
                "api_key": "sk-test-synth",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "inspection_llm": {
                "api_key": "sk-test-insp",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "embedding": {
                "api_key": "sk-test-emb",
                "model": "text-embedding-test",
            },
            "workspace": {"root": str(workspace)},
        }
    )


@pytest.fixture()
def session_id() -> str:
    return str(uuid.uuid4())


@pytest.fixture(name="work_dir")
def work_directory(tmp_path: Path) -> Path:
    work_path = tmp_path / "work"
    work_path.mkdir()
    return work_path


@pytest.fixture()
def remote_work_dir(request: pytest.FixtureRequest) -> Path:
    """Durable work dir for remote tests (remote_runs/; gitignored, not cleaned)."""
    from tests.data_factory.remote_helpers import make_remote_run_dir

    return make_remote_run_dir(request.node.name)


@pytest.fixture()
def orch() -> Any:
    """Legacy Orchestrator fixture for old RPC tests."""
    from data_factory.orchestration import Orchestrator

    return Orchestrator()
