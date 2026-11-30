"""
图像分类 Skill 测试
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


def test_classifier_initialization():
    """测试分类器初始化"""
    from classifier import ImageClassifier

    vl_config = {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__",
    }

    classifier = ImageClassifier(vl_config)
    assert classifier.prompt is not None
    assert len(classifier.prompt) > 0
    assert "身份类" in classifier.prompt or "来源类" in classifier.prompt


def test_prompt_content():
    """测试提示词内容完整性"""
    from classifier import ImageClassifier

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    classifier = ImageClassifier(vl_config)

    # 验证提示词包含4大分类
    prompt = classifier.prompt
    assert "身份类" in prompt
    assert "来源类" in prompt
    assert "关系证明" in prompt
    assert "审查表" in prompt


def test_parse_result():
    """测试 JSON 解析"""
    from classifier import ImageClassifier

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    classifier = ImageClassifier(vl_config)

    # 测试标准 JSON
    result1 = classifier.parse_result('{"图片分类": []}')
    assert "图片分类" in result1

    # 测试带 ```json 包裹
    result2 = classifier.parse_result('```json\n{"图片分类": []}\n```')
    assert "图片分类" in result2

    # 测试解析失败
    result3 = classifier.parse_result("invalid text")
    assert "raw_output" in result3


if __name__ == "__main__":
    logger.info("运行图像分类 Skill 测试...\n")

    try:
        test_classifier_initialization()
        test_prompt_content()
        test_parse_result()
        logger.info("\n[PASS] 所有测试通过")
    except Exception as e:
        logger.info(f"\n[FAIL] 测试失败: {e}")
        import traceback

        traceback.print_exc()
        sys.exit(1)
