"""测试 VL 客户端"""

import base64
from unittest.mock import patch

import pytest
from credential_extractor.models import ErrorCode, VLConfig
from credential_extractor.vl_client import VLClient


class TestVLClient:
    """VLClient 类测试"""

    @staticmethod
    def test_init():
        """测试初始化"""
        config = VLConfig(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"),
            api_url="__YOUR_BASE_URL__",
            model="test_model",
            timeout=30,
        )
        client = VLClient(config)

        assert client.config.api_key == "test_key"
        assert client.config.api_url == "__YOUR_BASE_URL__"
        client.close()

    @staticmethod
    def test_validate_base64_valid():
        """测试有效的 Base64 校验"""
        config = VLConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="test", model="test")
        client = VLClient(config)

        valid_base64 = base64.b64encode(b"test").decode()
        assert client.validate_base64(valid_base64) is True
        client.close()

    @staticmethod
    def test_validate_base64_invalid():
        """测试无效的 Base64 校验"""
        config = VLConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="test", model="test")
        client = VLClient(config)

        assert client.validate_base64("invalid!!!") is False
        client.close()

    @staticmethod
    def test_parse_response_json():
        """测试解析 JSON 响应"""
        config = VLConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="test", model="test")
        client = VLClient(config)

        json_text = '{"key": "value"}'
        result = client.parse_response(json_text)
        assert result == {"key": "value"}
        client.close()

    @staticmethod
    def test_parse_response_markdown_json():
        """测试解析 Markdown 包裹的 JSON"""
        config = VLConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="test", model="test")
        client = VLClient(config)

        markdown_text = '```json\n{"key": "value"}\n```'
        result = client.parse_response(markdown_text)
        assert result == {"key": "value"}
        client.close()

    @staticmethod
    def test_parse_response_raw_text():
        """测试解析非 JSON 文本"""
        config = VLConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="test", model="test")
        client = VLClient(config)

        text = "This is plain text"
        result = client.parse_response(text)
        assert result == {"raw_text": "This is plain text"}
        client.close()

    @patch("httpx.Client.post")
    def test_call_vl_model_invalid_base64(self, mock_post):
        """测试调用 VL 模型时 Base64 无效"""
        config = VLConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="test", model="test")
        client = VLClient(config)

        result = client.call_vl_model(["invalid_base64!!!"], "test prompt")

        assert result["success"] is False
        assert result["error_code"] == ErrorCode.BASE64_DECODE_FAILED
        client.close()


class TestVLClientIntegration:
    """VL 客户端集成测试（需要真实 API）"""

    @pytest.mark.skip(reason="需要真实 API 配置")
    @staticmethod
    def test_real_api_call():
        """测试真实 API 调用"""
        # 此测试需要真实的 API 配置
        config = VLConfig(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"),
            api_url="__YOUR_BASE_URL__",
            model="__YOUR_MODEL_NAME__",
        )
        client = VLClient(config)

        # 创建一个简单的测试图片 Base64
        # 这里需要一个真实的图片 Base64
        test_image = base64.b64encode(b"fake_image_data").decode()

        result = client.call_vl_model([test_image], "请识别这张图片的内容")

        # 验证结果
        assert result["success"] is True or result["error_code"] is not None
        client.close()
