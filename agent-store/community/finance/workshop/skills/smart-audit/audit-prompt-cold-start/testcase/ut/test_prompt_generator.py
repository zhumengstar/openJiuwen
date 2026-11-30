"""
提示词生成 Skill 测试
"""

import logging
import sys

logger = logging.getLogger(__name__)
from pathlib import Path

# 添加 skills 目录到路径，以便导入 skills_mcp_server
skills_root = Path(__file__).parent.parent.parent.parent
sys.path.append(str(skills_root))
# 添加 scripts 到路径
sys.path.append(str(Path(__file__).parent.parent / "scripts"))


def test_generator_initialization():
    """测试生成器初始化"""
    from prompt_generator import PromptGenerator

    llm_config = {
        "api_key": "__YOUR_API_KEY__",
        "base_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__",
    }

    generator = PromptGenerator(llm_config)
    assert generator.generator_prompt is not None
    assert generator.evaluator_prompt is not None
    assert generator.improver_prompt is not None


def test_skill_wrapper():
    """测试 skill_wrapper 导入"""
    import pytest

    pytest.importorskip("skills_mcp_server", reason="skills_mcp_server 框架未安装，跳过 skill_wrapper 测试")
    from skill_wrapper import generate_prompt

    assert callable(generate_prompt)


def test_parse_evaluation():
    """测试评估结果解析"""
    from prompt_generator import PromptGenerator

    # 测试标准JSON
    result1 = PromptGenerator.parse_evaluation('{"total": 8.5, "passed": true}')
    assert result1["total"] == 8.5
    assert result1["passed"] is True

    # 测试带代码块的JSON
    result2 = PromptGenerator.parse_evaluation('```json\n{"total": 7.0, "passed": false}\n```')
    assert result2["total"] == 7.0

    # 测试解析失败
    result3 = PromptGenerator.parse_evaluation("invalid text")
    assert result3["total"] == 0.0
    assert result3["passed"] is False


if __name__ == "__main__":
    logger.info("运行提示词生成 Skill 测试...\n")

    try:
        test_generator_initialization()
        test_skill_wrapper()
        test_parse_evaluation()
        logger.info("\n[PASS] 所有测试通过")
    except Exception as e:
        logger.info(f"\n[FAIL] 测试失败: {e}")
        import traceback

        traceback.print_exc()
        sys.exit(1)
