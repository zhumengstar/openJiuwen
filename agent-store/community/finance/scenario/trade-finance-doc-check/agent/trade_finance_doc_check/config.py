from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path

from dotenv import load_dotenv
from pydantic import BaseModel


def _root() -> Path:
    override = os.getenv("TFD_ROOT", "").strip()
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
    agent_id: str = "trade_finance_doc_check"
    agent_name: str = "贸易融资单据审单助手"
    max_iterations: int = 16
    host: str = "0.0.0.0"
    port: int = 8150
    skill_pack: str = "trade-finance-doc-check"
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
    api = os.getenv("TFD_AGENT_API_URL", "")
    demo = os.getenv("TFD_DEMO_MODE", "1").strip().lower() in ("1", "true", "yes")
    serve = os.getenv("TFD_SERVE_FRONTEND", "").strip().lower() in ("1", "true", "yes")
    if frontend.is_dir() and os.getenv("TFD_SERVE_FRONTEND", "") == "":
        serve = True
    return AgentSettings(
        llm_provider=_infer_provider(api),
        llm_api_base=api,
        llm_api_key=os.getenv("TFD_AGENT_API_KEY", ""),
        llm_model_name=os.getenv("TFD_AGENT_MODEL_ID", ""),
        llm_verify_ssl=os.getenv("TFD_AGENT_TLS_VERIFY", "false").lower() == "true",
        llm_timeout=float(os.getenv("TFD_AGENT_LLM_TIMEOUT", "300")),
        agent_id=os.getenv("TFD_AGENT_ID", "trade_finance_doc_check"),
        agent_name=os.getenv("TFD_AGENT_NAME", "贸易融资单据审单助手"),
        max_iterations=int(os.getenv("TFD_AGENT_MAX_ITERATIONS", "16")),
        host=os.getenv("TFD_AGENT_HOST", "0.0.0.0"),
        port=int(os.getenv("TFD_AGENT_PORT", "8150")),
        skill_pack=os.getenv("TFD_SKILL_PACK", "trade-finance-doc-check"),
        demo_mode=demo or not (api and os.getenv("TFD_AGENT_MODEL_ID", "")),
        serve_frontend=serve,
    )
