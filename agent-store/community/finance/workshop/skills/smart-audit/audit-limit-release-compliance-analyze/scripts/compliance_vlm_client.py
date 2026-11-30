"""
Vision LLM 客户端 - 调用视觉大模型

"""

import base64
import json
import logging
import re
import time
from pathlib import Path
from typing import Any

import httpx

logger = logging.getLogger(__name__)


def encode_image(image_input: str | Path) -> tuple[str, str]:
    """
    将图片转为 base64，自动检测是文件路径还是已有 base64

    Args:
        image_input: 文件路径或 base64 字符串

    Returns:
        (base64_string, mime_type)
    """
    if isinstance(image_input, (str, Path)):
        path = Path(image_input)
        if path.exists() and path.is_file():
            # 是文件路径，读取并编码
            suffix = path.suffix.lower()
            mime_map = {
                ".jpg": "image/jpeg",
                ".jpeg": "image/jpeg",
                ".png": "image/png",
                ".gif": "image/gif",
                ".webp": "image/webp",
            }
            mime_type = mime_map.get(suffix, "image/jpeg")
            with open(path, "rb") as f:
                img_data = f.read()
            return base64.b64encode(img_data).decode("utf-8"), mime_type
        else:
            # 可能已经是 base64 字符串
            return str(image_input), "image/jpeg"

    raise ValueError(f"Unsupported image input type: {type(image_input)}")


def call_vision_llm(prompt: str, images: list[str | Path | dict[str, Any]], vl_config: dict[str, Any]) -> str:
    """
    调用视觉大模型

    Args:
        prompt: 完整的提示词文本
        images: 图片列表，支持：
            - 文件路径 (str 或 Path)
            - base64 字符串
            - dict 格式: {"image_name": "...", "image_data": bytes, "mime_type": "..."}
        vl_config: VL 模型配置
            - api_key: str
            - api_url: str
            - model: str (default: "__YOUR_VL_MODEL__")
            - timeout: int (default: 300)

    Returns:
        模型输出的文本内容（已清理 ```json 包裹）

    Raises:
        RuntimeError: API 调用失败或返回异常
    """
    api_key = vl_config.get("api_key")
    if not api_key:
        raise RuntimeError("vl_config 中未配置 api_key")

    api_url = vl_config.get("api_url", "__YOUR_BASE_URL__")
    model = vl_config.get("model", "__YOUR_VISION_LLM_MODEL__")
    timeout = vl_config.get("timeout", 300)

    # 构建 messages
    messages = [{"role": "user", "content": []}]
    content_list = messages[0]["content"]

    # 处理图片
    image_tags = []
    for i, img in enumerate(images, 1):
        if isinstance(img, dict):
            # dict 格式（来自上游项目的格式）
            img_name = img.get("image_name", f"image_{i}")
            img_data = img.get("image_data")
            mime_type = img.get("mime_type", "image/jpeg")

            if isinstance(img_data, bytes):
                img_b64 = base64.b64encode(img_data).decode("utf-8")
            else:
                img_b64 = str(img_data)
        else:
            # 文件路径或 base64
            img_name = Path(img).name if isinstance(img, (str, Path)) and Path(img).exists() else f"image_{i}"
            img_b64, mime_type = encode_image(img)

        image_tags.append(f"[IMAGE_{i}:{img_name}:{mime_type}]")
        content_list.append({"type": "text", "text": f"图片：{img_name}"})
        content_list.append(
            {
                "type": "image_url",
                "image_url": {"url": f"data:{mime_type};base64,{img_b64}"},
            }
        )

    # 追加提示词
    content_list.append({"type": "text", "text": prompt})

    # 调用 API
    full_api_url = f"{api_url}/chat/completions"

    logger.info(
        f"VLM 请求参数:\n"
        f"  model: {model}\n"
        f"  temperature: 0\n"
        f"  max_tokens: 4096\n"
        f"  prompt:\n{prompt}\n"
        f"  images: [{', '.join(image_tags)}]"
    )

    start_time = time.time()
    with httpx.Client(timeout=timeout) as client:
        resp = client.post(
            full_api_url,
            headers={
                "Authorization": f"Bearer {api_key}",
                "Content-Type": "application/json",
            },
            json={
                "model": model,
                "messages": messages,
                "temperature": 0,
                "max_tokens": 4096,
            },
        )
    call_duration_ms = (time.time() - start_time) * 1000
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
            f"VLM 调用成功:\n"
            f"  耗时: {call_duration_ms:.0f}ms\n"
            f"  tokens: prompt={prompt_tokens}, completion={completion_tokens}, total={total_tokens}\n"
            f"  输出内容:\n{content}"
        )
        return content

    logger.error(
        f"VLM 返回异常:\n"
        f"  耗时: {call_duration_ms:.0f}ms\n"
        f"  响应: {json.dumps(resp_json, ensure_ascii=False, indent=2)}"
    )
    raise RuntimeError(f"VLM 返回异常: {json.dumps(resp_json, ensure_ascii=False)[:500]}")
