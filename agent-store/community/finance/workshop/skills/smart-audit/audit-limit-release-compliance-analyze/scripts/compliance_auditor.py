"""
合规性审核器核心逻辑

对已分类图片进行合规性审核，判断是否符合审核标准
"""

import json
import logging
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


class ComplianceAuditor:
    """合规性审核器"""

    def __init__(self, vl_config: dict[str, Any]):
        """
        初始化审核器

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
        config_path = Path(__file__).parent / "configs" / "compliance.yaml"
        with open(config_path, encoding="utf-8") as f:
            config = yaml.safe_load(f)
        return config["prompt"]

    def audit(self, images: list[str | Path | dict[str, Any]], image_list: list[dict[str, Any]]) -> dict[str, Any]:
        """
        对图片进行合规性审核

        Args:
            images: 图片列表，支持文件路径、base64 或 dict 格式
            image_list: 分类结果列表，来自 audit_image_classify skill
                格式: [{"图片1": {"类型": "身份类", "图片名称": "本人身份证"}}, ...]

        Returns:
            {
                "success": True,
                "data": {
                    "详细推导过程": "...",
                    "合规性审核推导过程总结": "...",
                    "合规性审核结果": [{"图片1": "通过", "图片2": "不通过", ...}]
                }
            }
        """
        try:
            from compliance_vlm_client import call_vision_llm

            # 格式化 image_list 为文本
            image_list_text = self.format_classification_results(image_list)

            # 替换提示词中的 {{image_list}} 占位符
            prompt = self.prompt.replace("{{image_list}}", image_list_text)

            # 调用 VLM
            logger.info(f"开始合规性审核 {len(images)} 张图片")
            result_text = call_vision_llm(prompt=prompt, images=images, vl_config=self.vl_config)

            # 解析 JSON 结果
            result = self.parse_result(result_text)

            return result

        except Exception as e:
            logger.error(f"合规性审核失败: {e}", exc_info=True)
            return {"error": str(e)}

    @staticmethod
    def format_classification_results(image_list: list[dict[str, Any]]) -> str:
        """
        将分类结果格式化为文本

        Args:
            image_list: 分类结果列表

        Returns:
            格式化后的文本
        """
        lines = []
        for item in image_list:
            # 支持两种格式：
            # 1. {"图片1": {"类型": "...", "图片名称": "..."}}
            # 2. {"name": "...", "type": "...", "subtype": "..."}
            if isinstance(item, dict):
                for key, value in item.items():
                    if isinstance(value, dict):
                        img_type = value.get("类型", value.get("type", ""))
                        img_name = value.get("图片名称", value.get("name", ""))
                        lines.append(f"- {key}: {img_type} - {img_name}")
                    else:
                        lines.append(f"- {key}: {value}")

        return "\n".join(lines) if lines else "无分类信息"

    @staticmethod
    def parse_result(result_text: str) -> dict[str, Any]:
        """
        解析 VLM 返回的文本，提取 JSON 结果

        Args:
            result_text: VLM 返回的文本

        Returns:
            解析后的 JSON 对象
        """
        import re

        # 尝试直接解析
        try:
            return json.loads(result_text)
        except json.JSONDecodeError:
            pass

        # 尝试提取 JSON 代码块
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
