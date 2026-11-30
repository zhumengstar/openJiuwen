from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import yaml
from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from openjiuwen.core.runner import Runner
from openjiuwen.core.runner.resources_manager.base import Error

from ..agent import definition

RESOURCES = Path(__file__).resolve().parents[3] / "resources"
_REGISTERED: dict[str, definition.DefinedAgent] = {}


def _host_section(path: Path) -> dict[str, Any]:
    loaded = yaml.safe_load(path.read_text(encoding="utf-8")) if path.is_file() else {}
    section = (loaded or {}).get("runtime")
    return section if isinstance(section, dict) else {}


@dataclass(frozen=True)
class HostConfig:
    host: str = "127.0.0.1"
    port: int = 18091
    model_name: str = "gpt-4o-mini"
    model_provider: str = "openai"
    api_base: str = ""
    api_key: str = ""

    @classmethod
    def load(
        cls, env: dict[str, str] | None = None, *, resources: Path | None = None
    ) -> "HostConfig":
        values = dict(env or os.environ)
        section = _host_section((resources or RESOURCES) / "application.yml")
        server = section.get("server") or {}
        model = section.get("model") or {}
        return cls(
            host=values.get("RUNTIME_HOST") or server.get("host") or "127.0.0.1",
            port=int(values.get("RUNTIME_PORT") or server.get("port") or 18091),
            model_name=values.get("LLM_MODEL") or model.get("name") or "gpt-4o-mini",
            model_provider=values.get("LLM_PROVIDER") or model.get("provider") or "openai",
            api_base=values.get("LLM_API_BASE") or "",
            api_key=values.get("LLM_API_KEY") or "",
        )


def load_runtime_config(path: Path | None = None) -> RuntimeConfig:
    config_path = path or (RESOURCES / "application.yml")
    return ConfigLoader().load(
        RuntimeConfig,
        sources=(ConfigSource(SourceKind.FILE, str(config_path)),),
    )


def _require_ok(result: Any, label: str) -> None:
    if isinstance(result, Error):
        raise RuntimeError(f"{label}登记失败：标识已被占用")


def register_resources(config: HostConfig | None = None) -> definition.DefinedAgent:
    cached = _REGISTERED.get(definition.AGENT_ID)
    if cached is not None:
        return cached
    host = config or HostConfig.load()
    defined = definition.create(
        api_key=host.api_key,
        api_base=host.api_base,
        model_name=host.model_name,
        model_provider=host.model_provider,
    )
    _require_ok(Runner.resource_mgr.add_tool(defined.tool, skip_if_exists=True), "Tool")
    _require_ok(Runner.resource_mgr.add_agent(defined.card, lambda: defined.agent), "Agent")
    _REGISTERED[definition.AGENT_ID] = defined
    return defined


def build_handler(config: HostConfig | None = None) -> AgentCoreHandler:
    defined = register_resources(config)
    return AgentCoreHandler(defined.agent_id, Runner)
