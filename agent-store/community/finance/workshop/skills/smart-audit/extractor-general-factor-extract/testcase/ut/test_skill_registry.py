"""测试 Skill 注册器"""

import os
import tempfile
from pathlib import Path

from credential_extractor.models import SkillConfig, VLConfig
from credential_extractor.skill_registry import SkillRegistry


class TestSkillRegistry:
    """SkillRegistry 类测试"""

    @staticmethod
    def test_init_default_skills_dir():
        """测试默认 Skill 目录初始化"""
        registry = SkillRegistry()
        assert registry.skills_dir is not None

    @staticmethod
    def test_init_custom_skills_dir():
        """测试自定义 Skill 目录"""
        registry = SkillRegistry("/custom/path")
        assert registry.skills_dir == Path("/custom/path")

    @staticmethod
    def test_scan_empty_directory():
        """测试扫描空目录"""
        with tempfile.TemporaryDirectory() as tmpdir:
            registry = SkillRegistry(tmpdir)
            skills = registry.scan_skills_directory()

            assert skills == {}

    @staticmethod
    def test_scan_directory_without_config():
        """测试扫描没有配置的 Skill 目录"""
        with tempfile.TemporaryDirectory() as tmpdir:
            # 创建一个没有 SKILL.yaml 的目录
            skill_dir = Path(tmpdir) / "test-skill"
            skill_dir.mkdir()

            registry = SkillRegistry(tmpdir)
            skills = registry.scan_skills_directory()

            assert skills == {}

    @staticmethod
    def test_find_skill_not_found():
        """测试查找不存在的 Skill"""
        registry = SkillRegistry()
        registry.scan_skills_directory()

        result = registry.find_skill("不存在的类型")
        assert result is None

    @staticmethod
    def test_list_registered_skills():
        """测试列出已注册 Skill"""
        registry = SkillRegistry()
        registry.scan_skills_directory()

        skills = registry.list_registered_skills()
        assert isinstance(skills, list)

    @staticmethod
    def test_execute_skill_no_function():
        """测试执行没有函数的 Skill"""
        registry = SkillRegistry()

        # 手动注册一个没有函数的 Skill
        registry.registered_skills["测试类型"] = SkillConfig(name="测试", credential_type="测试类型")

        vl_config = VLConfig(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"),
            api_url="__YOUR_BASE_URL__",
            model="test",
        )
        result = registry.execute_skill("测试类型", ["img"], vl_config)

        assert result.success is False
        assert result.error_code == 1004  # SKILL_CALL_FAILED


class TestSkillRegistryWithRealSkill:
    """测试 Skill 注册器与真实 Skill"""

    @staticmethod
    def test_scan_and_find_credit_letter_skill():
        """测试扫描并找到信用证 Skill"""
        registry = SkillRegistry()
        registry.scan_skills_directory()

        # 应该找到信用证 Skill
        skill = registry.find_skill("信用证")

        if skill:  # 如果 Skill 目录存在
            assert skill.name == "信用证专用提取器"
            assert skill.credential_type == "信用证"
