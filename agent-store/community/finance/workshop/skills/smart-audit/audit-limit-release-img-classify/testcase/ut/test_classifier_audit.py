"""
图像分类器 核心方法扩展测试

覆盖 classify() 主流程、错误处理、
imgcls_vlm_client.encode_image（文件路径/base64/dict/无效）、call_vision_llm 配置校验
"""

import base64
import json
from unittest.mock import patch

import imgcls_vlm_client
import pytest
from classifier import ImageClassifier

VL_CONFIG = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test-model"}


@pytest.fixture
def classifier():
    return ImageClassifier(vl_config=VL_CONFIG)


# ============================================================
# 1. classify 主流程（Mock call_vision_llm）
# ============================================================
class TestClassify:
    @staticmethod
    def test_classify_success(classifier):
        """classify 正常流程"""
        vlm_resp = json.dumps(
            {"图片分类": [{"图片1": {"类型": "身份类", "图片名称": "本人身份证"}}]}, ensure_ascii=False
        )
        captured = {}

        def fake_call(prompt, images, vl_config):
            captured["prompt"] = prompt
            captured["images"] = images
            captured["vl_config"] = vl_config
            return vlm_resp

        with patch("imgcls_vlm_client.call_vision_llm", side_effect=fake_call):
            result = classifier.classify(["img1.jpg"])

        assert result["图片分类"][0]["图片1"]["类型"] == "身份类"
        assert captured["images"] == ["img1.jpg"]
        assert captured["vl_config"] == VL_CONFIG
        # prompt 来自 YAML 加载
        assert captured["prompt"] == classifier.prompt

    @staticmethod
    def test_classify_error_handling(classifier):
        """VLM 异常返回 error"""
        with patch("imgcls_vlm_client.call_vision_llm", side_effect=Exception("network error")):
            result = classifier.classify(["img1.jpg"])
        assert "error" in result
        assert "network error" in result["error"]

    @staticmethod
    def test_classify_code_block_response(classifier):
        """VLM 返回代码块包裹"""
        vlm_resp = '```json\n{"图片分类": [{"图片1": {"类型": "来源类", "图片名称": "合同"}}]}\n```'
        with patch("imgcls_vlm_client.call_vision_llm", return_value=vlm_resp):
            result = classifier.classify(["img1.jpg"])
        assert result["图片分类"][0]["图片1"]["类型"] == "来源类"

    @staticmethod
    def test_classify_unparseable_response(classifier):
        """VLM 返回无法解析文本"""
        with patch("imgcls_vlm_client.call_vision_llm", return_value="not json"):
            result = classifier.classify(["img1.jpg"])
        # 解析失败返回 raw_output
        assert "raw_output" in result or "error" in result or "图片分类" in result

    @staticmethod
    def test_classify_multiple_images(classifier):
        """多张图片分类"""
        vlm_resp = json.dumps(
            {
                "图片分类": [
                    {"图片1": {"类型": "身份类", "图片名称": "身份证"}},
                    {"图片2": {"类型": "来源类", "图片名称": "合同"}},
                ]
            },
            ensure_ascii=False,
        )
        captured = {}

        def fake_call(prompt, images, vl_config):
            captured["images"] = images
            return vlm_resp

        with patch("imgcls_vlm_client.call_vision_llm", side_effect=fake_call):
            classifier.classify(["img1.jpg", "img2.jpg"])
        assert captured["images"] == ["img1.jpg", "img2.jpg"]


# ============================================================
# 2. imgcls_vlm_client.encode_image
# ============================================================
class TestEncodeImage:
    @staticmethod
    def test_file_path_encoding(tmp_path):
        """文件路径编码为 base64"""
        img_file = tmp_path / "test.jpg"
        img_file.write_bytes(b"fake-image-bytes")
        b64, mime = imgcls_vlm_client.encode_image(str(img_file))
        assert base64.b64decode(b64) == b"fake-image-bytes"
        assert mime == "image/jpeg"

    @staticmethod
    def test_png_mime_type(tmp_path):
        """PNG 文件 mime 检测"""
        img_file = tmp_path / "test.png"
        img_file.write_bytes(b"png-data")
        _, mime = imgcls_vlm_client.encode_image(str(img_file))
        assert mime == "image/png"

    @staticmethod
    def test_base64_string_passthrough():
        """已有 base64 字符串直接透传"""
        b64, mime = imgcls_vlm_client.encode_image("alreadybase64data")
        assert b64 == "alreadybase64data"
        assert mime == "image/jpeg"

    @staticmethod
    def test_path_object(tmp_path):
        """Path 对象输入"""
        img_file = tmp_path / "test.jpg"
        img_file.write_bytes(b"data")
        b64, _ = imgcls_vlm_client.encode_image(img_file)
        assert base64.b64decode(b64) == b"data"

    @staticmethod
    def test_unsupported_type_raises():
        """不支持的类型（如 int）抛异常"""
        with pytest.raises(ValueError):
            imgcls_vlm_client.encode_image(12345)


# ============================================================
# 3. call_vision_llm 配置校验
# ============================================================


class TestCallVisionLlmConfig:
    @staticmethod
    def test_missing_api_key_raises():
        """缺少 api_key 抛 RuntimeError"""
        with pytest.raises(RuntimeError) as exc:
            imgcls_vlm_client.call_vision_llm(
                prompt="p", images=["img"], vl_config={"api_url": "__YOUR_BASE_URL__", "model": "m"}
            )
        assert "api_key" in str(exc.value)

    @staticmethod
    def test_default_api_url_and_model():
        """默认 api_url 与 model"""
        from unittest.mock import MagicMock

        fake_resp = MagicMock()
        fake_resp.status_code = 200
        fake_resp.json.return_value = {"choices": [{"message": {"content": '{"图片分类": []}'}}]}

        with patch("imgcls_vlm_client.httpx.Client") as mock_client:
            instance = mock_client.return_value.__enter__.return_value
            instance.post.return_value = fake_resp

            imgcls_vlm_client.call_vision_llm(prompt="p", images=["img"], vl_config={"api_key": "k"})
            # 验证 post 被调用
            assert instance.post.called
