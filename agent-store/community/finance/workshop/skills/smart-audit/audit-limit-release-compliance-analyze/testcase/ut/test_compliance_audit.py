"""
合规性审核器 核心方法扩展测试

覆盖 audit() 主流程、占位符替换、错误处理、
format_classification_results 多格式、parse_result 多格式、
compliance_prompt_utils 辅助函数
"""

import json
from unittest.mock import patch

import compliance_prompt_utils as prompt_utils
import pytest

# conftest.py 已将 scripts 目录加入 sys.path
from compliance_auditor import ComplianceAuditor

VL_CONFIG = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test-model"}


@pytest.fixture
def auditor():
    return ComplianceAuditor(vl_config=VL_CONFIG)


# ============================================================
# 1. audit 主流程（Mock call_vision_llm）
# ============================================================
class TestAudit:
    @staticmethod
    def test_audit_success(auditor):
        """audit 正常流程：Mock VLM 返回合规结果，验证占位符替换与解析"""
        vlm_response = json.dumps(
            {"详细推导过程": "图片1通过", "合规性审核推导过程总结": "全部通过", "合规性审核结果": [{"图片1": "通过"}]},
            ensure_ascii=False,
        )

        captured_prompt = {}

        def fake_call(prompt, images, vl_config):
            captured_prompt["prompt"] = prompt
            return vlm_response

        image_list = [{"图片1": {"类型": "身份类", "图片名称": "本人身份证"}}]
        with patch("compliance_vlm_client.call_vision_llm", side_effect=fake_call):
            result = auditor.audit(images=["img1.jpg"], image_list=image_list)

        # 占位符已被替换（不再含 {{image_list}}）
        assert "{{image_list}}" not in captured_prompt["prompt"]
        assert "身份类" in captured_prompt["prompt"]
        assert "本人身份证" in captured_prompt["prompt"]
        # 结果正确解析
        assert result["合规性审核结果"] == [{"图片1": "通过"}]

    @staticmethod
    def test_audit_error_handling(auditor):
        """VLM 抛异常时返回 {"error": ...}"""
        with patch("compliance_vlm_client.call_vision_llm", side_effect=Exception("network error")):
            result = auditor.audit(images=["img1.jpg"], image_list=[{"图片1": {"类型": "身份类"}}])
        assert "error" in result
        assert "network error" in result["error"]

    @staticmethod
    def test_audit_passes_images_to_vlm(auditor):
        """images 参数正确传给 call_vision_llm"""
        captured = {}

        def fake_call(prompt, images, vl_config):
            captured["images"] = images
            captured["vl_config"] = vl_config
            return '{"合规性审核结果": []}'

        with patch("compliance_vlm_client.call_vision_llm", side_effect=fake_call):
            auditor.audit(images=["a.jpg", "b.jpg"], image_list=[])

        assert captured["images"] == ["a.jpg", "b.jpg"]
        assert captured["vl_config"] == VL_CONFIG

    @staticmethod
    def test_audit_with_code_block_response(auditor):
        """VLM 返回 ```json``` 包裹时能解析"""
        vlm_response = '```json\n{"合规性审核结果": [{"图片1": "不通过"}]}\n```'
        with patch("compliance_vlm_client.call_vision_llm", return_value=vlm_response):
            result = auditor.audit(images=["img1.jpg"], image_list=[{"图片1": {"类型": "身份类"}}])
        assert result["合规性审核结果"] == [{"图片1": "不通过"}]

    @staticmethod
    def test_audit_unparseable_response(auditor):
        """VLM 返回无法解析的文本时返回 raw_output"""
        with patch("compliance_vlm_client.call_vision_llm", return_value="无法解析的文本"):
            result = auditor.audit(images=["img1.jpg"], image_list=[])
        assert "raw_output" in result


# ============================================================
# 2. format_classification_results 多格式
# ============================================================
class TestFormatClassificationResults:
    @staticmethod
    def test_format1_standard(auditor):
        """标准格式 {"图片1": {"类型":..., "图片名称":...}}"""
        image_list = [{"图片1": {"类型": "身份类", "图片名称": "本人身份证"}}]
        result = auditor.format_classification_results(image_list)
        assert "图片1" in result
        assert "身份类" in result
        assert "本人身份证" in result

    @staticmethod
    def test_format2_name_type(auditor):
        """第二种格式用 type/name 键"""
        image_list = [{"图片1": {"type": "来源类", "name": "合同"}}]
        result = auditor.format_classification_results(image_list)
        assert "来源类" in result
        assert "合同" in result

    @staticmethod
    def test_empty_list(auditor):
        """空列表返回'无分类信息'"""
        assert auditor.format_classification_results([]) == "无分类信息"

    @staticmethod
    def test_non_dict_value(auditor):
        """值为非 dict 时原样输出"""
        image_list = [{"图片1": "some string"}]
        result = auditor.format_classification_results(image_list)
        assert "some string" in result


# ============================================================
# 3. parse_result 多格式
# ============================================================
class TestParseResult:
    @staticmethod
    def test_direct_json(auditor):
        """直接 JSON"""
        text = '{"key": "value"}'
        assert auditor.parse_result(text) == {"key": "value"}

    @staticmethod
    def test_code_block_json(auditor):
        """```json 代码块"""
        text = '```json\n{"key": "value"}\n```'
        assert auditor.parse_result(text) == {"key": "value"}

    @staticmethod
    def test_brace_extraction(auditor):
        """大括号内容提取"""
        text = '前缀 {"key": "value"} 后缀'
        assert auditor.parse_result(text) == {"key": "value"}

    @staticmethod
    def test_failure_returns_raw(auditor):
        """解析失败返回 raw_output"""
        result = auditor.parse_result("not json at all")
        assert result == {"raw_output": "not json at all"}


# ============================================================
# 4. compliance_prompt_utils 辅助函数
# ============================================================
class TestPromptUtils:
    @staticmethod
    def test_replace_inputs_placeholder_substitution():
        """<inputs> 占位符替换"""
        prompt = "输入：<inputs>"
        result = prompt_utils.replace_inputs_placeholder(prompt, "数据内容", ["图1", "图2"])
        assert "数据内容" in result
        assert "第1张图片：图1" in result
        assert "<inputs>" not in result

    @staticmethod
    def test_replace_inputs_placeholder_append_when_no_marker():
        """无 <inputs> 标记时追加到末尾"""
        prompt = "原始提示词"
        result = prompt_utils.replace_inputs_placeholder(prompt, "数据", None)
        assert "数据" in result
        assert "输入数据" in result

    @staticmethod
    def test_replace_inputs_placeholder_empty():
        """无输入数据时原样返回"""
        prompt = "原始提示词"
        assert prompt_utils.replace_inputs_placeholder(prompt, None, None) == prompt

    @staticmethod
    def test_replace_inputs_placeholder_with_dict_data():
        """dict 输入数据转 JSON"""
        prompt = "<inputs>"
        result = prompt_utils.replace_inputs_placeholder(prompt, {"a": 1}, None)
        assert '"a": 1' in result

    @staticmethod
    def test_replace_placeholders_basic():
        """{{key}} 占位符替换"""
        prompt = "申请人：{{姓名}}，金额：{{金额}}"
        result = prompt_utils.replace_placeholders(prompt, {"姓名": "客户A", "金额": "10000"})
        assert result == "申请人：客户A，金额：10000"

    @staticmethod
    def test_replace_placeholders_with_spaces():
        """{{ key }} 带空格格式"""
        prompt = "申请人：{{ 姓名 }}"
        result = prompt_utils.replace_placeholders(prompt, {"姓名": "客户B"})
        assert result == "申请人：客户B"

    @staticmethod
    def test_replace_placeholders_dict_value():
        """dict 值转 JSON 字符串"""
        prompt = "数据：{{data}}"
        result = prompt_utils.replace_placeholders(prompt, {"data": {"a": 1}})
        assert '"a": 1' in result

    @staticmethod
    def test_replace_placeholders_none_value():
        """None 值替换为空字符串"""
        prompt = "值：{{x}}"
        result = prompt_utils.replace_placeholders(prompt, {"x": None})
        assert result == "值："

    @staticmethod
    def test_format_image_list_simple():
        """simple 风格格式化"""
        image_list = [{"name": "身份证.png", "type": "身份类"}]
        result = prompt_utils.format_image_list(image_list, "simple")
        assert "身份证.png" in result
        assert "身份类" in result

    @staticmethod
    def test_format_image_list_detailed():
        """detailed 风格格式化"""
        image_list = [{"name": "身份证.png", "type": "身份类", "subtype": "本人身份证"}]
        result = prompt_utils.format_image_list(image_list, "detailed")
        assert "身份证.png" in result
        assert "类型：身份类" in result
        assert "子类型：本人身份证" in result

    @staticmethod
    def test_format_image_list_empty():
        """空列表返回空字符串"""
        assert prompt_utils.format_image_list([]) == ""

    @staticmethod
    def test_format_image_list_chinese_keys():
        """支持中文键名（图片名称/类型）"""
        image_list = [{"图片名称": "合同.jpg", "类型": "来源类"}]
        result = prompt_utils.format_image_list(image_list, "simple")
        assert "合同.jpg" in result
        assert "来源类" in result
