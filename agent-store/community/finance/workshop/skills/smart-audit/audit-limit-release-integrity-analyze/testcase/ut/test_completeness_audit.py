"""
完整性审核器 核心方法扩展测试

覆盖 audit() 主流程、4个占位符替换、错误处理、
format_transaction_info 边界、format_classification_results、parse_result
"""

from unittest.mock import patch

import pytest
from completeness_auditor import CompletenessAuditor

VL_CONFIG = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test-model"}


@pytest.fixture
def auditor():
    return CompletenessAuditor(vl_config=VL_CONFIG)


# ============================================================
# 1. audit 主流程与场景（Mock call_vision_llm）
# ============================================================
class TestAudit:
    @staticmethod
    def _capture_prompt():
        captured = {}

        def fake_call(prompt, images, vl_config):
            captured["prompt"] = prompt
            return '{"完整性审核结果": "通过"}'

        return captured, fake_call

    def test_audit_scenario1_enhanced_pass(self, auditor):
        """场景1（加强+≤4月）：占位符替换正确，VLM 返回通过"""
        captured, fake_call = self._capture_prompt()
        with patch("completeness_vlm_client.call_vision_llm", side_effect=fake_call):
            result = auditor.audit(
                images=["img1.jpg"],
                image_list=[{"图片1": {"类型": "关系证明", "图片名称": "结婚证"}}],
                risk_category="加强",
                control_duration="否",
                transaction_info={"交易金额": "50000", "交易时间": "2026-01-01"},
            )
        # 4 个占位符全部替换
        assert "{{风险分类}}" not in captured["prompt"]
        assert "{{管控时间}}" not in captured["prompt"]
        assert "{{流水信息}}" not in captured["prompt"]
        assert "{{图片列表}}" not in captured["prompt"]
        assert "加强" in captured["prompt"]
        assert "50000" in captured["prompt"]
        assert result["完整性审核结果"] == "通过"

    def test_audit_scenario2_normal(self, auditor):
        """场景2（普通+≤4月）"""
        captured, fake_call = self._capture_prompt()
        with patch("completeness_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                images=["img1.jpg"],
                image_list=[],
                risk_category="普通",
                control_duration="否",
            )
        assert "普通" in captured["prompt"]

    def test_audit_scenario3_long_control(self, auditor):
        """场景3（>4月）"""
        captured, fake_call = self._capture_prompt()
        with patch("completeness_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                images=["img1.jpg"],
                image_list=[],
                risk_category="加强",
                control_duration="是",
            )
        assert "是" in captured["prompt"]

    @staticmethod
    def test_audit_error_handling(auditor):
        """VLM 异常返回 error"""
        with patch("completeness_vlm_client.call_vision_llm", side_effect=Exception("timeout")):
            result = auditor.audit(images=["img1.jpg"], image_list=[], risk_category="加强", control_duration="否")
        assert "error" in result
        assert "timeout" in result["error"]

    def test_audit_no_transaction_info(self, auditor):
        """无 transaction_info 时不报错"""
        captured, fake_call = self._capture_prompt()
        with patch("completeness_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                images=["img1.jpg"], image_list=[], risk_category="加强", control_duration="否", transaction_info=None
            )
        # 流水信息占位符替换为某种默认（不报错即可）
        assert "{{流水信息}}" not in captured["prompt"]

    @staticmethod
    def test_audit_code_block_response(auditor):
        """VLM 返回代码块包裹"""
        vlm_resp = '```json\n{"完整性审核结果": "部分通过"}\n```'
        with patch("completeness_vlm_client.call_vision_llm", return_value=vlm_resp):
            result = auditor.audit(images=["img1.jpg"], image_list=[], risk_category="加强", control_duration="否")
        assert result["完整性审核结果"] == "部分通过"


# ============================================================
# 2. format_transaction_info 边界
# ============================================================
class TestFormatTransactionInfo:
    @staticmethod
    def test_full_info(auditor):
        """完整流水信息"""
        info = {"交易金额": "50000", "交易时间": "2026-01-01", "对手姓名": "客户B"}
        result = auditor.format_transaction_info(info)
        assert "50000" in result
        assert "2026-01-01" in result
        assert "客户B" in result

    @staticmethod
    def test_empty_input(auditor):
        """空输入"""
        result = auditor.format_transaction_info(None)
        # 不报错，返回某种默认文本
        assert isinstance(result, str)

    @staticmethod
    def test_partial_fields(auditor):
        """部分字段缺失"""
        info = {"交易金额": "50000"}  # 缺其他字段
        result = auditor.format_transaction_info(info)
        assert "50000" in result

    @staticmethod
    def test_all_empty_dict(auditor):
        """空 dict"""
        result = auditor.format_transaction_info({})
        assert isinstance(result, str)
