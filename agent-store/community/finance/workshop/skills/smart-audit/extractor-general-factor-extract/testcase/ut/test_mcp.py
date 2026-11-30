"""测试 MCP 服务"""

from unittest.mock import MagicMock, patch

import pytest

# 注意：需要安装 fastmcp 才能运行这些测试
try:
    from credential_extractor.mcp_server import (
        extract_credential_info,
        list_credential_types,
        mcp,
    )
except ImportError:
    pytest.skip("fastmcp not installed", allow_module_level=True)


class TestMCPTools:
    """MCP 工具测试"""

    @patch("credential_extractor.mcp_server.CredentialExtractor")
    def test_extract_credential_info_success(self, mock_extractor_class):
        """测试提取工具成功场景"""
        mock_extractor = MagicMock()
        mock_result = MagicMock()
        mock_result.model_dump.return_value = {
            "success": True,
            "data": {"lc_number": "LC12345"},
            "matched_status": {"matched_skill": False, "matched_prompt": True, "credential_type": "信用证"},
        }
        mock_extractor.extract.return_value = mock_result
        mock_extractor_class.return_value = mock_extractor

        result = extract_credential_info(
            credential_type="信用证",
            images=["base64img"],
            vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"},
        )

        assert "success" in result
        assert "True" in result

    @patch("credential_extractor.mcp_server.CredentialExtractor")
    def test_extract_credential_info_failure(self, mock_extractor_class):
        """测试提取工具失败场景"""
        mock_extractor = MagicMock()
        mock_result = MagicMock()
        mock_result.model_dump.return_value = {"success": False, "error_code": 1001, "error_message": "参数校验失败"}
        mock_extractor.extract.return_value = mock_result
        mock_extractor_class.return_value = mock_extractor

        result = extract_credential_info(
            credential_type="",
            images=["base64img"],
            vl_config={"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"},
        )

        assert "success" in result
        assert "False" in result

    @patch("credential_extractor.mcp_server.CredentialExtractor")
    def test_list_credential_types(self, mock_extractor_class):
        """测试列出凭证类型"""
        mock_extractor = MagicMock()
        mock_extractor.list_available_types.return_value = ["信用证", "发票"]
        mock_extractor_class.return_value = mock_extractor

        result = list_credential_types()

        assert "types" in result
        assert "信用证" in result


class TestMCPServer:
    """MCP 服务测试"""

    @staticmethod
    def test_mcp_instance_created():
        """测试 MCP 实例创建"""
        assert mcp is not None
        assert mcp.name == "credential-extractor"
