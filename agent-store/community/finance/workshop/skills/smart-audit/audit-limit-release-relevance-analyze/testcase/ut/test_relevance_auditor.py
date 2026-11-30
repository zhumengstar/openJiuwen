"""相关性审核 Skill 测试"""

import logging
import sys

logger = logging.getLogger(__name__)
from pathlib import Path

skills_root = Path(__file__).parent.parent.parent.parent
sys.path.append(str(skills_root))
sys.path.append(str(Path(__file__).parent.parent / "scripts"))


def test_auditor_initialization():
    from relevance_auditor import RelevanceAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = RelevanceAuditor(vl_config)
    assert "{{姓名}}" in auditor.prompt
    assert "{{image_list}}" in auditor.prompt


def test_prompt_content():
    from relevance_auditor import RelevanceAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = RelevanceAuditor(vl_config)

    prompt = auditor.prompt
    assert "{{" in prompt and "}}" in prompt
    assert "image_list" in prompt
    assert "相关性" in prompt
    assert "强相关" in prompt or "弱相关" in prompt


def test_parse_result():
    from relevance_auditor import RelevanceAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = RelevanceAuditor(vl_config)

    result = auditor.parse_result('{"相关性结论": "强相关"}')
    assert "相关性结论" in result


if __name__ == "__main__":
    logger.info("运行相关性审核 Skill 测试...\n")
    try:
        test_auditor_initialization()
        test_prompt_content()
        test_parse_result()
        logger.info("\n[PASS] 所有测试通过")
    except Exception as e:
        logger.info(f"\n[FAIL] 测试失败: {e}")
        import traceback

        traceback.print_exc()
        sys.exit(1)
