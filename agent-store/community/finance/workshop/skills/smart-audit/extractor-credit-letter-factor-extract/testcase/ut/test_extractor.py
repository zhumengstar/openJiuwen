"""credit-letter-extractor 基础测试"""


class TestExtractorModule:
    """测试 extractor 模块导入和基本功能"""

    @staticmethod
    def test_extractor_module_imports():
        """测试模块可正常导入"""
        from extractor import KEYWORD_PROMPT_FILES, extract

        assert callable(extract)
        assert len(KEYWORD_PROMPT_FILES) == 8

    @staticmethod
    def test_llm_client_init():
        """测试 LLM 客户端初始化"""
        from extractor import LLMClient
        client = LLMClient(
            {
                "api_key": "__YOUR_API_KEY__",
                "api_url": "__YOUR_BASE_URL__",
                "model": "test-model",
            }
        )
        assert client.api_key == "__YOUR_API_KEY__"
        assert client.model == "test-model"

    @staticmethod
    def test_extract_requires_images():
        """测试 extract 函数在没有图片时返回错误"""
        from extractor import extract

        result = extract(
            images=[],
            vl_config={
                "api_key": "__YOUR_API_KEY__",
                "api_url": "__YOUR_BASE_URL__",
                "model": "test-model",
            }
        )
        assert result["success"] is False
        assert "images" in result.get("error_message", "").lower() or result.get("error_code") is not None

    @staticmethod
    def test_prompt_files_exist():
        """测试所有关键词 prompt 文件存在"""
        from pathlib import Path

        from extractor import KEYWORD_PROMPT_FILES

        # __file__ = testcase/ut/test_extractor.py -> parent.parent.parent = skill root dir
        prompt_dir = Path(__file__).parent.parent.parent / "assets" / "prompts"
        for filename in KEYWORD_PROMPT_FILES:
            assert (prompt_dir / filename).exists(), f"Missing: {filename}"
