"""image-dimension-element-analyzer 基础测试"""


class TestAnalyzerModule:
    """测试 analyzer 模块导入和基本功能"""

    @staticmethod
    def test_analyzer_imports():
        """测试模块可正常导入"""
        from analyzer import AnalysisResult, VLModelConfig, analyze_image

        assert callable(analyze_image)
        assert VLModelConfig is not None
        assert AnalysisResult is not None

    @staticmethod
    def test_vl_model_config():
        """测试 VL 模型配置创建"""
        from analyzer import VLModelConfig

        config = VLModelConfig(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), model="test-model", base_url="__YOUR_BASE_URL__"
        )
        assert config.api_key == "test-key"
        assert config.model == "test-model"
        assert config.base_url == "__YOUR_BASE_URL__"

    @staticmethod
    def test_analysis_result():
        """测试 AnalysisResult 可实例化"""
        from analyzer import AnalysisResult

        result = AnalysisResult(sample_id="test")
        assert result.sample_id == "test"

    @staticmethod
    def test_parse_json_response():
        """测试 JSON 解析函数"""
        from analyzer import parse_json_response

        data = parse_json_response('{"key": "value"}')
        assert data == {"key": "value"}
