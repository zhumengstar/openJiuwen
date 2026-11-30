"""
图像分类器核心逻辑

将图片分类为4大类（身份类/来源类/关系证明/审查表）及其子类型
"""

import json
import logging
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


class ImageClassifier:
    """图像分类器"""

    def __init__(self, vl_config: dict[str, Any]):
        """
        初始化分类器

        Args:
            vl_config: 视觉模型配置
                - api_key: str
                - api_url: str
                - model: str
                - timeout: int
        """
        self.vl_config = vl_config
        self.prompt = self._load_prompt()

    @staticmethod
    def _load_prompt() -> str:
        """从 YAML 配置文件加载提示词"""
        config_path = Path(__file__).parent / "configs" / "classification.yaml"
        with open(config_path, encoding="utf-8") as f:
            config = yaml.safe_load(f)
        return config["prompt"]

    def classify(self, images: list[str | Path | dict[str, Any]]) -> dict[str, Any]:
        """
        对图片进行分类

        Args:
            images: 图片列表，支持：
                - 文件路径 (str 或 Path)
                - base64 字符串
                - dict 格式: {"image_name": "...", "image_data": bytes, "mime_type": "..."}

        Returns:
            {
                "success": True,
                "data": {
                    "图片分类": [
                        {"图片1": {"类型": "来源类", "图片名称": "微信聊天记录"}},
                        ...
                    ]
                }
            }
        """
        try:
            from imgcls_vlm_client import call_vision_llm

            # 调用 VLM
            logger.info(f"开始分类 {len(images)} 张图片")
            result_text = call_vision_llm(prompt=self.prompt, images=images, vl_config=self.vl_config)

            # 解析 JSON 结果
            result = self.parse_result(result_text)

            return result

        except Exception as e:
            logger.error(f"分类失败: {e}", exc_info=True)
            return {"error": str(e)}

    @staticmethod
    def parse_result(result_text: str) -> dict[str, Any]:
        """
        解析 VLM 返回的文本，提取 JSON 结果

        Args:
            result_text: VLM 返回的文本

        Returns:
            解析后的 JSON 对象
        """
        # 尝试直接解析
        try:
            return json.loads(result_text)
        except json.JSONDecodeError:
            pass

        # 尝试提取 JSON 代码块
        import re

        json_match = re.search(r"```(?:json)?\s*(\{.*?\})\s*```", result_text, re.DOTALL)
        if json_match:
            try:
                return json.loads(json_match.group(1))
            except json.JSONDecodeError:
                pass

        # 尝试提取大括号内容
        brace_match = re.search(r"\{.*\}", result_text, re.DOTALL)
        if brace_match:
            try:
                return json.loads(brace_match.group(0))
            except json.JSONDecodeError:
                pass

        # 解析失败，返回原始文本
        logger.warning(f"无法解析 JSON，返回原始文本: {result_text[:200]}")
        return {"raw_output": result_text}
