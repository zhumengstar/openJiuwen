"""关键风险指标（KRI）测试"""

from oprisk_engine import classify_kri, evaluate_kri


class TestKri:
    """KRI 测试"""

    @staticmethod
    def test_classify_higher():
        assert classify_kri(10.0, 5.0, 8.0, "higher") == "超限"
        assert classify_kri(6.0, 5.0, 8.0, "higher") == "预警"
        assert classify_kri(4.0, 5.0, 8.0, "higher") == "正常"

    @staticmethod
    def test_classify_lower():
        # 低向指标：值越低越危险
        assert classify_kri(80.0, 95.0, 90.0, "lower") == "超限"
        assert classify_kri(92.0, 95.0, 90.0, "lower") == "预警"
        assert classify_kri(98.0, 95.0, 90.0, "lower") == "正常"

    @staticmethod
    def test_evaluate_kri_status_counts(sim_data):
        result = evaluate_kri(sim_data.kri_records)
        counts = result.status_counts
        assert counts["正常"] + counts["预警"] + counts["超限"] == len(sim_data.kri_records)
        assert len(result.breached) == counts["预警"] + counts["超限"]

    @staticmethod
    def test_evaluate_kri_breached_consistency(sim_data):
        result = evaluate_kri(sim_data.kri_records)
        assert set(result.breached["status"].unique()).issubset({"预警", "超限"})
