# test_classifier.py
import base64
import os
from unittest.mock import Mock, patch

import pytest


class TestVoucherClassifierInit:
    @staticmethod
    def test_init_stores_api_params():
        """测试初始化存储API参数"""
        from classifier import VoucherClassifier

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )
        assert clf.api_key == "test-key"
        assert clf.api_url == "__YOUR_BASE_URL__"
        assert clf.model == "test-model"

    @staticmethod
    def test_load_prompt_from_yaml():
        """测试从classification.yaml加载prompt"""
        from classifier import VoucherClassifier

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )
        assert "请分析这张凭证图片" in clf.prompt
        assert "电汇凭证" in clf.prompt


class TestVoucherClassifierEncode:
    @staticmethod
    def test_encode_image_returns_base64(tmp_path):
        """测试图片编码返回base64字符串"""
        from classifier import VoucherClassifier

        # 创建测试图片文件
        test_image = tmp_path / "test.jpg"
        test_image.write_bytes(b"fake-image-content")

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )
        result = clf.encode_image(str(test_image))
        # 验证是base64编码
        decoded = base64.b64decode(result)
        assert decoded == b"fake-image-content"


class TestVoucherClassifierParse:
    @staticmethod
    def test_parse_response_extracts_json():
        """测试解析API响应提取JSON"""
        from classifier import VoucherClassifier

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )

        # 模拟API响应
        mock_response = {
            "choices": [
                {"message": {"content": '{"voucher_type": "电汇凭证", "confidence": 0.95, "is_in_list": true}'}}
            ]
        }

        result = clf.parse_response(mock_response)
        assert result["voucher_type"] == "电汇凭证"
        assert result["confidence"] == 0.95
        assert result["is_in_list"] is True

    @staticmethod
    def test_parse_response_returns_real_type_name():
        """测试返回真实类型名称（不再使用"新类型-xxx"格式）"""
        from classifier import VoucherClassifier

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )

        mock_response = {
            "choices": [
                {"message": {"content": '{"voucher_type": "超市小票", "confidence": 0.80, "is_in_list": false}'}}
            ]
        }

        result = clf.parse_response(mock_response)
        assert result["voucher_type"] == "超市小票"
        assert result["is_in_list"] is False

    @staticmethod
    def test_parse_response_is_in_list_true():
        """测试 is_in_list=true（类型在预定义列表中）"""
        from classifier import VoucherClassifier

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )

        mock_response = {
            "choices": [
                {"message": {"content": '{"voucher_type": "增值税专用发票", "confidence": 0.95, "is_in_list": true}'}}
            ]
        }

        result = clf.parse_response(mock_response)
        assert result["voucher_type"] == "增值税专用发票"
        assert result["is_in_list"] is True


class TestVoucherClassifierClassify:
    @patch("classifier.httpx.Client")
    def test_classify_image_returns_result(self, mock_client, tmp_path):
        """测试完整分类流程"""
        from classifier import VoucherClassifier

        # 创建测试图片
        test_image = tmp_path / "test.jpg"
        test_image.write_bytes(b"fake-image-content")

        # Mock API响应
        mock_response = Mock()
        mock_response.json.return_value = {
            "choices": [{"message": {"content": '{"voucher_type": "收据", "confidence": 0.90, "is_in_list": true}'}}]
        }
        mock_client.return_value.__enter__.return_value.post.return_value = mock_response

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), api_url="__YOUR_BASE_URL__", model="test-model"
        )

        result = clf.classify([str(test_image)])
        assert result["voucher_type"] == "收据"
        assert result["confidence"] == 0.90
        assert result["is_in_list"] is True


class TestVoucherClassifierRealAPI:
    @pytest.mark.skipif(not os.path.exists("test_voucher.png"), reason="需要测试图片")
    @staticmethod
    def test_classify_real_image():
        """测试真实API调用"""
        from classifier import VoucherClassifier

        clf = VoucherClassifier(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"),
            api_url="__YOUR_BASE_URL__",
            model="__YOUR_MODEL_NAME__",
        )

        result = clf.classify(["test_voucher.png"])
        assert "voucher_type" in result
        assert "confidence" in result
        assert "is_in_list" in result
        assert result["confidence"] >= 0
        assert result["confidence"] <= 1
        assert isinstance(result["is_in_list"], bool)
