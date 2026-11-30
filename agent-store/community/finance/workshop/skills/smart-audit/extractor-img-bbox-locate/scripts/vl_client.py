"""
VL 视觉语言模型客户端
"""

import asyncio
import json
import logging
from collections.abc import AsyncGenerator
from typing import Any

import aiohttp

logger = logging.getLogger(__name__)


class VLClient:
    """视觉语言模型 API 客户端（OpenAI 兼容格式）"""

    def __init__(self, api_key: str, base_url: str = "__YOUR_BASE_URL__", timeout: int = 180, max_retries: int = 3):
        self.api_key = api_key
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.max_retries = max_retries

    async def call_vision_model(
        self, model: str, image_base64: str | list[str], prompt: str, max_tokens: int = 2000, temperature: float = 0.1
    ) -> dict[str, Any]:
        """调用视觉模型（非流式）"""
        url = f"{self.base_url}/chat/completions"
        headers = {"Authorization": f"Bearer {self.api_key}", "Content-Type": "application/json"}

        content = []
        bases = image_base64 if isinstance(image_base64, list) else [image_base64]
        for b in bases:
            if not b:
                continue
            clean_b = b.strip()
            if clean_b.startswith("data:image"):
                url_str = clean_b
            else:
                url_str = f"data:image/jpeg;base64,{clean_b}"
            content.append({"type": "image_url", "image_url": {"url": url_str, "detail": "high"}})
        content.append({"type": "text", "text": prompt})

        payload = {
            "model": model,
            "messages": [{"role": "user", "content": content}],
            "max_tokens": max_tokens,
            "temperature": temperature,
        }

        last_error = None
        for attempt in range(self.max_retries):
            try:
                dynamic_timeout = max(30, self.timeout)
                timeout = aiohttp.ClientTimeout(total=dynamic_timeout, connect=30, sock_read=dynamic_timeout)
                async with aiohttp.ClientSession() as session:
                    async with session.post(url, headers=headers, json=payload, timeout=timeout) as response:
                        if response.status == 200:
                            return await response.json()
                        elif response.status >= 500:
                            error_text = await response.text()
                            raise Exception(f"服务端异常: {response.status} - {error_text}")
                        else:
                            error_text = await response.text()
                            raise Exception(f"客户端异常(不可重试): {response.status} - {error_text}")
            except Exception as e:
                if "不可重试" in str(e):
                    raise
                last_error = e
                if attempt < self.max_retries - 1:
                    await asyncio.sleep(3 * (attempt + 1))

        raise Exception(f"API调用全部失败，最后错误: {last_error}")

    async def call_vision_model_stream(
        self, model: str, image_base64: str | list[str], prompt: str, max_tokens: int = 2000, temperature: float = 0.1
    ) -> AsyncGenerator[str, None]:
        """调用视觉模型（流式）"""
        url = f"{self.base_url}/chat/completions"
        headers = {"Authorization": f"Bearer {self.api_key}", "Content-Type": "application/json"}

        content = []
        bases = image_base64 if isinstance(image_base64, list) else [image_base64]
        for b in bases:
            if not b:
                continue
            clean_b = b.strip()
            if clean_b.startswith("data:image"):
                url_str = clean_b
            else:
                url_str = f"data:image/jpeg;base64,{clean_b}"
            content.append({"type": "image_url", "image_url": {"url": url_str, "detail": "high"}})
        content.append({"type": "text", "text": prompt})

        payload = {
            "model": model,
            "messages": [{"role": "user", "content": content}],
            "max_tokens": max_tokens,
            "temperature": temperature,
            "stream": True,
        }

        last_error = None
        for attempt in range(self.max_retries):
            try:
                dynamic_timeout = max(30, self.timeout)
                timeout = aiohttp.ClientTimeout(total=dynamic_timeout * 2, connect=30, sock_read=dynamic_timeout)
                async with aiohttp.ClientSession() as session:
                    async with session.post(url, headers=headers, json=payload, timeout=timeout) as response:
                        if response.status == 200:
                            content_type = response.headers.get("Content-Type", "")
                            if "application/json" in content_type:
                                data_dict = await response.json()
                                choices = data_dict.get("choices", [])
                                if choices:
                                    text = choices[0].get("message", {}).get("content", "")
                                    if text:
                                        yield text
                                return

                            async for line_bytes in response.content:
                                line = line_bytes.decode("utf-8").strip()
                                if not line:
                                    continue
                                if line.startswith("data:"):
                                    data_str = line[5:].strip()
                                    if data_str == "[DONE]" or data_str == "":
                                        if data_str == "[DONE]":
                                            break
                                        continue
                                    try:
                                        chunk = json.loads(data_str)
                                        choices = chunk.get("choices", [])
                                        if choices:
                                            delta = choices[0].get("delta") or choices[0].get("message", {})
                                            text = delta.get("content")
                                            if text:
                                                yield text
                                    except json.JSONDecodeError:
                                        continue
                            return
                        elif response.status >= 500:
                            error_text = await response.text()
                            raise Exception(f"服务端异常: {response.status} - {error_text}")
                        else:
                            error_text = await response.text()
                            raise Exception(f"客户端异常(不可重试): {response.status} - {error_text}")
            except Exception as e:
                if "不可重试" in str(e):
                    raise
                last_error = e
                if attempt < self.max_retries - 1:
                    await asyncio.sleep(3 * (attempt + 1))

        raise Exception(f"流式API调用全部失败，最后错误: {last_error}")

    @staticmethod
    def parse_model_response(response: dict[str, Any]) -> str:
        """解析模型响应，提取文本内容"""
        return response["choices"][0]["message"]["content"]
