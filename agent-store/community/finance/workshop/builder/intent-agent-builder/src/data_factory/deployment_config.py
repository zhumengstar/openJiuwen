"""Unified YAML deployment configuration for Data Factory Agent.

L1 §5.1: all API keys, LLM/embedding endpoints, workspace root, and listen
addresses are read from a single YAML file or environment variables at process
startup. Keys are never passed via Agent Message.
"""

from __future__ import annotations

import logging
import os
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


@dataclass
class LlmConfig:
    api_key: str = ""
    base_url: str = ""
    model: str = ""
    timeout: int = 60
    max_tokens: int = 2048
    temperature: float = 0.8


@dataclass
class EmbeddingConfig:
    api_key: str = ""
    base_url: str = ""
    model: str = ""
    timeout: int = 30
    threshold: float = 0.85


@dataclass
class CheckpointerConfig:
    # Core CheckpointerFactory registers "persistence" | "in_memory".
    # "sqlite" is accepted as an alias of "persistence" (db_type=sqlite).
    type: str = "persistence"
    db_path: str = ""  # sqlite db file path for persistence
    connection_string: str = ""  # unused; reserved
    session_gc_interval_hours: int = 24
    session_retention_hours: int = 168


@dataclass
class WorkspaceConfig:
    root: str = ""  # shared workspace root (multi-session parent)


@dataclass
class ServerConfig:
    host: str = "127.0.0.1"
    port: int = 8765
    a2a_path: str = "/a2a/jsonrpc/"


@dataclass
class PromptConfig:
    """Developer-configurable prompts (L2 §5.6). All optional; defaults are built-in.

    - synthesis: synthesis system prompt
    - inspection: inspection system prompt
    - mode_inference: mode inference prompt
    - conclusion_output: conclusion output prompt
    """

    synthesis: str | None = None
    inspection: str | None = None
    mode_inference: str | None = None
    conclusion_output: str | None = None


@dataclass
class DeploymentConfig:
    """Unified deployment configuration (L1 §5.1)."""

    server: ServerConfig = field(default_factory=ServerConfig)
    agent_llm: LlmConfig = field(default_factory=lambda: LlmConfig(temperature=0.0, max_tokens=1024))
    synthesis_llm: LlmConfig = field(default_factory=LlmConfig)
    inspection_llm: LlmConfig = field(default_factory=lambda: LlmConfig(temperature=0.0, max_tokens=1024))
    embedding: EmbeddingConfig = field(default_factory=EmbeddingConfig)
    checkpointer: CheckpointerConfig = field(default_factory=CheckpointerConfig)
    workspace: WorkspaceConfig = field(default_factory=WorkspaceConfig)
    prompts: PromptConfig = field(default_factory=PromptConfig)

    @classmethod
    def from_yaml(cls, path: str | Path) -> DeploymentConfig:
        """Load from a YAML file. Missing keys use dataclass defaults."""
        path = Path(path)
        if not path.is_file():
            raise FileNotFoundError(f"deployment config not found: {path}")
        raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
        return cls.from_dict(raw)

    @classmethod
    def from_dict(cls, raw: dict[str, Any]) -> DeploymentConfig:
        """Construct from a raw dict, applying environment variable overrides."""
        config = cls()
        _apply_section(raw.get("server"), config.server, _ENV_SERVER)
        _apply_section(raw.get("agent_llm"), config.agent_llm, _ENV_AGENT_LLM)
        _apply_section(raw.get("synthesis_llm"), config.synthesis_llm, _ENV_SYNTHESIS_LLM)
        _apply_section(raw.get("inspection_llm"), config.inspection_llm, _ENV_INSPECTION_LLM)
        _apply_embedding(raw.get("embedding"), config.embedding)
        _apply_section(raw.get("checkpointer"), config.checkpointer, _ENV_CHECKPOINTER)
        _apply_section(raw.get("workspace"), config.workspace, _ENV_WORKSPACE)
        runtime_ws = (os.environ.get("DF_WORKSPACE_CONTEXT_ROOT") or "").strip()
        if runtime_ws:
            config.workspace.root = runtime_ws
        _apply_prompts(raw.get("prompts"), config.prompts)
        return config

    def validate(self) -> list[str]:
        """Return a list of validation issues (empty = valid)."""
        issues: list[str] = []
        if not self.agent_llm.api_key:
            issues.append("agent_llm.api_key is required")
        if self.checkpointer.type == "in_memory":
            issues.append("checkpointer.type 'in_memory' is not allowed in production")
        if self.checkpointer.type in ("persistence", "sqlite") and not self.checkpointer.db_path:
            issues.append("checkpointer.db_path is required for persistence checkpointer")
        if not self.workspace.root:
            issues.append("workspace.root is required")
        return issues


# ── Environment variable mapping ──────────────────────────────────────────

_ENV_SERVER = {
    "host": "DF_SERVER_HOST",
    "port": ("DF_SERVER_PORT", int),
    "a2a_path": "DF_A2A_PATH",
}

_ENV_AGENT_LLM = {
    "api_key": "DF_AGENT_LLM_API_KEY",
    "base_url": "DF_AGENT_LLM_BASE_URL",
    "model": "DF_AGENT_LLM_MODEL",
    "timeout": ("DF_AGENT_LLM_TIMEOUT", int),
    "max_tokens": ("DF_AGENT_LLM_MAX_TOKENS", int),
    "temperature": ("DF_AGENT_LLM_TEMPERATURE", float),
}

_ENV_SYNTHESIS_LLM = {
    "api_key": "DF_SYNTHESIS_LLM_API_KEY",
    "base_url": "DF_SYNTHESIS_LLM_BASE_URL",
    "model": "DF_SYNTHESIS_LLM_MODEL",
    "timeout": ("DF_SYNTHESIS_LLM_TIMEOUT", int),
    "max_tokens": ("DF_SYNTHESIS_LLM_MAX_TOKENS", int),
    "temperature": ("DF_SYNTHESIS_LLM_TEMPERATURE", float),
}

_ENV_INSPECTION_LLM = {
    "api_key": "DF_INSPECTION_LLM_API_KEY",
    "base_url": "DF_INSPECTION_LLM_BASE_URL",
    "model": "DF_INSPECTION_LLM_MODEL",
    "timeout": ("DF_INSPECTION_LLM_TIMEOUT", int),
    "max_tokens": ("DF_INSPECTION_LLM_MAX_TOKENS", int),
    "temperature": ("DF_INSPECTION_LLM_TEMPERATURE", float),
}

_ENV_EMBEDDING = {
    "api_key": "DF_EMBEDDING_API_KEY",
    "base_url": "DF_EMBEDDING_BASE_URL",
    "model": "DF_EMBEDDING_MODEL",
    "timeout": ("DF_EMBEDDING_TIMEOUT", int),
    "threshold": ("DF_EMBEDDING_THRESHOLD", float),
}

_ENV_CHECKPOINTER = {
    "type": "DF_CHECKPOINTER_TYPE",
    "db_path": "DF_CHECKPOINTER_DB_PATH",
    "connection_string": "DF_CHECKPOINTER_CONNECTION_STRING",
    "session_gc_interval_hours": ("DF_SESSION_GC_INTERVAL_HOURS", int),
    "session_retention_hours": ("DF_SESSION_RETENTION_HOURS", int),
}

_ENV_WORKSPACE = {
    "root": "DF_WORKSPACE_ROOT",
}


def _apply_section(
    raw: dict[str, Any] | None,
    target: Any,
    env_map: dict[str, str | tuple[str, type]],
) -> None:
    """Merge raw dict values into target dataclass, with env overrides."""
    if not raw or not isinstance(raw, dict):
        raw = {}
    for attr_name, env_spec in env_map.items():
        env_name, converter = env_spec if isinstance(env_spec, tuple) else (env_spec, str)
        # 1. raw dict value
        if attr_name in raw and raw[attr_name] is not None:
            setattr(target, attr_name, converter(raw[attr_name]))
        # 2. environment override
        env_val = os.environ.get(env_name)
        if env_val is not None and env_val.strip():
            setattr(target, attr_name, converter(env_val.strip()))


def _apply_embedding(
    raw: dict[str, Any] | None,
    target: EmbeddingConfig,
) -> None:
    _apply_section(raw, target, _ENV_EMBEDDING)


def _apply_prompts(
    raw: dict[str, Any] | None,
    target: PromptConfig,
) -> None:
    """Apply prompt config from YAML dict (no env override for prompts)."""
    if not raw or not isinstance(raw, dict):
        return
    for attr_name in ("synthesis", "inspection", "mode_inference", "conclusion_output"):
        if attr_name in raw and raw[attr_name] is not None:
            setattr(target, attr_name, str(raw[attr_name]))


def load_deployment_config(path: str | Path | None = None) -> DeploymentConfig:
    """Load deployment config from YAML path or DF_DEPLOYMENT_CONFIG env."""
    if path is None:
        path = os.environ.get("DF_DEPLOYMENT_CONFIG", "")
    if path:
        return DeploymentConfig.from_yaml(path)
    logger.info("No deployment config path; building from environment variables only")
    return DeploymentConfig.from_dict({})
