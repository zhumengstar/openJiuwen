"""VL 模型客户端模块"""

import base64
import json
from typing import Any

import httpx
from loguru import logger

from .models import ErrorCode, VLConfig


class VLClient:
    """VL 模型 API 客户端"""

    def __init__(self, config: VLConfig):
        """
        初始化 VL 客户端

        Args:
            config: VL 模型配置
        """
        self.config = config
        self.client = httpx.Client(timeout=config.timeout)

    def call_vl_model(self, images: list[str], prompt: str) -> dict[str, Any]:
        """
        调用 VL 模型进行信息提取

        Args:
            images: Base64 编码的图片列表
            prompt: 提取 Prompt

        Returns:
            返回结果字典，包含 success, data, error_code, error_message
        """
        try:
            # 构建 OpenAI 格式的请求
            content = []

            # 先添加文本 Prompt
            content.append({"type": "text", "text": prompt})

            # 添加图片
            for img_base64 in images:
                # 础验 Base64 格式
                if not self.validate_base64(img_base64):
                    return {
                        "success": False,
                        "error_code": ErrorCode.BASE64_DECODE_FAILED,
                        "error_message": "Base64 图片格式无效",
                    }

                content.append(
                    {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{img_base64.strip()}"}}
                )

            # 构建请求体
            request_body = {
                "model": self.config.model,
                "messages": [{"role": "user", "content": content}],
                "max_tokens": 4096,
            }

            headers = {"Authorization": f"Bearer {self.config.api_key}", "Content-Type": "application/json"}

            # 记录 Prompt 到日志
            logger.info(f"调用 VL 模型: {self.config.model}, 超时时间: {self.config.timeout}s")
            logger.info(f"Prompt 内容:\n{prompt}")

            response = self.client.post(f"{self.config.api_url}/chat/completions", json=request_body, headers=headers)

            if response.status_code != 200:
                logger.error(f"VL 模型调用失败: HTTP {response.status_code}")
                return {
                    "success": False,
                    "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                    "error_message": f"VL 模型 API 调用失败: HTTP {response.status_code}, {response.text}",
                }

            # 解析响应
            response_data = response.json()
            choices = response_data.get("choices", [])

            if not choices:
                return {
                    "success": False,
                    "error_code": ErrorCode.VL_MODEL_RESPONSE_ERROR,
                    "error_message": "VL 模型响应无内容",
                }

            # 提取文本内容
            message = choices[0].get("message", {})
            text_content = message.get("content", "")

            if not text_content:
                return {
                    "success": False,
                    "error_code": ErrorCode.VL_MODEL_RESPONSE_ERROR,
                    "error_message": "VL 模型响应内容为空",
                }

            # 解析 JSON 结果
            parsed_data = self.parse_response(text_content)

            logger.info("VL 模型调用成功")
            logger.info(f"VL 模型响应内容:\n{text_content}")
            logger.info(f"解析后的提取结果:\n{json.dumps(parsed_data, ensure_ascii=False, indent=2)}")
            return {"success": True, "data": parsed_data, "raw_response": text_content}

        except httpx.TimeoutException:
            logger.error(f"VL 模型调用超时")
            return {"success": False, "error_code": ErrorCode.VL_MODEL_CALL_FAILED, "error_message": "VL 模型调用超时"}
        except Exception as e:
            logger.error(f"VL 模型调用异常: {e}")
            return {
                "success": False,
                "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                "error_message": f"VL 模型调用异常: {str(e)}",
            }

    @staticmethod
    def validate_base64(base64_str: str) -> bool:
        """础验 Base64 字符串"""
        try:
            base64.b64decode(base64_str.strip(), validate=True)
            return True
        except Exception:
            return False

    @staticmethod
    def parse_response(text_content: str) -> dict[str, Any]:
        """
        解析 VL 模型响应文本

        Args:
            text_content: 响应文本

        Returns:
            解析后的数据字典
        """
        # 尝试直接解析 JSON
        try:
            return json.loads(text_content)
        except json.JSONDecodeError:
            pass

        # 尝试提取 JSON 块
        # 模型可能返回包裹在 markdown 中的 JSON
        import re

        # 尝试匹配 ```json ... ``` 格式
        json_match = re.search(r"```json\s*([\s\S]*?)\s*```", text_content)
        if json_match:
            try:
                return json.loads(json_match.group(1))
            except json.JSONDecodeError:
                pass

        # 尝试匹配 ``` ... ``` 格式
        code_match = re.search(r"```\s*([\s\S]*?)\s*```", text_content)
        if code_match:
            try:
                return json.loads(code_match.group(1))
            except json.JSONDecodeError:
                pass

        # 尝试查找 JSON 对象
        json_obj_match = re.search(r"\{[\s\S]*\}", text_content)
        if json_obj_match:
            try:
                return json.loads(json_obj_match.group(0))
            except json.JSONDecodeError:
                pass

        # 无法解析，返回原始文本
        logger.warning(f"无法解析 JSON 响应，返回原始文本")
        return {"raw_text": text_content}

    def close(self):
        """关闭客户端"""
        self.client.close()
