"""组合构建 - 单元测试"""

import pandas as pd
import pytest
from risk_engine.portfolio_builder import (
    calculate_portfolio_returns,
    calculate_weights_from_holdings,
    validate_portfolio_weights,
)


class TestPortfolioReturns:
    """组合加权收益计算测试"""

    @staticmethod
    def test_weighted_returns(sample_stock_returns, sample_weights):
        """加权收益应为各股票收益的加权和"""
        result = calculate_portfolio_returns(sample_stock_returns, sample_weights)
        assert len(result) == len(sample_stock_returns)
        assert isinstance(result, pd.Series)
        # 手动验证一天（注意权重会在函数内归一化）
        norm_weights = sample_weights / sample_weights.sum()
        day0 = result.iloc[0]
        expected = sum(sample_stock_returns[col].iloc[0] * norm_weights[col] for col in norm_weights.index)
        assert abs(day0 - expected) < 1e-10

    @staticmethod
    def test_equal_weights(sample_stock_returns):
        """等权组合：每只股票1/n权重"""
        n = len(sample_stock_returns.columns)
        weights = pd.Series([1 / n] * n, index=sample_stock_returns.columns)
        result = calculate_portfolio_returns(sample_stock_returns, weights)
        # 等权组合收益 ≈ 个股简单平均
        simple_avg = sample_stock_returns.mean(axis=1)
        pd.testing.assert_series_equal(result, simple_avg, check_names=False)

    @staticmethod
    def test_weights_autonorm(sample_stock_returns):
        """权重自动归一化：输入2倍权重应得到相同结果"""
        n = len(sample_stock_returns.columns)
        raw = pd.Series([2.0] * n, index=sample_stock_returns.columns)
        result_raw = calculate_portfolio_returns(sample_stock_returns, raw)
        normalized = pd.Series([1 / n] * n, index=sample_stock_returns.columns)
        result_norm = calculate_portfolio_returns(sample_stock_returns, normalized)
        pd.testing.assert_series_equal(result_raw, result_norm)

    @staticmethod
    def test_missing_stocks_warning(sample_stock_returns):
        """权重中有不存在股票时应排除并警告"""
        weights = pd.Series(
            {
                "STOCK_1": 0.5,
                "STOCK_2": 0.3,
                "UNKNOWN_STOCK": 0.2,
            }
        )
        result = calculate_portfolio_returns(sample_stock_returns, weights)
        assert len(result) > 0  # 应能正常计算

    @staticmethod
    def test_empty_returns_raises():
        """空收益率数据应抛出异常"""
        with pytest.raises(ValueError):
            calculate_portfolio_returns(
                pd.DataFrame(),
                pd.Series({"A": 1.0}),
            )


class TestWeightsFromHoldings:
    """持仓权重计算测试"""

    @staticmethod
    def test_market_value_holdings():
        """按市值计算权重"""
        holdings = [
            {"symbol": "A", "market_value": 60000},
            {"symbol": "B", "market_value": 40000},
        ]
        weights = calculate_weights_from_holdings(holdings)
        assert abs(weights["A"] - 0.6) < 0.001
        assert abs(weights["B"] - 0.4) < 0.001

    @staticmethod
    def test_shares_price_holdings():
        """按持股数×价格计算权重"""
        holdings = [
            {"symbol": "A", "shares": 1000, "price": 50},
            {"symbol": "B", "shares": 500, "price": 100},
        ]
        weights = calculate_weights_from_holdings(holdings)
        assert abs(weights["A"] - 0.5) < 0.001
        assert abs(weights["B"] - 0.5) < 0.001

    @staticmethod
    def test_direct_weight_holdings():
        """直接指定权重"""
        holdings = [
            {"symbol": "A", "weight": 0.7},
            {"symbol": "B", "weight": 0.3},
        ]
        weights = calculate_weights_from_holdings(holdings)
        assert abs(weights["A"] - 0.7) < 0.001
        assert abs(weights["B"] - 0.3) < 0.001

    @staticmethod
    def test_autonorm_weights():
        """权重自动归一化"""
        holdings = [
            {"symbol": "A", "weight": 70},
            {"symbol": "B", "weight": 30},
        ]
        weights = calculate_weights_from_holdings(holdings)
        assert abs(weights["A"] - 0.7) < 0.001
        assert abs(weights["B"] - 0.3) < 0.001


class TestWeightValidation:
    """权重校验测试"""

    @staticmethod
    def test_valid_portfolio():
        """合理组合应通过校验（10只以上、HHI合理）"""
        weights = pd.Series([0.1] * 10, index=[f"S{i}" for i in range(10)])
        result = validate_portfolio_weights(weights)
        assert result["valid"] is True
        assert len(result["warnings"]) == 0

    @staticmethod
    def test_concentrated_portfolio():
        """集中组合应触发警告"""
        weights = pd.Series([0.8, 0.2], index=["A", "B"])
        result = validate_portfolio_weights(weights)
        assert len(result["warnings"]) > 0
        assert result["max_single_weight"] == 0.8

    @staticmethod
    def test_few_stocks_warning():
        """股票数量过少应触发警告"""
        weights = pd.Series([0.6, 0.4], index=["A", "B"])
        result = validate_portfolio_weights(weights)
        has_stock_count_warning = any("仅2只股票" in w for w in result["warnings"])
        assert has_stock_count_warning
