"""合规性审核 Skill 测试"""

import logging
import sys

logger = logging.getLogger(__name__)
from pathlib import Path

skills_root = Path(__file__).parent.parent.parent.parent
sys.path.append(str(skills_root))
sys.path.append(str(Path(__file__).parent.parent / "scripts"))


def test_auditor_initialization():
    from compliance_auditor import ComplianceAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = ComplianceAuditor(vl_config)
    assert "{{image_list}}" in auditor.prompt


def test_format_classification_results():
    from compliance_auditor import ComplianceAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = ComplianceAuditor(vl_config)

    image_list = [{"image1.jpg": {"type": "身份类", "subtype": "本人身份证"}}]
    result = auditor.format_classification_results(image_list)
    assert "image1.jpg" in result


def test_parse_result():
    from compliance_auditor import ComplianceAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = ComplianceAuditor(vl_config)

    result = auditor.parse_result('{"合规性审核结果": "通过"}')
    assert "合规性审核结果" in result


if __name__ == "__main__":
    logger.info("运行合规性审核 Skill 测试...\n")
    try:
        test_auditor_initialization()
        test_format_classification_results()
        test_parse_result()
        logger.info("\n[PASS] 所有测试通过")
    except Exception as e:
        logger.info(f"\n[FAIL] 测试失败: {e}")
        import traceback

        traceback.print_exc()
        sys.exit(1)
