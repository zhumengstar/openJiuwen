"""
完整性审核器核心逻辑

审核材料完整性，判断关系证明/身份类/来源类是否齐全
"""

import json
import logging
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


class CompletenessAuditor:
    """完整性审核器"""

    def __init__(self, vl_config: dict[str, Any]):
        self.vl_config = vl_config
        self.prompt = self._load_prompt()

    @staticmethod
    def _load_prompt() -> str:
        config_path = Path(__file__).parent / "configs" / "completeness.yaml"
        with open(config_path, encoding="utf-8") as f:
            config = yaml.safe_load(f)
        return config["prompt"]

    def audit(
        self,
        images: list[str | Path | dict[str, Any]],
        image_list: list[dict[str, Any]],
        risk_category: str,
        control_duration: str,
        transaction_info: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """
        对图片进行完整性审核

        Args:
            images: 图片列表
            image_list: 分类结果
            risk_category: 风险分类（"普通" 或 "加强"）
            control_duration: 管控时间是否大于4个月（"是" 或 "否"）
            transaction_info: 可疑交易流水信息（可选）

        Returns:
            {
                "success": True,
                "data": {
                    "详细推导过程": "...",
                    "推导过程总结": "...",
                    "完整性审核结果": "通过/部分通过/不通过/待人工判断"
                }
            }
        """
        try:
            from completeness_vlm_client import call_vision_llm

            # 格式化分类结果
            image_list_text = self.format_classification_results(image_list)

            # 格式化流水信息
            transaction_text = self.format_transaction_info(transaction_info)

            # 替换占位符
            prompt = self.prompt
            prompt = prompt.replace("{{风险分类}}", risk_category)
            prompt = prompt.replace("{{管控时间}}", control_duration)
            prompt = prompt.replace("{{流水信息}}", transaction_text)
            prompt = prompt.replace("{{图片列表}}", image_list_text)

            # 调用 VLM
            logger.info(f"开始完整性审核 {len(images)} 张图片")
            result_text = call_vision_llm(prompt=prompt, images=images, vl_config=self.vl_config)

            result = self.parse_result(result_text)

            return result

        except Exception as e:
            logger.error(f"完整性审核失败: {e}", exc_info=True)
            return {"error": str(e)}

    @staticmethod
    def format_classification_results(image_list: list[dict[str, Any]]) -> str:
        lines = []
        for item in image_list:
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
    def format_transaction_info(transaction_info: dict[str, Any] | None) -> str:
        if not transaction_info:
            return "无"

        parts = []
        if "交易时间" in transaction_info:
            parts.append(f"交易时间: {transaction_info['交易时间']}")
        if "交易金额" in transaction_info:
            parts.append(f"交易金额: {transaction_info['交易金额']}")
        if "对手姓名" in transaction_info:
            parts.append(f"对手姓名: {transaction_info['对手姓名']}")
        if "对手账号" in transaction_info:
            parts.append(f"对手账号: {transaction_info['对手账号']}")

        return "、".join(parts) if parts else "无"

    @staticmethod
    def parse_result(result_text: str) -> dict[str, Any]:
        import re

        try:
            return json.loads(result_text)
        except json.JSONDecodeError:
            pass

        json_match = re.search(r"```(?:json)?\s*(\{.*?\})\s*```", result_text, re.DOTALL)
        if json_match:
            try:
                return json.loads(json_match.group(1))
            except json.JSONDecodeError:
                pass

        brace_match = re.search(r"\{.*\}", result_text, re.DOTALL)
        if brace_match:
            try:
                return json.loads(brace_match.group(0))
            except json.JSONDecodeError:
                pass

        logger.warning(f"无法解析 JSON: {result_text[:200]}")
        return {"raw_output": result_text}
