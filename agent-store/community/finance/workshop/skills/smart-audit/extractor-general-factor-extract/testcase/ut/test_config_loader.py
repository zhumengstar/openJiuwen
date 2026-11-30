"""测试配置加载器"""

from pathlib import Path

from credential_extractor.config_loader import ConfigLoader


class TestConfigLoader:
    """ConfigLoader 类测试"""

    @staticmethod
    def test_init_default_prompts_dir():
        """测试默认 Prompt 目录初始化"""
        loader = ConfigLoader()
        assert loader.prompts_dir is not None

    @staticmethod
    def test_init_custom_prompts_dir():
        """测试自定义 Prompt 目录"""
        loader = ConfigLoader("/custom/path")
        assert loader.prompts_dir == Path("/custom/path")

    @staticmethod
    def test_load_prompt_config_not_found():
        """测试加载不存在的配置"""
        loader = ConfigLoader()
        result = loader.load_prompt_config("不存在的类型")

        assert result is None

    @staticmethod
    def test_load_default_config():
        """测试加载默认配置"""
        loader = ConfigLoader()
        config = loader.load_default_config()

        assert config.name == "default"
        assert config.prompt is not None
        assert len(config.prompt) > 0

    @staticmethod
    def test_list_available_types():
        """测试列出可用类型"""
        loader = ConfigLoader()
        types = loader.list_available_types()

        assert isinstance(types, list)

    @staticmethod
    def test_validate_base64_valid():
        """测试有效的 Base64 校验"""
        loader = ConfigLoader()
        import base64

        valid_base64 = base64.b64encode(b"test data").decode()
        assert loader.validate_base64(valid_base64) is True

    @staticmethod
    def test_validate_base64_invalid():
        """测试无效的 Base64 校验"""
        loader = ConfigLoader()

        assert loader.validate_base64("invalid!!!") is False
        assert loader.validate_base64("") is False

    @staticmethod
    def test_config_caching():
        """测试配置缓存"""
        loader = ConfigLoader()

        # 第一次加载
        config1 = loader.load_default_config()

        # 第二次加载（应该使用缓存）
        config2 = loader.load_default_config()

        # 验证缓存生效
        assert "prompt:default" in loader.cache
