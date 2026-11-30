"""模拟数据生成器单元测试"""

import pandas as pd
from risk_engine.simulator import (
    SimulationResult,
    SimulatorConfig,
    generate_custom_data,
    generate_entity_data,
)


class TestSimulator:
    """模拟数据生成测试"""

    @staticmethod
    def test_default_generation():
        """测试默认参数生成"""
        result = generate_entity_data()
        assert isinstance(result, SimulationResult)
        assert len(result.data) == 5000
        assert result.target_name == "is_risk"
        assert result.data["is_risk"].nunique() >= 2

    @staticmethod
    def test_risk_ratio():
        """测试风险比例控制"""
        result = generate_entity_data()
        actual_ratio = result.risk_ratio_actual
        # 允许一定偏差
        assert 0.10 <= actual_ratio <= 0.25

    @staticmethod
    def test_custom_config():
        """测试自定义配置"""
        cfg = SimulatorConfig(n_samples=1000, risk_ratio=0.2, seed=123)
        result = generate_entity_data(config=cfg)
        assert len(result.data) == 1000
        assert 0.15 <= result.risk_ratio_actual <= 0.30

    @staticmethod
    def test_custom_generation():
        """测试便捷接口"""
        result = generate_custom_data(n_samples=500, risk_ratio=0.1, seed=99)
        assert len(result.data) == 500

    @staticmethod
    def test_feature_count():
        """测试特征数量"""
        result = generate_entity_data()
        assert len(result.feature_names) == 10

    @staticmethod
    def test_entity_id_unique():
        """测试主体 ID 唯一性"""
        result = generate_entity_data()
        assert result.data["entity_id"].nunique() == len(result.data)

    @staticmethod
    def test_summary():
        """测试汇总统计"""
        result = generate_entity_data()
        summary = result.summary()
        assert "total_samples" in summary
        assert "n_features" in summary
        assert "risk_count" in summary
        assert "normal_count" in summary

    @staticmethod
    def test_reproducibility():
        """测试可复现性"""
        r1 = generate_entity_data(config=SimulatorConfig(seed=42))
        r2 = generate_entity_data(config=SimulatorConfig(seed=42))
        assert r1.risk_count == r2.risk_count
        pd.testing.assert_series_equal(
            r1.data["is_risk"],
            r2.data["is_risk"],
            check_names=False,
        )

    @staticmethod
    def test_feature_ranges():
        """测试特征值范围合理性"""
        result = generate_entity_data()
        data = result.data
        # 资产负债率应在合理范围
        assert data["asset_liability_ratio"].min() >= 0
        assert data["equity_pledge_ratio"].min() >= 0
        assert data["equity_pledge_ratio"].max() <= 1.0
        assert data["negative_announcements"].min() >= 0

    @staticmethod
    def test_no_all_missing():
        """测试特征不全为缺失"""
        result = generate_entity_data()
        for col in result.feature_names:
            assert result.data[col].notna().sum() > 0
