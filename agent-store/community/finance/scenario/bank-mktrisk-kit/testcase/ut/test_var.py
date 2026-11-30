"""VaR / sVaR 测试：参数法协方差手算、历史模拟分位数、sVaR 选窗与监管资本公式"""

import numpy as np
import pandas as pd
import pytest
from mktrisk_engine import (
    VarResult,
    compute_var,
    portfolio_pnl,
    portfolio_weights,
    select_stress_window,
    var_historical,
    var_montecarlo,
    var_parametric,
)
from mktrisk_engine.call_inputs import VarMonteCarloInput
from scipy.stats import norm

FX = {"CNY": 1.0, "USD": 7.10}
Z = float(norm.ppf(0.99))  # 99% 标准正态分位数


def make_var_result(pnl, confidence=0.99, var_today=0.0, multiplier=3.0, avg_window=5):
    """构造最小可用的 VarResult（pnl 之外的字段仅作占位）。"""
    empty = pd.Series(dtype=float)
    return VarResult(
        weights=empty,
        pnl=pnl,
        parametric={},
        historical={},
        montecarlo={},
        confidence=confidence,
        holding_days=10,
        var_series=empty,
        var_today=var_today,
        var_avg=var_today,
        stress_window=(0, 0),
        stress_pnl=empty,
        svar_today=0.0,
        svar_avg=0.0,
        capital=0.0,
        multiplier=multiplier,
        avg_window=avg_window,
        param_version="t",
    )


def _var_manual_cov():
    """参数法手算样本：3 日 × 2 因子的确定性收益。"""
    returns = pd.DataFrame(
        [
            [0.01, 0.02],
            [-0.01, -0.01],
            [0.03, 0.00],
        ],
        columns=["A", "B"],
    )
    weights = pd.Series({"A": 1000.0, "B": -2000.0})

    # 手算协方差（ddof=1）：先逐列中心化再求平方/交叉和
    mean = returns.mean()
    centered = returns - mean
    n = len(returns)
    cov = pd.DataFrame(
        [
            [(centered["A"] * centered["A"]).sum() / (n - 1), (centered["A"] * centered["B"]).sum() / (n - 1)],
            [(centered["A"] * centered["B"]).sum() / (n - 1), (centered["B"] * centered["B"]).sum() / (n - 1)],
        ],
        index=["A", "B"],
        columns=["A", "B"],
    )
    return returns, weights, cov


class TestVarParametric:
    """参数法（方差-协方差）"""

    @staticmethod
    def test_manual_covariance_assertion():
        returns, weights, cov = _var_manual_cov()
        # 解析值核验
        assert cov.loc["A", "A"] == pytest.approx(0.0004)
        assert cov.loc["B", "B"] == pytest.approx(0.0002333333, rel=1e-3)
        assert cov.loc["A", "B"] == pytest.approx(0.0001)

        res = var_parametric(returns, weights, confidence=0.99, history_window=3)
        sigma = float(np.sqrt(weights @ cov @ weights))
        expected_1d = Z * sigma
        assert res["var_1d"] == pytest.approx(expected_1d, rel=1e-6)
        assert res["var_10d"] == pytest.approx(expected_1d * np.sqrt(10), rel=1e-6)

    @staticmethod
    def test_sqrt10_scaling_relation(params_small):
        rng = np.random.default_rng(1)
        returns = pd.DataFrame(rng.normal(size=(60, 2)), columns=["A", "B"])
        weights = pd.Series({"A": 100.0, "B": -50.0})
        res = var_parametric(returns, weights, confidence=0.99, history_window=50)
        assert res["var_10d"] == pytest.approx(res["var_1d"] * np.sqrt(10), rel=1e-9)


class TestVarHistorical:
    """历史模拟法分位数"""

    @staticmethod
    def test_manual_quantiles():
        pnl = pd.Series(np.arange(-10, 10, dtype=float))  # -10..9，共 20 点
        res = var_historical(pnl, confidence=0.99, holding_days=10)
        # 1% 分位数线性插值：位置 19×0.01=0.19 → -10+0.19×1 = -9.81
        assert res["var_1d"] == pytest.approx(9.81)
        # 10 日滚动累计：-55,-45,…,45 共 11 个窗口；0.1 位置 → -55+0.1×10
        assert res["var_10d"] == pytest.approx(54.0)

    @staticmethod
    def test_fallback_when_insufficient_window():
        pnl = pd.Series([-1.0, 0.0, 1.0, 2.0, 3.0])
        res = var_historical(pnl, confidence=0.99, holding_days=10)
        assert res["var_1d"] == pytest.approx(0.96)
        assert res["var_10d"] == pytest.approx(0.96 * np.sqrt(10), rel=1e-9)


class TestVarMontecarlo:
    """蒙特卡洛法"""

    @staticmethod
    def test_reproducible_and_sqrt10():
        rng = np.random.default_rng(3)
        returns = pd.DataFrame(rng.normal(size=(100, 2)), columns=["A", "B"])
        weights = pd.Series({"A": 200.0, "B": 100.0})
        kw = dict(confidence=0.99, history_window=80, n_simulations=5000, seed=11)
        first = var_montecarlo(VarMonteCarloInput(returns, weights, **kw))
        second = var_montecarlo(VarMonteCarloInput(returns, weights, **kw))
        assert first == second
        assert first["var_1d"] > 0
        assert first["var_10d"] == pytest.approx(first["var_1d"] * np.sqrt(10), rel=1e-9)


class TestSelectStressWindow:
    """sVaR 压力窗口自动选取"""

    @staticmethod
    def test_picks_worst_rolling_window():
        pnl = pd.Series([1.0, 2.0, 3.0, 4.0, 5.0, -100.0, 6.0, 7.0, 8.0, 9.0, 10.0])
        # 4 日滚动累计最差窗口结束于索引 5（3+4+5-100=-88），对应 [2,5]
        assert select_stress_window(pnl, window=4) == (2, 5)
        start, end = select_stress_window(pnl, window=4)
        assert (end - start + 1) == 4
        assert pnl.iloc[start: end + 1].min() == pytest.approx(-100.0)

    @staticmethod
    def test_short_series_fallback_to_tail():
        pnl = pd.Series([1.0, 2.0, 3.0])
        assert select_stress_window(pnl, window=10) == (0, 2)

    @staticmethod
    def test_single_element_series():
        pnl = pd.Series([-5.0])
        assert select_stress_window(pnl, window=3) == (0, 0)


class TestPortfolioMapping:
    """组合权重与损益映射"""

    @staticmethod
    def test_weights_include_currency_and_delta(params):
        ledger = pd.DataFrame(
            [
                {
                    "position_id": "T1",
                    "risk_category": "汇率",
                    "factor": "FX_USD",
                    "currency": "USD",
                    "market_value": 1000.0,
                    "notional": 1000.0,
                    "direction": 1,
                    "delta": 1.0,
                },
                {
                    "position_id": "T2",
                    "risk_category": "利率",
                    "factor": "RATE_5Y",
                    "currency": "CNY",
                    "market_value": 500.0,
                    "notional": 500.0,
                    "direction": -1,
                    "delta": 1.0,
                },
            ]
        )
        weights = portfolio_weights(ledger, FX)
        assert weights["FX_USD"] == pytest.approx(7100.0)
        assert weights["RATE_5Y"] == pytest.approx(-500.0)

    @staticmethod
    def test_pnl_is_dot_product():
        returns = pd.DataFrame({"A": [0.01, -0.02, 0.03], "B": [0.005, 0.0, -0.01]})
        weights = pd.Series({"A": 100.0, "B": -200.0})
        pnl = portfolio_pnl(returns, weights)
        expected = returns["A"] * 100.0 + returns["B"] * (-200.0)
        np.testing.assert_allclose(pnl.to_numpy(), expected.to_numpy())


class TestComputeVar:
    """compute_var 全流程与内部模型法监管资本公式"""

    @staticmethod
    def _ledger():
        return pd.DataFrame(
            [
                {
                    "position_id": "T1",
                    "risk_category": "汇率",
                    "factor": "FX_USD",
                    "currency": "CNY",
                    "market_value": 2.0e6,
                    "notional": 2.0e6,
                    "direction": 1,
                    "delta": 1.0,
                },
                {
                    "position_id": "T2",
                    "risk_category": "利率",
                    "factor": "RATE_5Y",
                    "currency": "CNY",
                    "market_value": 1.0e6,
                    "notional": 1.0e6,
                    "direction": -1,
                    "delta": 1.0,
                },
            ]
        )

    @staticmethod
    def _returns():
        rng = np.random.default_rng(12345)
        return pd.DataFrame(
            rng.normal(loc=0.0, scale=0.005, size=(80, 2)),
            columns=["FX_USD", "RATE_5Y"],
        )

    @staticmethod
    def test_wiring_and_capital_formula(params_small):
        ledger = TestComputeVar._ledger()
        returns = TestComputeVar._returns()
        res = compute_var(ledger, returns, FX, params_small)
        confidence = params_small.var["confidence"]
        holding = int(params_small.var["holding_days"])
        avg_window = int(params_small.capital["avg_window"])
        multiplier = float(params_small.capital["multiplier"])
        q = 1 - confidence

        # 组合映射与损益
        weights = portfolio_weights(ledger, FX)
        np.testing.assert_allclose(res.weights.to_numpy(), weights.to_numpy())
        np.testing.assert_allclose(res.pnl.to_numpy(), returns.dot(weights).to_numpy(), rtol=1e-9)

        # 监管口径 = 历史模拟 10d
        assert res.var_today == pytest.approx(res.historical["var_10d"])
        # 参数法 10d = 1d × √10
        assert res.parametric["var_10d"] == pytest.approx(res.parametric["var_1d"] * np.sqrt(10), rel=1e-9)
        # 蒙特卡洛 10d = 1d × √10
        assert res.montecarlo["var_10d"] == pytest.approx(res.montecarlo["var_1d"] * np.sqrt(10), rel=1e-9)

        # VaR 均值 = 时序最后 avg_window 个点均值
        expected_avg = float(res.var_series.dropna().iloc[-avg_window:].mean())
        assert res.var_avg == pytest.approx(expected_avg)

        # sVaR 压力窗口与 sVaR 公式
        assert res.stress_window == select_stress_window(res.pnl, 10)
        start, end = res.stress_window
        stress_pnl = res.pnl.iloc[start: end + 1]
        np.testing.assert_allclose(res.stress_pnl.to_numpy(), stress_pnl.to_numpy())
        assert res.svar_today == pytest.approx(-float(stress_pnl.quantile(q)) * np.sqrt(holding))
        expected_svar_avg = float(
            (-(res.pnl.rolling(10).quantile(q)) * np.sqrt(holding)).dropna().iloc[-avg_window:].mean()
        )
        assert res.svar_avg == pytest.approx(expected_svar_avg)

        # 监管资本 = m×max(VaR均值,VaR当日) + m×max(sVaR均值,sVaR当日)
        expected_capital = multiplier * max(res.var_avg, res.var_today) + multiplier * max(res.svar_avg, res.svar_today)
        assert res.capital == pytest.approx(expected_capital)
        assert res.multiplier == pytest.approx(multiplier)
        assert res.param_version == params_small.param_version

    @staticmethod
    def test_positive_finite_results(params_small):
        res = compute_var(TestComputeVar._ledger(), TestComputeVar._returns(), FX, params_small)
        assert np.isfinite(res.var_today) and res.var_today > 0
        assert np.isfinite(res.svar_today) and res.svar_today > 0
        assert np.isfinite(res.capital) and res.capital > 0
        summary = res.summary()
        assert summary["confidence"] == params_small.var["confidence"]
        assert summary["holding_days"] == 10
        assert summary["stress_window"] == list(res.stress_window)
