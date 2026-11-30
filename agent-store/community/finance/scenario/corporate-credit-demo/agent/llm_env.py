"""从项目根 ``.env`` 读取大模型配置并提供统一调用入口。

  API_KEY / API_URL / MODEL_ID —— 全部 LLM 调用共用一套 OpenAI 兼容接口；
  MODEL_TEMPERATURE —— 可选，控制生成稳定性。
"""

import logging
import os

from dotenv import load_dotenv
from openai import OpenAI

logger = logging.getLogger(__name__)

_AGENT_DIR = os.path.dirname(os.path.abspath(__file__))
_PROJECT_ROOT = os.path.dirname(_AGENT_DIR)

# 优先项目根 .env，其次 agent 目录 .env（兼容把配置直接放在 agent/ 内的情况）
for _env in (os.path.join(_PROJECT_ROOT, ".env"), os.path.join(_AGENT_DIR, ".env")):
    if os.path.isfile(_env):
        load_dotenv(_env)
        break


def project_root():
    """返回工程根目录（corporate-credit-demo/）。"""
    return _PROJECT_ROOT


def agent_root():
    """返回 agent 源码目录。"""
    return _AGENT_DIR


def get_openai_config():
    """返回 (api_key, api_url, model_id, temperature)。"""
    api_key = os.getenv("API_KEY")
    api_url = os.getenv("API_URL")
    model_id = os.getenv("MODEL_ID")
    try:
        temperature = float(os.getenv("MODEL_TEMPERATURE", "0.3"))
    except (TypeError, ValueError):
        temperature = 0.3
    return api_key, api_url, model_id, temperature


def config_error_hint():
    """返回缺失配置时的提示文案。"""
    return "API_KEY、API_URL、MODEL_ID"


def _llm_timeout():
    """返回大模型调用超时（秒），可通过 ``LLM_TIMEOUT`` 覆盖，默认 30。"""
    try:
        return float(os.getenv("LLM_TIMEOUT", "30"))
    except (TypeError, ValueError):
        return 30.0


def call_llm(prompt, system=None, temperature=None):
    """调用 OpenAI 兼容大模型，返回文本内容。

    Args:
        prompt: 用户消息。
        system: 可选系统消息（角色设定/指令）。
        temperature: 可选采样温度，缺省用 ``.env`` 配置值。

    Returns:
        模型返回的文本字符串（可能为空）。

    Raises:
        RuntimeError: 配置缺失或调用失败。
    """
    api_key, api_url, model_id, default_temp = get_openai_config()

    if not api_key or not str(api_key).strip():
        raise RuntimeError(f"未读取到 API Key（{config_error_hint()}，.env 在 {project_root()}）")
    if not api_url or not str(api_url).strip():
        raise RuntimeError("未读取到 API URL，请在项目根 .env 中设置 API_URL")
    if not model_id or not str(model_id).strip():
        raise RuntimeError(f"未读取到模型 ID（{config_error_hint()}）")

    client = OpenAI(api_key=api_key, base_url=api_url, timeout=_llm_timeout(), max_retries=0)
    messages = []
    if system:
        messages.append({"role": "system", "content": system})
    messages.append({"role": "user", "content": prompt})

    logger.debug("调用大模型：model=%s, prompt_len=%d", model_id, len(prompt))
    resp = client.chat.completions.create(
        model=model_id,
        messages=messages,
        temperature=temperature if temperature is not None else default_temp,
        max_tokens=4000,
        stream=False,
    )
    content = resp.choices[0].message.content if resp.choices else ""
    return content or ""
