"""
相关性审核器 核心方法扩展测试

覆盖 audit() 主流程、9个占位符替换、3类场景、错误处理、
format_classification_results、parse_result
"""

from unittest.mock import patch

import pytest
from relevance_auditor import RelevanceAuditor

VL_CONFIG = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test-model"}

APPLICANT = {"姓名": "客户甲", "身份证号码": "000000********0000", "银行卡号": "00000000****0000000"}
TRANSACTION = {"交易时间": "2026-01-01", "交易金额": "50000", "对手姓名": "客户乙", "对手账号": "00000000****0000000"}


@pytest.fixture
def auditor():
    return RelevanceAuditor(vl_config=VL_CONFIG)


def _capture_prompt():
    captured = {}

    def fake_call(prompt, images, vl_config):
        captured["prompt"] = prompt
        return '{"推导结论": "强相关"}'

    return captured, fake_call


# ============================================================
# 1. audit 主流程与场景
# ============================================================
class TestAudit:
    @staticmethod
    def test_audit_enhanced_strong(auditor):
        """加强类场景：9个占位符全部替换"""
        captured, fake_call = _capture_prompt()
        with patch("relevance_vlm_client.call_vision_llm", side_effect=fake_call):
            result = auditor.audit(
                {
                    "images": ["img1.jpg"],
                    "image_list": [{"图片1": {"类型": "身份类", "图片名称": "本人身份证"}}],
                    "applicant_info": APPLICANT,
                    "transaction_info": TRANSACTION,
                    "risk_category": "加强",
                    "control_duration": "否",
                }
            )
        # 9 个占位符全部替换
        placeholders = [
            "{{风险分类}}",
            "{{管控时间}}",
            "{{姓名}}",
            "{{id_no}}",
            "{{bank_no}}",
            "{{trans_time}}",
            "{{trans_amt}}",
            "{{opp_name}}",
            "{{opp_acc}}",
            "{{image_list}}",
        ]
        for p in placeholders:
            assert p not in captured["prompt"], f"占位符未替换: {p}"
        # 值正确注入
        assert "客户甲" in captured["prompt"]
        assert "客户乙" in captured["prompt"]
        assert "50000" in captured["prompt"]
        assert result["推导结论"] == "强相关"

    @staticmethod
    def test_audit_normal_scenario(auditor):
        """普通类场景"""
        captured, fake_call = _capture_prompt()
        with patch("relevance_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                {
                    "images": ["img1.jpg"],
                    "image_list": [],
                    "applicant_info": APPLICANT,
                    "transaction_info": TRANSACTION,
                    "risk_category": "普通",
                    "control_duration": "否",
                }
            )
        assert "普通" in captured["prompt"]

    @staticmethod
    def test_audit_long_control_scenario(auditor):
        """>4月场景"""
        captured, fake_call = _capture_prompt()
        with patch("relevance_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                {
                    "images": ["img1.jpg"],
                    "image_list": [],
                    "applicant_info": APPLICANT,
                    "transaction_info": TRANSACTION,
                    "risk_category": "加强",
                    "control_duration": "是",
                }
            )
        assert "是" in captured["prompt"]

    @staticmethod
    def test_audit_partial_applicant_info(auditor):
        """申请人信息部分缺失（占位符替换为空字符串）"""
        captured, fake_call = _capture_prompt()
        with patch("relevance_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                {
                    "images": ["img1.jpg"],
                    "image_list": [],
                    "applicant_info": {"姓名": "客户甲"},
                    "transaction_info": TRANSACTION,
                    "risk_category": "加强",
                    "control_duration": "否",
                }
            )
        assert "{{id_no}}" not in captured["prompt"]
        assert "{{bank_no}}" not in captured["prompt"]

    @staticmethod
    def test_audit_error_handling(auditor):
        """VLM 异常返回 error"""
        with patch("relevance_vlm_client.call_vision_llm", side_effect=Exception("api fail")):
            result = auditor.audit(
                {
                    "images": ["img1.jpg"],
                    "image_list": [],
                    "applicant_info": APPLICANT,
                    "transaction_info": TRANSACTION,
                    "risk_category": "加强",
                    "control_duration": "否",
                }
            )
        assert "error" in result
        assert "api fail" in result["error"]

    @staticmethod
    def test_audit_code_block_response(auditor):
        """VLM 返回代码块"""
        vlm_resp = '```json\n{"推导结论": "不相关"}\n```'
        with patch("relevance_vlm_client.call_vision_llm", return_value=vlm_resp):
            result = auditor.audit(
                {
                    "images": ["img1.jpg"],
                    "image_list": [],
                    "applicant_info": APPLICANT,
                    "transaction_info": TRANSACTION,
                    "risk_category": "加强",
                    "control_duration": "否",
                }
            )
        assert result["推导结论"] == "不相关"

    @staticmethod
    def test_audit_passes_images_and_config(auditor):
        """images 与 vl_config 正确传递"""
        captured = {}

        def fake_call(prompt, images, vl_config):
            captured["images"] = images
            captured["vl_config"] = vl_config
            return '{"推导结论": "强相关"}'

        with patch("relevance_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(
                {
                    "images": ["a.jpg", "b.jpg"],
                    "image_list": [],
                    "applicant_info": APPLICANT,
                    "transaction_info": TRANSACTION,
                    "risk_category": "加强",
                    "control_duration": "否",
                }
            )
        assert captured["images"] == ["a.jpg", "b.jpg"]
        assert captured["vl_config"] == VL_CONFIG


# ============================================================
# 2. format_classification_results 与 parse_result
# ============================================================
class TestFormatAndParse:
    @staticmethod
    def test_format_standard(auditor):
        result = auditor.format_classification_results([{"图片1": {"类型": "身份类", "图片名称": "身份证"}}])
        assert "身份类" in result and "身份证" in result

    @staticmethod
    def test_format_empty(auditor):
        assert auditor.format_classification_results([]) == "无分类信息"

    @staticmethod
    def test_parse_direct_json(auditor):
        assert auditor.parse_result('{"a":1}') == {"a": 1}

    @staticmethod
    def test_parse_code_block(auditor):
        assert auditor.parse_result('```json\n{"a":1}\n```') == {"a": 1}

    @staticmethod
    def test_parse_brace_extraction(auditor):
        assert auditor.parse_result('text {"a":1} text') == {"a": 1}

    @staticmethod
    def test_parse_failure_returns_raw(auditor):
        assert auditor.parse_result("nope") == {"raw_output": "nope"}
