"""
Text LLM 客户端 - 调用文本大模型（非视觉）

从上游项目提取，适配 skill 框架
用于 audit_prompt_generate 等需要文本生成的场景
"""

import json
import logging
import re
import time
from typing import Any

import httpx

logger = logging.getLogger(__name__)

# 日志中截断输入/输出的最大字符数
LOG_MAX_CHARS = 2000


def _truncate(text: str, limit: int = LOG_MAX_CHARS) -> str:
    """截断文本用于日志输出"""
    if len(text) <= limit:
        return text
    return text[:limit] + f"\n... (truncated, total {len(text)} chars)"


def call_text_llm(system_prompt: str, user_prompt: str, llm_config: dict[str, Any]) -> str:
    """
    调用文本大模型

    Args:
        system_prompt: 系统提示词
        user_prompt: 用户提示词
        llm_config: LLM 配置
            - api_key: str (必需)
            - base_url: str)
            - model: str
            - timeout: int (default: 300)
            - temperature: float (default: 0.7)
            - max_tokens: int (default: 4096)

    Returns:
        模型输出的文本内容（已清理 ```json 包裹）

    Raises:
        RuntimeError: API 调用失败或返回异常
    """
    api_key = llm_config.get("api_key")
    if not api_key:
        raise RuntimeError("llm_config 中未配置 api_key")

    base_url = llm_config.get("base_url", "__YOUR_BASE_URL__")
    model = llm_config.get("model", "__YOUR_MODEL_NAME__")
    timeout = llm_config.get("timeout", 300)
    temperature = llm_config.get("temperature", 0.7)
    max_tokens = llm_config.get("max_tokens", 4096)

    api_url = f"{base_url}/chat/completions"

    messages = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": user_prompt},
    ]

    logger.info(
        f"Text LLM 请求参数:\n"
        f"  model: {model}\n"
        f"  temperature: {temperature}\n"
        f"  max_tokens: {max_tokens}\n"
        f"  system_prompt:\n{_truncate(system_prompt)}\n"
        f"  user_prompt:\n{_truncate(user_prompt)}"
    )

    start_time = time.time()
    with httpx.Client(timeout=timeout) as client:
        resp = client.post(
            api_url,
            headers={
                "Authorization": f"Bearer {api_key}",
                "Content-Type": "application/json",
            },
            json={
                "model": model,
                "messages": messages,
                "temperature": temperature,
                "max_tokens": max_tokens,
            },
        )
    elapsed = round(time.time() - start_time, 2)
    resp.raise_for_status()
    resp_json = resp.json()

    if "choices" in resp_json and len(resp_json["choices"]) > 0:
        content = resp_json["choices"][0]["message"]["content"]
        # 清理 ```json/``` 包裹
        content = content.strip()
        content = re.sub(r"^```(?:json)?\s*\n?", "", content)
        content = re.sub(r"\n?\s*```\s*$", "", content)
        content = content.strip()

        usage = resp_json.get("usage", {})
        prompt_tokens = usage.get("prompt_tokens", 0)
        completion_tokens = usage.get("completion_tokens", 0)
        total_tokens = usage.get("total_tokens", 0)

        logger.info(
            f"Text LLM 调用成功:\n"
            f"  耗时: {elapsed}s\n"
            f"  tokens: prompt={prompt_tokens}, completion={completion_tokens}, total={total_tokens}\n"
            f"  输出内容:\n{_truncate(content)}"
        )
        return content

    logger.error(
        f"Text LLM 返回异常:\n  耗时: {elapsed}s\n  响应: {json.dumps(resp_json, ensure_ascii=False, indent=2)}"
    )
    raise RuntimeError(f"Text LLM 返回异常: {json.dumps(resp_json, ensure_ascii=False)[:500]}")


def call_text_llm_single_prompt(prompt: str, llm_config: dict[str, Any], role: str = "user") -> str:
    """
    单提示词调用（简化版）

    Args:
        prompt: 提示词
        llm_config: LLM 配置
        role: 消息角色 ("user" 或 "system")

    Returns:
        模型输出
    """
    if role == "system":
        return call_text_llm(prompt, "", llm_config)
    else:
        return call_text_llm("", prompt, llm_config)
