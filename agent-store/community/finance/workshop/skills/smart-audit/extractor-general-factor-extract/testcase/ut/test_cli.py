"""测试 CLI"""

import base64
import os
import tempfile
from unittest.mock import MagicMock, patch

import pytest
from click.testing import CliRunner
from credential_extractor.cli import cli, load_image_as_base64


class TestLoadImageAsBase64:
    """图片加载函数测试"""

    @staticmethod
    def test_load_image_file():
        """测试加载图片文件"""
        # 创建临时图片文件
        with tempfile.NamedTemporaryFile(suffix=".jpg", delete=False) as f:
            f.write(b"fake image data")
            temp_file = f.name

        try:
            result = load_image_as_base64(temp_file)
            # 验证返回的是有效的 Base64
            decoded = base64.b64decode(result)
            assert decoded == b"fake image data"
        finally:
            os.unlink(temp_file)

    @staticmethod
    def test_load_base64_file():
        """测试加载 Base64 文件"""
        test_data = base64.b64encode(b"test data").decode()

        with tempfile.NamedTemporaryFile(suffix=".b64", mode="w", delete=False) as f:
            f.write(test_data)
            temp_file = f.name

        try:
            result = load_image_as_base64(temp_file)
            assert result == test_data
        finally:
            os.unlink(temp_file)

    @staticmethod
    def test_load_base64_string():
        """测试直接传入 Base64 字符串"""
        test_data = base64.b64encode(b"test data").decode()

        # 传入不存在的路径（会被当作 Base64 字符串处理）
        result = load_image_as_base64(test_data)
        assert result == test_data

    @staticmethod
    def test_load_invalid_path():
        """测试无效路径"""
        with pytest.raises(ValueError) as exc_info:
            load_image_as_base64("/nonexistent/path/invalid.jpg")
        assert "不存在" in str(exc_info.value)

    @staticmethod
    def test_load_invalid_base64():
        """测试无效的 Base64 字符串"""
        with pytest.raises(ValueError) as exc_info:
            load_image_as_base64("not_valid_base64!!!")
        assert "不是有效的 Base64" in str(exc_info.value)


class TestCLI:
    """CLI 测试"""

    @staticmethod
    def test_cli_group_exists():
        """测试 CLI 组存在"""
        runner = CliRunner()
        result = runner.invoke(cli, ["--help"])

        assert result.exit_code == 0
        assert "凭证信息提取器" in result.output

    @staticmethod
    def test_list_types_command():
        """测试列出类型命令"""
        runner = CliRunner()

        with patch("credential_extractor.cli.CredentialExtractor") as mock:
            mock_instance = MagicMock()
            mock_instance.list_available_types.return_value = ["信用证", "发票"]
            mock.return_value = mock_instance

            result = runner.invoke(cli, ["list-types"])

            assert result.exit_code == 0
            assert "信用证" in result.output

    @patch("credential_extractor.cli.CredentialExtractor")
    def test_extract_command_missing_args(self, mock_extractor):
        """测试提取命令缺少参数"""
        runner = CliRunner()

        result = runner.invoke(cli, ["extract"])

        assert result.exit_code != 0
        assert "Missing option" in result.output or "required" in result.output.lower()

    @patch("credential_extractor.cli.CredentialExtractor")
    def test_extract_command_success(self, mock_extractor_class):
        """测试提取命令成功"""
        mock_extractor = MagicMock()
        mock_result = MagicMock()
        mock_result.model_dump.return_value = {
            "success": True,
            "data": {"test": "data"},
            "matched_status": {"matched_skill": False},
        }
        mock_result.success = True
        mock_extractor.extract.return_value = mock_result
        mock_extractor_class.return_value = mock_extractor

        runner = CliRunner()

        # 创建临时 Base64 文件
        with tempfile.NamedTemporaryFile(mode="w", suffix=".b64", delete=False) as f:
            f.write("dGVzdCBpbWFnZQ==")  # "test image" 的 Base64
            temp_file = f.name

        result = runner.invoke(
            cli,
            [
                "extract",
                "--type",
                "信用证",
                "--images",
                temp_file,
                "--vl-api-key",
                "__YOUR_API_KEY__",
                "--vl-url",
                "__YOUR_BASE_URL__",
                "--vl-model",
                "test_model",
            ],
        )

        # 清理临时文件
        os.unlink(temp_file)

        assert result.exit_code == 0

    @staticmethod
    def test_version_option():
        """测试版本选项"""
        runner = CliRunner()
        result = runner.invoke(cli, ["--version"])

        assert result.exit_code == 0
        assert "0.1.0" in result.output
