"""
因子挖掘专用 MaaS 调用：非流式、低 temperature；直接读取 FACTOR_MAAS_* 环境变量。
"""

from __future__ import annotations

import os

try:
    from config import (
        FACTOR_MAAS_API_KEY,
        FACTOR_MAAS_API_URL,
        FACTOR_MAAS_MODEL_ID,
        FACTOR_MAAS_TIMEOUT,
    )
except ImportError:
    FACTOR_MAAS_API_URL = (os.environ.get("FACTOR_MAAS_API_URL") or "").strip()
    FACTOR_MAAS_API_KEY = (os.environ.get("FACTOR_MAAS_API_KEY") or "").strip()
    FACTOR_MAAS_MODEL_ID = (os.environ.get("FACTOR_MAAS_MODEL_ID") or "").strip()
    FACTOR_MAAS_TIMEOUT = int(os.environ.get("FACTOR_MAAS_TIMEOUT") or "200")


def chat_completion(messages, temperature=0.2, request_id="factor_mining"):
    """
    messages: OpenAI 风格 [{role, content}, ...]
    返回 (content_str, error_str)
    """
    api_url = (FACTOR_MAAS_API_URL or os.environ.get("FACTOR_MAAS_API_URL") or "").strip()
    raw_key = FACTOR_MAAS_API_KEY or os.environ.get("FACTOR_MAAS_API_KEY") or ""
    api_key = raw_key.strip().replace("\r", "").replace("\n", "")
    model_id = (FACTOR_MAAS_MODEL_ID or os.environ.get("FACTOR_MAAS_MODEL_ID") or "").strip()
    read_sec = int(FACTOR_MAAS_TIMEOUT or os.environ.get("FACTOR_MAAS_TIMEOUT") or 200)
    env_read = os.environ.get("FACTOR_MINING_MAAS_READ_TIMEOUT")
    if env_read:
        try:
            read_sec = int(env_read)
        except ValueError:
            pass
    read_sec = max(60, min(read_sec, 3600))
    connect_sec = min(30, read_sec)
    timeout = (connect_sec, read_sec)

    if not api_url:
        return "", "MaaS 配置缺少 FACTOR_MAAS_API_URL"
    if not api_key:
        return "", "MaaS 配置缺少 FACTOR_MAAS_API_KEY"

    headers = {
        "Content-Type": "application/json",
        "Authorization": "Bearer " + api_key,
    }
    body = {
        "model": model_id,
        "messages": messages,
        "stream": False,
        "temperature": float(temperature),
    }
    env_temp = os.environ.get("FACTOR_MINING_MAAS_TEMPERATURE")
    if env_temp:
        try:
            body["temperature"] = float(env_temp)
        except ValueError:
            pass

    try:
        import requests

        resp = requests.post(api_url, headers=headers, json=body, timeout=timeout)
        if resp.status_code != 200:
            return "", "MaaS 请求失败: HTTP %s, %s" % (resp.status_code, (resp.text or "")[:300])
        data = resp.json()
        content = ""
        if isinstance(data, dict):
            choices = data.get("choices") or (data.get("result") or {}).get("choices")
            if choices and len(choices) > 0:
                c0 = choices[0]
                msg = c0.get("message") or c0.get("content")
                if isinstance(msg, dict):
                    content = msg.get("content") or msg.get("text") or ""
                else:
                    content = str(msg) if msg is not None else ""
                if not content and isinstance(c0, dict):
                    content = c0.get("content") or c0.get("text") or ""
            if not content:
                content = (data.get("result") or {}).get("content") or data.get("content") or ""
        return content or "", ""
    except Exception as e:
        return "", str(e)[:200]
