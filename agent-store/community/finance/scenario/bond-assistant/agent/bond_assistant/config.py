"""bond-assistant Agent 配置（从 bond-assistant 根目录 .env 加载）。"""

from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path

from dotenv import load_dotenv
from pydantic import BaseModel


def _bond_assistant_root() -> Path:
    """agent/bond_assistant/config.py → bond-assistant 根目录。"""
    override = os.getenv("BOND_ASSISTANT_ROOT", "").strip()
    if override:
        return Path(override).resolve()
    candidate = Path(__file__).resolve().parents[2]
    if (candidate / "agent" / "pyproject.toml").is_file():
        return candidate
    cwd = Path.cwd().resolve()
    if (cwd / "agent" / "pyproject.toml").is_file():
        return cwd
    return candidate


def bond_assistant_root() -> Path:
    return _bond_assistant_root()


def _load_env() -> None:
    root = _bond_assistant_root()
    env_file = root / ".env"
    if env_file.is_file():
        load_dotenv(env_file, override=False)
    dryrun_env = root / "dryrun" / ".env"
    if dryrun_env.is_file():
        load_dotenv(dryrun_env, override=False)
    # 当 cwd 为 agent/ 时，根目录 .env 在 parents[1]
    agent_env = Path(__file__).resolve().parents[1] / ".env"
    if agent_env.is_file():
        load_dotenv(agent_env, override=False)


_load_env()


class BondAgentSettings(BaseModel):
    llm_provider: str = "OpenAI"
    llm_api_base: str = ""
    llm_api_key: str = ""
    llm_model_name: str = ""
    llm_verify_ssl: bool = False
    llm_timeout: float = 300.0

    agent_id: str = "bond_assistant"
    agent_name: str = "债券报价助手"
    max_iterations: int = 20

    host: str = "0.0.0.0"
    port: int = 0  # 由 .env BOND_AGENT_PORT 注入


def _infer_provider(api_base: str) -> str:
    base = (api_base or "").lower()
    if "dashscope" in base or "aliyun" in base:
        return "DashScope"
    if "siliconflow" in base:
        return "SiliconFlow"
    return "OpenAI"


@lru_cache
def get_settings() -> BondAgentSettings:
    api_base = os.getenv("BOND_QUOTE_API_URL", os.getenv("BOND_AGENT_API_URL", ""))
    api_key = os.getenv("BOND_QUOTE_API_KEY", os.getenv("BOND_AGENT_API_KEY", ""))
    model = os.getenv("BOND_QUOTE_MODEL_ID", os.getenv("BOND_AGENT_MODEL_ID", ""))
    try:
        timeout = float(os.getenv("BOND_QUOTE_LLM_TIMEOUT", "300"))
    except ValueError:
        timeout = 300.0
    try:
        port = int(os.getenv("BOND_AGENT_PORT", "8090"))
    except ValueError:
        port = 8090

    return BondAgentSettings(
        llm_provider=_infer_provider(api_base),
        llm_api_base=api_base,
        llm_api_key=api_key,
        llm_model_name=model,
        llm_verify_ssl=os.getenv("BOND_QUOTE_TLS_VERIFY", "false").lower() == "true",
        llm_timeout=timeout,
        agent_id=os.getenv("BOND_AGENT_ID", "bond_assistant"),
        agent_name=os.getenv("BOND_AGENT_NAME", "债券报价助手"),
        max_iterations=int(os.getenv("BOND_AGENT_MAX_ITERATIONS", "20")),
        host=os.getenv("BOND_AGENT_HOST", "0.0.0.0"),
        port=port,
    )
