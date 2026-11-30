"""风险与控制自评估（RCSA）测试"""

import pandas as pd
from oprisk_engine import RcsaConfig, run_rcsa


class TestRcsa:
    """RCSA 测试"""

    @staticmethod
    def sample_rcsa():
        return pd.DataFrame(
            [
                {
                    "unit_id": "U1",
                    "biz_line": "零售银行",
                    "risk_category": "内部欺诈",
                    "inherent_risk": 5,
                    "control_effectiveness": 5,
                },
                {
                    "unit_id": "U1",
                    "biz_line": "零售银行",
                    "risk_category": "外部欺诈",
                    "inherent_risk": 3,
                    "control_effectiveness": 2,
                },
                {
                    "unit_id": "U2",
                    "biz_line": "公司金融",
                    "risk_category": "内部欺诈",
                    "inherent_risk": 5,
                    "control_effectiveness": 1,
                },
            ]
        )

    @staticmethod
    def test_residual_level_range():
        result = run_rcsa(TestRcsa.sample_rcsa())
        assert set(result.assessments["residual_level"].unique()).issubset({1, 2, 3, 4, 5})

    @staticmethod
    def test_strong_control_reduces_risk():
        """固有5级 + 最强控制（保留0.30）→ 残余 = ceil(5×0.30)=2"""
        result = run_rcsa(TestRcsa.sample_rcsa())
        row = result.assessments[
            (result.assessments["unit_id"] == "U1") & (result.assessments["risk_category"] == "内部欺诈")
        ].iloc[0]
        assert row["residual_level"] == 2

    @staticmethod
    def test_weak_control_keeps_risk():
        """固有5级 + 最弱控制（保留0.90）→ 残余 = ceil(5×0.90)=5"""
        result = run_rcsa(TestRcsa.sample_rcsa())
        row = result.assessments[result.assessments["unit_id"] == "U2"].iloc[0]
        assert row["residual_level"] == 5

    @staticmethod
    def test_risk_matrix_shape():
        result = run_rcsa(TestRcsa.sample_rcsa())
        assert result.risk_matrix.shape == (5, 5)

    @staticmethod
    def test_high_risk_units(sim_data):
        result = run_rcsa(sim_data.rcsa_records, config=RcsaConfig(high_risk_threshold=4))
        high_units = set(result.high_risk_units["unit_id"].unique())
        # 高风险单元的残余风险等级应 ≥ 阈值
        assert (result.high_risk_units["residual_level"] >= 4).all()
        assert high_units.issubset(set(sim_data.rcsa_records["unit_id"].unique()))
