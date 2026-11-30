from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path

from dotenv import load_dotenv
from pydantic import BaseModel


def _root() -> Path:
    override = os.getenv("IBD_ROOT", "").strip()
    if override:
        return Path(override).resolve()
    # agent package -> agent dir
    candidate = Path(__file__).resolve().parents[1]
    if (candidate / "pyproject.toml").is_file():
        return candidate
    cwd = Path.cwd().resolve()
    if (cwd / "frontend").is_dir() or (cwd / "pyproject.toml").is_file():
        return cwd
    return candidate


def assistant_root() -> Path:
    return _root()


def _load_env() -> None:
    env = _root() / ".env"
    if env.is_file():
        load_dotenv(env, override=False)


_load_env()


class AgentSettings(BaseModel):
    llm_provider: str = "OpenAI"
    llm_api_base: str = ""
    llm_api_key: str = ""
    llm_model_name: str = ""
    llm_verify_ssl: bool = False
    llm_timeout: float = 300.0
    agent_id: str = "ib_disclosure_assistant"
    agent_name: str = "投行信息披露助手"
    max_iterations: int = 16
    host: str = "0.0.0.0"
    port: int = 8120
    skill_pack: str = "ib-disclosure-assistant"
    demo_mode: bool = True
    serve_frontend: bool = False


def _infer_provider(api_base: str) -> str:
    b = (api_base or "").lower()
    if "dashscope" in b or "aliyun" in b:
        return "DashScope"
    if "siliconflow" in b:
        return "SiliconFlow"
    return "OpenAI"


@lru_cache
def get_settings() -> AgentSettings:
    root = _root()
    frontend = root / "frontend"
    api = os.getenv("IBD_AGENT_API_URL", "")
    demo = os.getenv("IBD_DEMO_MODE", "1").strip().lower() in ("1", "true", "yes")
    serve = os.getenv("IBD_SERVE_FRONTEND", "").strip().lower() in ("1", "true", "yes")
    if frontend.is_dir() and os.getenv("IBD_SERVE_FRONTEND", "") == "":
        serve = True
    return AgentSettings(
        llm_provider=_infer_provider(api),
        llm_api_base=api,
        llm_api_key=os.getenv("IBD_AGENT_API_KEY", ""),
        llm_model_name=os.getenv("IBD_AGENT_MODEL_ID", ""),
        llm_verify_ssl=os.getenv("IBD_AGENT_TLS_VERIFY", "false").lower() == "true",
        llm_timeout=float(os.getenv("IBD_AGENT_LLM_TIMEOUT", "300")),
        agent_id=os.getenv("IBD_AGENT_ID", "ib_disclosure_assistant"),
        agent_name=os.getenv("IBD_AGENT_NAME", "投行信息披露助手"),
        max_iterations=int(os.getenv("IBD_AGENT_MAX_ITERATIONS", "16")),
        host=os.getenv("IBD_AGENT_HOST", "0.0.0.0"),
        port=int(os.getenv("IBD_AGENT_PORT", "8120")),
        skill_pack=os.getenv("IBD_SKILL_PACK", "ib-disclosure-assistant"),
        demo_mode=demo or not (api and os.getenv("IBD_AGENT_MODEL_ID", "")),
        serve_frontend=serve,
    )
