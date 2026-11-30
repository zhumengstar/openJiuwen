"""CAPM 核心计算 - 单元测试"""

import numpy as np
import pytest
from risk_engine.capm_calculator import (
    _compute_dw_statistic,
    interpret_alpha,
    interpret_beta,
    run_capm_regression,
)


class TestCAPMRegression:
    """CAPM回归测试"""

    @staticmethod
    def test_basic_regression_ols(sample_portfolio_returns, sample_benchmark_returns):
        """基础OLS回归：应能正确估计Alpha和Beta"""
        result = run_capm_regression(
            sample_portfolio_returns,
            sample_benchmark_returns,
            use_robust=False,
        )
        assert result.beta is not None
        assert abs(result.beta - 1.1) < 0.3  # 允许一定误差
        assert result.r_squared is not None
        assert 0 < result.r_squared < 1
        assert result.n_observations > 100

    @staticmethod
    def test_robust_regression_hac(sample_portfolio_returns, sample_benchmark_returns):
        """Newey-West HAC回归：应能正确运行且不崩溃"""
        result = run_capm_regression(
            sample_portfolio_returns,
            sample_benchmark_returns,
            use_robust=True,
        )
        assert result.beta is not None
        assert result.regression_method.startswith("HAC")
        assert result.alpha_t_stat is not None
        assert result.beta_t_stat is not None

    @staticmethod
    def test_dw_statistic_range(sample_portfolio_returns, sample_benchmark_returns):
        """Durbin-Watson统计量应在合理范围"""
        result = run_capm_regression(
            sample_portfolio_returns,
            sample_benchmark_returns,
            use_robust=False,
        )
        # DW 应在 0-4 之间
        assert 0 <= result.dw_statistic <= 4

    @staticmethod
    def test_alpha_annualization(sample_portfolio_returns, sample_benchmark_returns):
        """Alpha年化：年化值 ≈ 日度值 × 252"""
        result = run_capm_regression(
            sample_portfolio_returns,
            sample_benchmark_returns,
            use_robust=False,
        )
        assert abs(result.alpha / 252 - result.alpha_daily) < 1e-8

    @staticmethod
    def test_perfect_beta_one():
        """完美Beta=1组合：应准确估计"""
        import pandas as pd

        np.random.seed(999)
        n = 252
        dates = pd.date_range(end="2025-01-01", periods=n, freq="B")
        benchmark = pd.Series(np.random.randn(n) * 0.01, index=dates)
        # 组合 = 基准（Beta=1, Alpha=0）
        portfolio = benchmark.copy()

        result = run_capm_regression(portfolio, benchmark, use_robust=False)
        assert abs(result.beta - 1.0) < 0.01  # Beta应非常接近1
        assert abs(result.alpha) < 0.001  # Alpha应接近0

    @staticmethod
    def test_insufficient_data():
        """数据不足时应抛出异常"""
        import pandas as pd

        short_returns = pd.Series([0.01, 0.02], index=pd.date_range("2025-01-01", periods=2))
        with pytest.raises(ValueError):
            run_capm_regression(short_returns, short_returns)


class TestBetaInterpretation:
    """Beta解读测试"""

    @staticmethod
    def test_negative_beta():
        assert interpret_beta(-0.5)["level"] == "反向"

    @staticmethod
    def test_low_beta():
        assert interpret_beta(0.2)["level"] == "极低风险"

    @staticmethod
    def test_market_sync():
        assert interpret_beta(1.0)["level"] == "市场同步"

    @staticmethod
    def test_high_beta():
        assert interpret_beta(1.8)["level"] == "高风险"


class TestAlphaInterpretation:
    """Alpha解读测试"""

    @staticmethod
    def test_excellent_alpha():
        assert interpret_alpha(0.15)["level"] == "优秀"

    @staticmethod
    def test_poor_alpha():
        assert interpret_alpha(-0.05)["level"] == "差"


class TestDWStatistic:
    """DW统计量计算"""

    @staticmethod
    def test_no_autocorrelation():
        """无自相关的残差，DW应接近2"""
        np.random.seed(1)
        resid = np.random.randn(1000)
        dw = _compute_dw_statistic(resid)
        assert 1.8 < dw < 2.2

    @staticmethod
    def test_positive_autocorrelation():
        """正自相关残差，DW应小于2"""
        np.random.seed(1)
        resid = np.random.randn(1000)
        # 引入正自相关
        for i in range(1, len(resid)):
            resid[i] = 0.8 * resid[i - 1] + 0.2 * resid[i]
        dw = _compute_dw_statistic(resid)
        assert dw < 1.5

    @staticmethod
    def test_short_input():
        """短输入处理"""
        assert np.isnan(_compute_dw_statistic(np.array([1.0])))
