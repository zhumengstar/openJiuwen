"""测试核心框架"""

from unittest.mock import MagicMock, patch

from credential_extractor.core import CredentialExtractor, extract
from credential_extractor.models import (
    ErrorCode,
    ExtractResult,
    MatchedStatus,
)


class TestCredentialExtractor:
    """CredentialExtractor 类测试"""

    @staticmethod
    def test_extract_empty_credential_type():
        """测试空凭证类型"""
        extractor = CredentialExtractor()
        result = extractor.extract(
            {
                "credential_type": "",
                "images": ["base64img"],
                "vl_config": {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"},
            }
        )

        assert result.success is False
        assert result.error_code == ErrorCode.PARAM_VALIDATION_FAILED
        assert "凭证类型不能为空" in result.error_message

    @staticmethod
    def test_extract_empty_images():
        """测试空图片列表"""
        extractor = CredentialExtractor()
        result = extractor.extract(
            {
                "credential_type": "信用证",
                "images": [],
                "vl_config": {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"},
            }
        )

        assert result.success is False
        assert result.error_code == ErrorCode.PARAM_VALIDATION_FAILED
        assert "图片列表不能为空" in result.error_message

    @staticmethod
    def test_extract_invalid_vl_config():
        """测试无效 VL 配置"""
        extractor = CredentialExtractor()
        result = extractor.extract({"credential_type": "信用证", "images": ["base64img"], "vl_config": {}})

        assert result.success is False
        assert result.error_code == ErrorCode.PARAM_VALIDATION_FAILED

    @patch("credential_extractor.core.VLClient")
    def test_extract_with_default_prompt(self, mock_vl_client_class):
        """测试使用默认 Prompt"""
        # Mock VL 客户端
        mock_client = MagicMock()
        mock_client.call_vl_model.return_value = {"success": True, "data": {"document_type": "测试凭证"}}
        mock_vl_client_class.return_value = mock_client

        extractor = CredentialExtractor()
        result = extractor.extract(
            {
                "credential_type": "未知凭证类型",
                "images": ["base64img"],
                "vl_config": {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"},
            }
        )

        assert result.success is True
        assert result.matched_status.matched_skill is False
        assert result.matched_status.matched_prompt is False
        mock_client.close.assert_called_once()

    @staticmethod
    def test_list_available_types():
        """测试列出可用类型"""
        extractor = CredentialExtractor()
        types = extractor.list_available_types()

        # 应该至少包含 default 和配置文件中的类型
        assert isinstance(types, list)


class TestExtractFunction:
    """便捷 extract 函数测试"""

    @patch("credential_extractor.core.CredentialExtractor")
    def test_extract_function_calls_extractor(self, mock_extractor_class):
        """测试 extract 函数调用提取器"""
        mock_extractor = MagicMock()
        mock_result = ExtractResult(
            success=True, data={"test": "data"}, matched_status=MatchedStatus(credential_type="信用证")
        )
        mock_extractor.extract.return_value = mock_result
        mock_extractor_class.return_value = mock_extractor

        result = extract(
            {
                "credential_type": "信用证",
                "images": ["img"],
                "vl_config": {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"},
            }
        )

        assert result["success"] is True
        mock_extractor.extract.assert_called_once()
