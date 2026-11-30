"""quant-factor-mining Agent 配置（从工程根目录 .env 加载）。"""

from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path

from dotenv import load_dotenv
from pydantic import BaseModel


def _quant_factor_root() -> Path:
    """quant_factor_mining/config.py → quant-factor-mining 根目录（parents[1]）。"""
    override = os.getenv("QUANT_FACTOR_MINING_ROOT", "").strip()
    if override:
        return Path(override).resolve()
    candidate = Path(__file__).resolve().parents[1]
    if (candidate / "pyproject.toml").is_file():
        return candidate
    return candidate


def quant_factor_root() -> Path:
    return _quant_factor_root()


def _load_env() -> None:
    root = _quant_factor_root()
    env_file = root / ".env"
    if env_file.is_file():
        load_dotenv(env_file, override=False)


_load_env()


class QuantFactorAgentSettings(BaseModel):
    llm_provider: str = "OpenAI"
    llm_api_base: str = ""
    llm_api_key: str = ""
    llm_model_name: str = ""
    llm_verify_ssl: bool = False
    llm_timeout: float = 300.0

    agent_id: str = "quant_factor_mining"
    agent_name: str = "量化因子挖掘助手"
    max_iterations: int = 20

    host: str = "0.0.0.0"
    port: int = 8092

    # 无 LLM 时可用演示因子走通本地回测
    demo_mode: bool = False


def _infer_provider(api_base: str) -> str:
    base = (api_base or "").lower()
    if "dashscope" in base or "aliyun" in base:
        return "DashScope"
    if "siliconflow" in base:
        return "SiliconFlow"
    return "OpenAI"


@lru_cache
def get_settings() -> QuantFactorAgentSettings:
    api_base = os.getenv("FACTOR_AGENT_API_URL", "")
    api_key = os.getenv("FACTOR_AGENT_API_KEY", "")
    model = os.getenv("FACTOR_AGENT_MODEL_ID", "")
    try:
        timeout = float(os.getenv("FACTOR_AGENT_LLM_TIMEOUT", "300"))
    except ValueError:
        timeout = 300.0
    try:
        port = int(os.getenv("FACTOR_AGENT_PORT", "8092"))
    except ValueError:
        port = 8092

    return QuantFactorAgentSettings(
        llm_provider=_infer_provider(api_base),
        llm_api_base=api_base,
        llm_api_key=api_key,
        llm_model_name=model,
        llm_verify_ssl=os.getenv("FACTOR_AGENT_TLS_VERIFY", "false").lower() == "true",
        llm_timeout=timeout,
        agent_id=os.getenv("FACTOR_AGENT_ID", "quant_factor_mining"),
        agent_name=os.getenv("FACTOR_AGENT_NAME", "量化因子挖掘助手"),
        max_iterations=int(os.getenv("FACTOR_AGENT_MAX_ITERATIONS", "20")),
        host=os.getenv("FACTOR_AGENT_HOST", "0.0.0.0"),
        port=port,
        demo_mode=os.getenv("FACTOR_DEMO_MODE", "").strip().lower() in ("1", "true", "yes"),
    )
