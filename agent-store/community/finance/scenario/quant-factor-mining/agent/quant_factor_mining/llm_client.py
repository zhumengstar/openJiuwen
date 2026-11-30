"""Agent 侧 LLM 调用（OpenAI 兼容 HTTP，无 MCP）。"""

from __future__ import annotations

import logging
from typing import Any

import requests

from quant_factor_mining.config import get_settings

logger = logging.getLogger(__name__)


def chat_once(
    messages: list[dict[str, str]],
    *,
    temperature: float = 0.2,
    timeout: float | None = None,
) -> tuple[str, str]:
    """返回 (content, error)。"""
    settings = get_settings()
    api_url = (settings.llm_api_base or "").strip()
    api_key = (settings.llm_api_key or "").strip()
    model = (settings.llm_model_name or "").strip()
    if not api_url:
        return "", "LLM 未配置：请设置 FACTOR_AGENT_API_URL"
    if not model:
        return "", "LLM 未配置：请设置 FACTOR_AGENT_MODEL_ID"

    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = "Bearer " + api_key

    body: dict[str, Any] = {
        "model": model,
        "messages": messages,
        "stream": False,
        "temperature": float(temperature),
    }
    read_sec = float(timeout if timeout is not None else settings.llm_timeout)
    try:
        resp = requests.post(
            api_url,
            headers=headers,
            json=body,
            timeout=(min(30.0, read_sec), read_sec),
            verify=settings.llm_verify_ssl,
        )
    except Exception as e:
        return "", str(e)[:200]

    if resp.status_code != 200:
        return "", "LLM 请求失败: HTTP %s, %s" % (resp.status_code, (resp.text or "")[:300])

    data = resp.json() if resp.content else {}
    content = ""
    if isinstance(data, dict):
        choices = data.get("choices") or (data.get("result") or {}).get("choices")
        if choices:
            c0 = choices[0]
            msg = c0.get("message") or c0.get("content")
            if isinstance(msg, dict):
                content = msg.get("content") or msg.get("text") or ""
            else:
                content = str(msg) if msg is not None else ""
        if not content:
            content = (data.get("result") or {}).get("content") or data.get("content") or ""
    return content or "", ""
