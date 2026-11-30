"""相关性审核器核心逻辑"""

import json
import logging
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


class RelevanceAuditor:
    """相关性审核器"""

    def __init__(self, vl_config: dict[str, Any]):
        self.vl_config = vl_config
        self.prompt = self._load_prompt()

    @staticmethod
    def _load_prompt() -> str:
        config_path = Path(__file__).parent / "configs" / "relevance.yaml"
        with open(config_path, encoding="utf-8") as f:
            config = yaml.safe_load(f)
        return config["prompt"]

    def audit(self, params: dict[str, Any]) -> dict[str, Any]:
        """相关性审核

        Args:
            params: dict with keys images, image_list, applicant_info,
                    transaction_info, risk_category, control_duration
        """
        images = params["images"]
        image_list = params["image_list"]
        applicant_info = params["applicant_info"]
        transaction_info = params["transaction_info"]
        risk_category = params["risk_category"]
        control_duration = params["control_duration"]
        """
        对图片进行相关性审核

        Args:
            images: 图片列表
            image_list: 分类结果
            applicant_info: 申请人信息 {姓名, 身份证号码, 银行卡号}
            transaction_info: 交易信息 {交易时间, 交易金额, 对手姓名, 对手账号}
            risk_category: 风险分类（"普通" 或 "加强"）
            control_duration: 管控时间是否大于4个月（"是" 或 "否"）
        """
        try:
            from relevance_vlm_client import call_vision_llm

            # 格式化分类结果
            image_list_text = self.format_classification_results(image_list)

            # 替换所有占位符
            prompt = self.prompt
            prompt = prompt.replace("{{风险分类}}", risk_category)
            prompt = prompt.replace("{{管控时间}}", control_duration)
            prompt = prompt.replace("{{姓名}}", applicant_info.get("姓名", ""))
            prompt = prompt.replace("{{id_no}}", applicant_info.get("身份证号码", ""))
            prompt = prompt.replace("{{bank_no}}", applicant_info.get("银行卡号", ""))
            prompt = prompt.replace("{{trans_time}}", transaction_info.get("交易时间", ""))
            prompt = prompt.replace("{{trans_amt}}", transaction_info.get("交易金额", ""))
            prompt = prompt.replace("{{opp_name}}", transaction_info.get("对手姓名", ""))
            prompt = prompt.replace("{{opp_acc}}", transaction_info.get("对手账号", ""))
            prompt = prompt.replace("{{image_list}}", image_list_text)

            # 调用 VLM
            logger.info(f"开始相关性审核 {len(images)} 张图片")
            result_text = call_vision_llm(prompt=prompt, images=images, vl_config=self.vl_config)

            result = self.parse_result(result_text)
            return result

        except Exception as e:
            logger.error(f"相关性审核失败: {e}", exc_info=True)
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

        return {"raw_output": result_text}
