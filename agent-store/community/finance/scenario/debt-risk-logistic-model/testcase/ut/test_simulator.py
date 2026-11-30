"""债务违约模拟数据生成器单元测试"""

import os

import pandas as pd
from risk_engine.simulator import (
    DebtSimulationResult,
    DebtSimulatorConfig,
    generate_custom_debt_data,
    generate_debt_data,
    save_to_csv,
)


class TestDebtSimulator:
    """债务违约模拟数据生成测试"""

    @staticmethod
    def test_default_generation():
        """测试默认参数生成"""
        result = generate_debt_data()
        assert isinstance(result, DebtSimulationResult)
        assert len(result.data) == 5000
        assert result.target_name == "is_default"
        assert result.data["is_default"].nunique() >= 2

    @staticmethod
    def test_risk_ratio():
        """测试违约比例控制"""
        result = generate_debt_data()
        actual_ratio = result.risk_ratio_actual
        # 允许一定偏差
        assert 0.05 <= actual_ratio <= 0.25

    @staticmethod
    def test_custom_config():
        """测试自定义配置"""
        cfg = DebtSimulatorConfig(n_samples=1000, risk_ratio=0.2, seed=123)
        result = generate_debt_data(config=cfg)
        assert len(result.data) == 1000
        assert 0.10 <= result.risk_ratio_actual <= 0.30

    @staticmethod
    def test_custom_generation():
        """测试便捷接口"""
        result = generate_custom_debt_data(n_samples=500, risk_ratio=0.1, seed=99)
        assert len(result.data) == 500

    @staticmethod
    def test_feature_count():
        """测试特征数量（债务风险共11个特征）"""
        result = generate_debt_data()
        assert len(result.feature_names) == 11

    @staticmethod
    def test_debt_id_unique():
        """测试债务工具 ID 唯一性"""
        result = generate_debt_data()
        assert result.data["debt_id"].nunique() == len(result.data)

    @staticmethod
    def test_summary():
        """测试汇总统计"""
        result = generate_debt_data()
        summary = result.summary()
        assert "total_samples" in summary
        assert "n_features" in summary
        assert "risk_count" in summary
        assert "normal_count" in summary

    @staticmethod
    def test_reproducibility():
        """测试可复现性"""
        r1 = generate_debt_data(config=DebtSimulatorConfig(seed=42))
        r2 = generate_debt_data(config=DebtSimulatorConfig(seed=42))
        assert r1.risk_count == r2.risk_count
        pd.testing.assert_series_equal(
            r1.data["is_default"],
            r2.data["is_default"],
            check_names=False,
        )

    @staticmethod
    def test_feature_ranges():
        """测试特征值范围合理性"""
        result = generate_debt_data()
        data = result.data
        # 债务金额应为正数
        assert data["debt_amount"].min() >= 0
        # LGD 违约损失率应在 0-1 范围
        assert data["lgd"].min() >= 0
        assert data["lgd"].max() <= 1.0
        # EAD 违约敞口比率应在 0-1 范围
        assert data["ead"].min() >= 0
        assert data["ead"].max() <= 1.0
        # 期限应大于 0
        assert data["maturity"].min() >= 0
        # 担保覆盖率应在 0-1 范围
        assert data["collateral_coverage"].min() >= 0
        assert data["collateral_coverage"].max() <= 1.0
        # 优先级应为分类变量 (0, 1, 2)
        assert set(data["seniority_level"].dropna().unique()).issubset({0, 1, 2})
        # 行业风险应在 0-1 范围
        assert data["industry_risk"].min() >= 0
        assert data["industry_risk"].max() <= 1.0
        # 发行人评级应在 1-20 范围
        assert data["issuer_rating"].min() >= 1
        assert data["issuer_rating"].max() <= 20
        # 合约条款强度应在 0-1 范围
        assert data["covenant_strength"].min() >= 0
        assert data["covenant_strength"].max() <= 1.0
        # 利息覆盖率和偿债覆盖率应为正数
        assert data["interest_coverage"].min() >= 0
        assert data["debt_service_coverage"].min() >= 0

    @staticmethod
    def test_no_all_missing():
        """测试特征不全为缺失"""
        result = generate_debt_data()
        for col in result.feature_names:
            assert result.data[col].notna().sum() > 0

    @staticmethod
    def test_save_to_csv(tmp_path):
        """测试 CSV 导出"""
        result = generate_debt_data(config=DebtSimulatorConfig(n_samples=100))
        filepath = str(tmp_path / "test_debt_data.csv")
        save_to_csv(result, filepath)
        assert os.path.exists(filepath)
        loaded = pd.read_csv(filepath)
        assert len(loaded) == 100
