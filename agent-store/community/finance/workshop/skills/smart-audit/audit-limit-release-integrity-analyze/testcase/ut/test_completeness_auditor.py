"""完整性审核 Skill 测试"""

import logging
import sys

logger = logging.getLogger(__name__)
from pathlib import Path

skills_root = Path(__file__).parent.parent.parent.parent
sys.path.append(str(skills_root))
sys.path.append(str(Path(__file__).parent.parent / "scripts"))


def test_auditor_initialization():
    from completeness_auditor import CompletenessAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = CompletenessAuditor(vl_config)
    assert "{{风险分类}}" in auditor.prompt
    assert "{{图片列表}}" in auditor.prompt


def test_format_transaction_info():
    from completeness_auditor import CompletenessAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = CompletenessAuditor(vl_config)

    result = auditor.format_transaction_info({"交易金额": "50000", "交易时间": "2026-01-01"})
    assert "50000" in result


def test_parse_result():
    from completeness_auditor import CompletenessAuditor

    vl_config = {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "test"}
    auditor = CompletenessAuditor(vl_config)

    result = auditor.parse_result('{"完整性审核结果": "通过"}')
    assert "完整性审核结果" in result


if __name__ == "__main__":
    logger.info("运行完整性审核 Skill 测试...\n")
    try:
        test_auditor_initialization()
        test_format_transaction_info()
        test_parse_result()
        logger.info("\n[PASS] 所有测试通过")
    except Exception as e:
        logger.info(f"\n[FAIL] 测试失败: {e}")
        import traceback

        traceback.print_exc()
        sys.exit(1)
