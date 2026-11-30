"""
信用证提取器 流水线核心逻辑测试

覆盖纯函数：parse_json_response / _normalize_date / _post_process / _merge_llm_results
LLMClient: call_llm（成功/HTTP错误/超时/异常）+ parse_json_response + close
extract: 单图 VL 路径、多图两阶段流水线、全失败处理、custom_prompt
"""

import json
from unittest.mock import MagicMock, patch

from credential_extractor.models import ErrorCode

# conftest.py 已将 scripts 与 credential_extractor 加入 sys.path
from extractor import (
    LLMClient,
    _merge_llm_results,
    _normalize_date,
    _post_process,
    parse_json_response,
)


# ============================================================
# 1. parse_json_response 多格式
# ============================================================
class TestParseJsonResponse:
    @staticmethod
    def test_direct_json():
        assert parse_json_response('{"a": 1}') == {"a": 1}

    @staticmethod
    def test_json_code_block():
        """```json 代码块"""
        text = '```json\n{"a": 1}\n```'
        assert parse_json_response(text) == {"a": 1}

    @staticmethod
    def test_plain_code_block():
        """``` 代码块（无 json 标识）"""
        text = '```\n{"a": 1}\n```'
        assert parse_json_response(text) == {"a": 1}

    @staticmethod
    def test_brace_extraction():
        """文本中嵌入 JSON"""
        assert parse_json_response('prefix {"a": 1} suffix') == {"a": 1}

    @staticmethod
    def test_failure_returns_raw_text():
        """无法解析返回 raw_text"""
        result = parse_json_response("not json at all")
        assert result == {"raw_text": "not json at all"}


# ============================================================
# 2. _normalize_date 5 种日期格式
# ============================================================
class TestNormalizeDate:
    @staticmethod
    def test_already_standard():
        """已标准 YYYY-MM-DD"""
        assert _normalize_date("2026-01-15") == "2026-01-15"

    @staticmethod
    def test_yyyymmdd():
        """YYYYMMDD → YYYY-MM-DD"""
        assert _normalize_date("20260115") == "2026-01-15"

    @staticmethod
    def test_dd_mm_yyyy():
        """DD/MM/YYYY → YYYY-MM-DD"""
        assert _normalize_date("15/01/2026") == "2026-01-15"

    @staticmethod
    def test_dd_dot_mm_dot_yyyy():
        """DD.MM.YYYY → YYYY-MM-DD"""
        assert _normalize_date("15.01.2026") == "2026-01-15"

    @staticmethod
    def test_chinese_format():
        """中文日期 2026年1月15日 → YYYY-MM-DD"""
        assert _normalize_date("2026年1月5日") == "2026-01-05"

    @staticmethod
    def test_empty_returns_none():
        """空字符串返回 None"""
        assert _normalize_date("") is None

    @staticmethod
    def test_null_returns_none():
        """ "null" 返回 None"""
        assert _normalize_date("null") is None

    @staticmethod
    def test_unparseable_returns_original():
        """无法解析返回原字符串（strip）"""
        assert _normalize_date("not a date") == "not a date"


# ============================================================
# 3. _post_process 数据清理
# ============================================================
class TestPostProcess:
    @staticmethod
    def test_html_entities_cleanup():
        """HTML 实体清理 &nbsp; / <br/>"""
        data = {"field": "a&nbsp;b<br/>c"}
        result = _post_process(data)
        assert result["field"] == "a b\nc"

    @staticmethod
    def test_null_and_empty_to_none():
        """None 与空字符串转 None"""
        data = {"a": None, "b": "", "c": "keep"}
        result = _post_process(data)
        assert result["a"] is None
        assert result["b"] is None
        assert result["c"] == "keep"

    @staticmethod
    def test_dict_subfield_cleanup():
        """dict 子字段清理"""
        data = {"obj": {"x": "a&nbsp;b", "y": "", "z": None}}
        result = _post_process(data)
        assert result["obj"]["x"] == "a b"
        assert result["obj"]["y"] is None
        assert result["obj"]["z"] is None

    @staticmethod
    def test_list_item_cleanup():
        """list 元素清理"""
        data = {"items": ["a&nbsp;b", "c"]}
        result = _post_process(data)
        assert result["items"] == ["a b", "c"]

    @staticmethod
    def test_date_field_normalized():
        """含 Date 的字段触发日期归一化"""
        data = {"expiryDate": "20260115"}
        result = _post_process(data)
        assert result["expiryDate"] == "2026-01-15"

    @staticmethod
    def test_string_stripped():
        """字符串 strip"""
        data = {"field": "  spaced  "}
        result = _post_process(data)
        assert result["field"] == "spaced"

    @staticmethod
    def test_non_string_preserved():
        """非字符串值原样保留"""
        data = {"num": 123, "flag": True}
        result = _post_process(data)
        assert result["num"] == 123
        assert result["flag"] is True


# ============================================================
# 4. _merge_llm_results 合并逻辑
# ============================================================
class TestMergeLlmResults:
    @staticmethod
    def test_all_success_merge():
        """全部成功的合并"""
        results = [
            {"success": True, "prompt_name": "k1", "data": {"a": 1, "b": 2}},
            {"success": True, "prompt_name": "k2", "data": {"c": 3}},
        ]
        merged = _merge_llm_results(results)
        assert merged == {"a": 1, "b": 2, "c": 3}

    @staticmethod
    def test_partial_failure_skipped():
        """部分失败跳过合并"""
        results = [
            {"success": True, "prompt_name": "k1", "data": {"a": 1}},
            {"success": False, "prompt_name": "k2", "error_message": "fail"},
        ]
        merged = _merge_llm_results(results)
        assert merged == {"a": 1}

    @staticmethod
    def test_null_then_nonnull_overrides():
        """先 null 后非 null，非 null 覆盖"""
        results = [
            {"success": True, "prompt_name": "k1", "data": {"a": None}},
            {"success": True, "prompt_name": "k2", "data": {"a": "value"}},
        ]
        merged = _merge_llm_results(results)
        assert merged["a"] == "value"

    @staticmethod
    def test_dict_merge():
        """dict 字段深度合并"""
        results = [
            {"success": True, "prompt_name": "k1", "data": {"obj": {"x": 1}}},
            {"success": True, "prompt_name": "k2", "data": {"obj": {"y": 2}}},
        ]
        merged = _merge_llm_results(results)
        assert merged["obj"] == {"x": 1, "y": 2}

    @staticmethod
    def test_list_merge():
        """list 字段拼接"""
        results = [
            {"success": True, "prompt_name": "k1", "data": {"items": [1, 2]}},
            {"success": True, "prompt_name": "k2", "data": {"items": [3]}},
        ]
        merged = _merge_llm_results(results)
        assert merged["items"] == [1, 2, 3]

    @staticmethod
    def test_all_failure_returns_empty():
        """全部失败返回空 dict"""
        results = [
            {"success": False, "prompt_name": "k1"},
            {"success": False, "prompt_name": "k2"},
        ]
        assert _merge_llm_results(results) == {}

    @staticmethod
    def test_empty_results():
        """空列表返回空 dict"""
        assert _merge_llm_results([]) == {}


# ============================================================
# 5. LLMClient.call_llm（Mock httpx.Client）
# ============================================================
class TestLLMClientCallLlm:
    @staticmethod
    def _mock_response(status=200, json_body=None, text=""):
        resp = MagicMock()
        resp.status_code = status
        resp.text = text or json.dumps(json_body or {})
        resp.json.return_value = json_body or {}
        return resp

    def test_call_success(self):
        """成功调用返回解析数据"""
        client = LLMClient({"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"})
        resp_body = {"choices": [{"message": {"content": '{"a": 1}'}}]}
        with patch.object(client.client, "post", return_value=self._mock_response(200, resp_body)):
            result = client.call_llm("prompt")
        assert result["success"] is True
        assert result["data"] == {"a": 1}
        client.close()

    def test_call_http_error(self):
        """HTTP 非 200 返回失败"""
        client = LLMClient({"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"})
        with patch.object(client.client, "post", return_value=self._mock_response(500, text="server error")):
            result = client.call_llm("prompt")
        assert result["success"] is False
        assert result["error_code"] == ErrorCode.VL_MODEL_CALL_FAILED
        assert "500" in result["error_message"]
        client.close()

    @staticmethod
    def test_call_timeout():
        """超时返回失败"""
        import httpx

        client = LLMClient({"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"})
        with patch.object(client.client, "post", side_effect=httpx.TimeoutException("timed out")):
            result = client.call_llm("prompt")
        assert result["success"] is False
        assert "超时" in result["error_message"]
        client.close()

    @staticmethod
    def test_call_exception():
        """其他异常返回失败"""
        client = LLMClient({"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"})
        with patch.object(client.client, "post", side_effect=Exception("conn refused")):
            result = client.call_llm("prompt")
        assert result["success"] is False
        assert "conn refused" in result["error_message"]
        client.close()

    @staticmethod
    def test_init_defaults():
        """默认配置"""
        client = LLMClient({"api_key": "k"})
        assert client.model == "__YOUR_LLM_MODEL__"
        assert client.timeout == 300
        assert client.max_tokens == 4096
        client.close()

    @staticmethod
    def test_parse_json_response_method():
        """parse_json_response 方法委托给模块函数"""
        client = LLMClient({"api_key": "k"})
        assert client.parse_json_response('{"a": 1}') == {"a": 1}
        client.close()


# ============================================================
# 6. extract 主流程（Mock VLClient / LLMClient）
# ============================================================
class TestExtract:
    @staticmethod
    def test_extract_requires_images():
        """空图片返回错误（继承自参数校验）"""
        from extractor import extract

        result = extract(
            images=[], vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"}
        )
        assert result["success"] is False
        assert result["error_code"] is not None

    @staticmethod
    def test_extract_invalid_vl_config():
        """无效 VL 配置返回参数校验失败"""
        from extractor import extract

        result = extract(
            images=["img1"],
            vl_config={},  # 缺 api_key 等
        )
        assert result["success"] is False
        assert result["error_code"] == ErrorCode.PARAM_VALIDATION_FAILED

    @staticmethod
    def test_extract_single_image_vl_success():
        """单图 VL 路径成功"""
        from extractor import extract

        vl_result = {"success": True, "data": {"raw_text": '{"lc_number": "LC123"}'}}

        with patch("extractor.VLClient") as mock_vl, patch("extractor._post_process", side_effect=lambda d: d):
            instance = mock_vl.return_value
            instance.call_vl_model.return_value = vl_result
            result = extract(
                images=["img1"], vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"}
            )
        assert result["success"] is True
        assert result["data"]["lc_number"] == "LC123"

    @staticmethod
    def test_extract_single_image_vl_failure():
        """单图 VL 失败返回错误"""
        from extractor import extract

        vl_result = {"success": False, "error_code": ErrorCode.VL_MODEL_CALL_FAILED, "error_message": "vl fail"}

        with patch("extractor.VLClient") as mock_vl:
            instance = mock_vl.return_value
            instance.call_vl_model.return_value = vl_result
            result = extract(
                images=["img1"], vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"}
            )
        assert result["success"] is False
        assert result["error_message"] == "vl fail"

    @staticmethod
    def test_extract_multi_image_all_vl_failure():
        """多图全部 VL 失败"""
        from extractor import extract

        vl_result = {"success": False, "error_message": "vl fail"}

        with patch("extractor.VLClient") as mock_vl:
            instance = mock_vl.return_value
            instance.call_vl_model.return_value = vl_result
            result = extract(
                images=["img1", "img2"],
                vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"},
            )
        assert result["success"] is False
        assert "VL" in result["error_message"] or "失败" in result["error_message"]

    @staticmethod
    def test_extract_multi_image_custom_prompt_single_mode():
        """多图 + custom_prompt 走单一 LLM 模式"""
        from extractor import extract

        vl_result = {"success": True, "data": {"raw_text": "<html>content</html>"}}
        llm_result = {"success": True, "data": {"field": "value"}, "raw_response": "raw"}

        with (
            patch("extractor.VLClient") as mock_vl,
            patch("extractor.LLMClient") as mock_llm,
            patch("extractor._post_process", side_effect=lambda d: d),
        ):
            vl_instance = mock_vl.return_value
            vl_instance.call_vl_model.return_value = vl_result
            llm_instance = mock_llm.return_value
            llm_instance.call_llm.return_value = llm_result

            result = extract(
                images=["img1", "img2"],
                vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "m"},
                custom_prompt="extract with <original text>",
            )
        assert result["success"] is True
        assert result["data"]["field"] == "value"
