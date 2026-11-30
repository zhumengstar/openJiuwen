"""Layered-test helpers: Fake LLM backends and live-LLM skip.

Fake LLM still runs real ``DataFactoryAgent.run_stage`` / Orchestrator.
It only replaces model I/O (Agent LLM + stage generator/checker/embedder).
"""

from __future__ import annotations

import asyncio
import threading
import time
import uuid
from collections.abc import Callable
from pathlib import Path
from typing import Any

import pytest

from data_factory.agent import DataFactoryAgent
from data_factory.deployment_config import DeploymentConfig

LIVE_ENV_VARS = (
    "DF_SYNTHESIS_API_KEY",
    "DF_SYNTHESIS_BASE_URL",
    "DF_INSPECTION_API_KEY",
    "DF_INSPECTION_BASE_URL",
    "DF_EMBEDDING_API_KEY",
    "DF_EMBEDDING_BASE_URL",
)


def make_config(tmp_path: Path, *, persist: bool = False) -> DeploymentConfig:
    workspace = tmp_path / "workspace"
    workspace.mkdir(parents=True, exist_ok=True)
    raw: dict[str, Any] = {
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
    if persist:
        ck = tmp_path / "ck"
        ck.mkdir(parents=True, exist_ok=True)
        raw["checkpointer"] = {
            "type": "persistence",
            "db_path": str(ck / "sessions.db"),
        }
    config = DeploymentConfig.from_dict(raw)
    config.workspace.root = str(workspace)
    return config


def make_agent(config: DeploymentConfig) -> DataFactoryAgent:
    return DataFactoryAgent(config=config, require_core=False)


def touch_workspace_file(agent: DataFactoryAgent, session_id: str, path: str, *, text: str | None = None) -> Path:
    abs_path = agent.workspace.session_root(session_id) / path
    abs_path.parent.mkdir(parents=True, exist_ok=True)
    if text is not None:
        abs_path.write_text(text, encoding="utf-8")
    elif path.replace("\\", "/").lower().endswith(".csv"):
        abs_path.write_text(
            "intent_name,intent_description\npay_bill,Pay a bill\n",
            encoding="utf-8",
        )
    else:
        abs_path.write_bytes(b"dummy")
    return abs_path


def wrap_stage_counter(agent: DataFactoryAgent) -> list[str]:
    """Count real ``run_stage`` calls. Does not replace stage execution."""
    calls: list[str] = []
    orig = agent.run_stage

    async def _counted(stage_name, ctx, run_mode, message, *, orch):
        calls.append(stage_name)
        return await orig(stage_name, ctx, run_mode, message, orch=orch)

    agent.run_stage = _counted  # type: ignore[method-assign]
    return calls


def delay_run_stage(
    agent: DataFactoryAgent,
    started: threading.Event,
    *,
    seconds: float = 8.0,
) -> None:
    """Hold inside real ``run_stage`` so JSON-RPC cancel can arrive mid-flight.

    Does not replace stage execution: after the wait (or after cancel) it
    either returns cancelled or calls the previous ``run_stage``.
    """
    orig = agent.run_stage

    async def _delayed(stage_name, ctx, run_mode, message, *, orch):
        started.set()
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if ctx.cancel_requested:
                return {"status": "cancelled"}
            await asyncio.sleep(0.05)
        return await orig(stage_name, ctx, run_mode, message, orch=orch)

    agent.run_stage = _delayed  # type: ignore[method-assign]


def scripted_agent_llm(
    *,
    mode_reply: str = "full_pipeline",
    continue_reply: str = "continue",
    attachment_reply: str = "clear",
    nl_config: str | None = None,
    conclusion: str = ("数据集已生成，共 2 条样本，质检过滤 0 条。文件：testsets/main_dataset.xlsx"),
) -> Callable:
    async def _fake(
        system: str,
        user: str = "",
        *,
        temperature: float = 0.0,
        max_tokens: int = 1024,
    ) -> str:
        del temperature, max_tokens
        text = f"{system or ''}\n{user or ''}"
        if "continuing a previous" in text or 'continue" if' in text:
            return continue_reply
        if "roles of attached files" in text or "intent catalog and which is the sample" in text:
            return attachment_reply
        if "mode inference engine" in text or "Return ONLY the mode name" in text:
            return mode_reply
        if "non-secret data-preparation config" in text or "Return ONLY a JSON object" in text:
            if nl_config is not None:
                return nl_config
            import json as _json
            import re as _re

            match = _re.search(r"生成\s*(\d+)\s*条", text)
            if match:
                return _json.dumps({"target_count": int(match.group(1))})
            return "{}"
        is_result_summary_request = False
        result_summary_markers = (
            "Run mode:",
            "pipeline_results",
            "PIPELINE RESULTS",
            "data preparation result summarizer",
            "结论",
        )
        for marker in result_summary_markers:
            if marker in text:
                is_result_summary_request = True
                break
        if is_result_summary_request:
            return conclusion
        return conclusion

    return _fake


def install_fake_llms(
    agent: DataFactoryAgent,
    monkeypatch: pytest.MonkeyPatch,
    *,
    mode_reply: str = "full_pipeline",
    continue_reply: str = "continue",
    attachment_reply: str = "clear",
    conclusion: str | None = None,
    nl_config: str | None = None,
) -> None:
    """Script Agent LLM. Stages still run via real ``run_stage``.

    Mock generator/checker/embedder are injected into the already-validated
    AgentMessage inside ``run_stage`` (those keys are not public Data Part).
    """
    _ = monkeypatch
    kwargs: dict[str, Any] = {
        "mode_reply": mode_reply,
        "continue_reply": continue_reply,
        "attachment_reply": attachment_reply,
        "nl_config": nl_config,
    }
    if conclusion is not None:
        kwargs["conclusion"] = conclusion
    agent.call_agent_llm = scripted_agent_llm(**kwargs)  # type: ignore[method-assign]
    orig = agent.run_stage

    async def _run_with_mock_backends(stage_name, ctx, run_mode, message, *, orch):
        from data_factory.boundary.agent_message import AgentMessage as _AM

        dp = dict(message.data_part or {})
        dp.setdefault("generator", "mock")
        dp.setdefault("checker", "mock")
        dp.setdefault("embedding_provider", "mock")
        mocked = _AM(
            natural_language=message.natural_language,
            workspace_paths=list(message.workspace_paths),
            file_parts=list(message.file_parts),
            data_part=dp,
        )
        return await orig(stage_name, ctx, run_mode, mocked, orch=orch)

    agent.run_stage = _run_with_mock_backends  # type: ignore[method-assign]


def require_live_llm() -> None:
    """Skip live layer when the switch is off or keys/base_url are missing."""
    from tests.data_factory.remote_helpers import env, load_remote_env, remote_enabled

    load_remote_env()
    if not remote_enabled():
        pytest.skip("DF_REMOTE_LLM is not set; live LLM layer skipped")
    missing = [name for name in LIVE_ENV_VARS if not env(name)]
    if missing:
        names = ", ".join(missing)
        pytest.skip("live LLM missing env: " + names)


def live_deployment_config(tmp_path: Path) -> DeploymentConfig:
    from tests.data_factory.remote_helpers import (
        embedding_cfg,
        env,
        inspection_llm_cfg,
        synthesis_llm_cfg,
    )

    workspace = tmp_path / "workspace"
    workspace.mkdir(parents=True, exist_ok=True)
    synth = synthesis_llm_cfg()
    insp = inspection_llm_cfg()
    emb = embedding_cfg()
    config = DeploymentConfig.from_dict(
        {
            "server": {"host": "127.0.0.1", "port": 8765},
            "agent_llm": {
                "api_key": env("DF_AGENT_LLM_API_KEY") or synth.get("api_key"),
                "base_url": env("DF_AGENT_LLM_BASE_URL") or synth.get("base_url"),
                "model": env("DF_AGENT_LLM_MODEL") or synth.get("model") or "deepseek-v4-flash",
                "timeout": int(env("DF_AGENT_LLM_TIMEOUT", str(synth.get("timeout") or 120))),
            },
            "synthesis_llm": synth,
            "inspection_llm": insp,
            "embedding": emb,
            "workspace": {"root": str(workspace)},
        }
    )
    config.workspace.root = str(workspace)
    return config


def new_session_id() -> str:
    return str(uuid.uuid4())
