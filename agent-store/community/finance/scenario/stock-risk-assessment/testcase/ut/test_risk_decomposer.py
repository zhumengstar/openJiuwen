"""风险拆解 - 单元测试"""

import pandas as pd
import pytest
from risk_engine.risk_decomposer import (
    decompose_risk,
    interpret_risk_decomposition,
)


class TestRiskDecomposition:
    """风险拆解测试"""

    @staticmethod
    def test_decomposition_basic(sample_portfolio_returns, sample_benchmark_returns):
        """基础风险拆解：结果应在合理范围"""
        beta = 1.1
        result = decompose_risk(sample_portfolio_returns, sample_benchmark_returns, beta)

        assert result.total_volatility > 0
        assert result.systematic_volatility > 0
        assert result.idiosyncratic_volatility >= 0
        # 比例应在 0-1 之间
        assert 0 < result.systematic_ratio <= 1
        assert 0 <= result.idiosyncratic_ratio < 1
        # 比例之和应接近 1
        assert abs(result.systematic_ratio + result.idiosyncratic_ratio - 1.0) < 0.01

    @staticmethod
    def test_systematic_risk_calculation(sample_portfolio_returns, sample_benchmark_returns):
        """系统性风险计算: σ_sys = |β| × σ_m"""
        beta = 1.0
        result = decompose_risk(sample_portfolio_returns, sample_benchmark_returns, beta)
        # 系统性波动率 ≈ 市场波动率 (β=1时)
        assert abs(result.systematic_volatility - result.market_volatility) < 0.05

    @staticmethod
    def test_high_beta_increases_systematic(sample_portfolio_returns, sample_benchmark_returns):
        """高Beta应增加系统性风险占比"""
        result_low = decompose_risk(sample_portfolio_returns, sample_benchmark_returns, beta=0.5)
        result_high = decompose_risk(sample_portfolio_returns, sample_benchmark_returns, beta=1.5)

        # β=1.5 的系统性风险波动率应为 β=0.5 的约3倍
        ratio = result_high.systematic_volatility / result_low.systematic_volatility
        assert 2.5 < ratio < 3.5

    @staticmethod
    def test_decomposition_ratio_sum(sample_portfolio_returns, sample_benchmark_returns):
        """风险占比总和应为 100%"""
        for beta in [0.5, 0.8, 1.0, 1.2, 1.5]:
            result = decompose_risk(sample_portfolio_returns, sample_benchmark_returns, beta)
            total_ratio = result.systematic_ratio + result.idiosyncratic_ratio
            assert abs(total_ratio - 1.0) < 0.02, f"Beta={beta}时占比总和={total_ratio}"

    @staticmethod
    def test_empty_data_raises():
        """空数据应抛出异常"""
        empty = pd.Series([], dtype=float)
        with pytest.raises(ValueError):
            decompose_risk(empty, empty, beta=1.0)


class TestRiskInterpretation:
    """风险解读测试"""

    @staticmethod
    def test_market_driven():
        """市场驱动解读"""
        from risk_engine.risk_decomposer import RiskDecomposition

        risk = RiskDecomposition(
            total_volatility=0.20,
            systematic_volatility=0.17,
            idiosyncratic_volatility=0.10,
            total_variance=0.04,
            systematic_variance=0.03,
            idiosyncratic_variance=0.01,
            systematic_ratio=0.85,
            idiosyncratic_ratio=0.15,
            market_volatility=0.18,
            beta=0.95,
        )
        interp = interpret_risk_decomposition(risk)
        assert interp["risk_driver"] == "市场驱动"

    @staticmethod
    def test_idio_driven():
        """特质驱动解读"""
        from risk_engine.risk_decomposer import RiskDecomposition

        risk = RiskDecomposition(
            total_volatility=0.30,
            systematic_volatility=0.15,
            idiosyncratic_volatility=0.26,
            total_variance=0.09,
            systematic_variance=0.025,
            idiosyncratic_variance=0.065,
            systematic_ratio=0.25,
            idiosyncratic_ratio=0.75,
            market_volatility=0.18,
            beta=0.8,
        )
        interp = interpret_risk_decomposition(risk)
        assert interp["risk_driver"] == "特质驱动"
