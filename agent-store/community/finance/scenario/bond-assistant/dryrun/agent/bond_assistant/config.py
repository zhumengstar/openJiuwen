"""bond-assistant Agent 配置（从 bond-assistant / dryrun .env 加载）。"""

from __future__ import annotations

import os
import sys
from functools import lru_cache
from pathlib import Path

from dotenv import load_dotenv
from pydantic import BaseModel


def _ensure_scene_agent_on_path() -> None:
    """DryRun 内嵌 Agent 使用场景 agent/bond_quote 作为解析编排真源。"""
    here = Path(__file__).resolve()
    # dryrun/agent/bond_assistant/config.py → bond-assistant/agent
    scene_agent = here.parents[3] / "agent"
    if scene_agent.is_dir() and str(scene_agent) not in sys.path:
        sys.path.extend([str(scene_agent)])


_ensure_scene_agent_on_path()


def _bond_assistant_root() -> Path:
    """agent/bond_assistant/config.py → bond-assistant 根目录。"""
    override = os.getenv("BOND_ASSISTANT_ROOT", "").strip()
    if override:
        return Path(override).resolve()
    candidate = Path(__file__).resolve().parents[2]
    if (candidate / "agent" / "pyproject.toml").is_file():
        return candidate
    cwd = Path.cwd().resolve()
    if (cwd / "mcp").is_dir() and ((cwd / "skill").is_dir() or (cwd / "skills").is_dir()):
        return cwd
    return candidate


def bond_assistant_root() -> Path:
    return _bond_assistant_root()


def _load_env() -> None:
    root = _bond_assistant_root()
    env_file = root / ".env"
    if env_file.is_file():
        load_dotenv(env_file, override=False)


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

    # 默认仅监听回环地址；经 Flask 反代访问。若需直连再在 .env 设 BOND_AGENT_HOST=0.0.0.0
    host: str = "127.0.0.1"
    port: int = 8090

    parse_upstream: str = ""
    parse_api_key: str = ""

    # OpenJiuwen Checkpointer: in_memory | persistence | redis
    checkpointer_type: str = "persistence"
    checkpointer_path: str = "data/bond_checkpointer.db"
    redis_url: str = ""
    redis_ttl_minutes: int = 1440

    context_max_messages: int = 200
    context_window_rounds: int = 10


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

    parse_upstream = (os.getenv("BOND_PARSE_UPSTREAM") or "").rstrip("/")
    cp_type = (os.getenv("BOND_AGENT_CHECKPOINTER") or "persistence").strip().lower()
    if cp_type not in ("in_memory", "persistence", "redis"):
        cp_type = "persistence"
    try:
        redis_ttl = int(os.getenv("BOND_AGENT_REDIS_TTL_MINUTES", "1440"))
    except ValueError:
        redis_ttl = 1440
    try:
        ctx_max = int(os.getenv("BOND_AGENT_CONTEXT_MAX_MESSAGES", "200"))
    except ValueError:
        ctx_max = 200
    try:
        ctx_rounds = int(os.getenv("BOND_AGENT_CONTEXT_WINDOW_ROUNDS", "10"))
    except ValueError:
        ctx_rounds = 10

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
        host=os.getenv("BOND_AGENT_HOST", "127.0.0.1"),
        port=port,
        parse_upstream=parse_upstream,
        parse_api_key=os.getenv("BOND_PARSE_API_KEY", ""),
        checkpointer_type=cp_type,
        checkpointer_path=os.getenv("BOND_AGENT_CHECKPOINTER_PATH", "data/bond_checkpointer.db"),
        redis_url=os.getenv("BOND_AGENT_REDIS_URL", os.getenv("REDIS_URL", "")),
        redis_ttl_minutes=redis_ttl,
        context_max_messages=ctx_max,
        context_window_rounds=ctx_rounds,
    )
