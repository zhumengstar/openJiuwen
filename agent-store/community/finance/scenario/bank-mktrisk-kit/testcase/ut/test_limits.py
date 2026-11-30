"""限额监测测试：三态边界判定与 VaR/净敞口限额综合监测"""

import pandas as pd
import pytest
from mktrisk_engine import (
    ExposureResult,
    LimitsResult,
    VarResult,
    monitor_limits,
)
from mktrisk_engine.limits import _status


def make_var_result(pnl_values, var_today, svar_today):
    """构造最小可用的 VarResult 桩。"""
    pnl = pd.Series(pnl_values, dtype=float)
    empty = pd.Series(dtype=float)
    return VarResult(
        weights=empty,
        pnl=pnl,
        parametric={},
        historical={},
        montecarlo={},
        confidence=0.99,
        holding_days=10,
        var_series=empty,
        var_today=var_today,
        var_avg=var_today,
        stress_window=(0, 0),
        stress_pnl=empty,
        svar_today=svar_today,
        svar_avg=svar_today,
        capital=0.0,
        multiplier=3.0,
        avg_window=60,
        param_version="t",
    )


def make_exposure(rate=0.0, fx=0.0, equity=0.0, commodity=0.0):
    """构造指定净敞口的 ExposureResult 桩。"""
    by_category = pd.DataFrame(
        {
            "risk_category": ["利率", "汇率", "股票", "商品"],
            "net_exposure": [rate, fx, equity, commodity],
        }
    )
    by_factor = pd.DataFrame(columns=["factor", "net_exposure"])
    long_short = pd.DataFrame(columns=["side", "gross", "net"])
    return ExposureResult(by_category=by_category, by_factor=by_factor, long_short=long_short, param_version="t")


class TestStatus:
    """三态判定边界：正常 ≤90% / 预警 (90%,100%] / 超限 >100%"""

    @staticmethod
    def test_boundaries():
        assert _status(0.0, 100.0) == "正常"
        assert _status(90.0, 100.0) == "正常"  # 恰在 90% 不算预警
        assert _status(90.01, 100.0) == "预警"
        assert _status(100.0, 100.0) == "预警"  # 恰在 100% 不算超限
        assert _status(100.01, 100.0) == "超限"

    @staticmethod
    def test_warning_ratio_value():
        assert _status(0.9 * 2.0e8, 2.0e8) == "正常"
        assert _status(0.9 * 2.0e8 + 1.0, 2.0e8) == "预警"


class TestMonitorLimits:
    """限额监测综合"""

    @staticmethod
    def _results(params):
        var_result = make_var_result([-3.0e7, -5.0e7], var_today=3.0e8, svar_today=3.8e8)
        exposure = make_exposure(fx=1.4e9)
        return var_result, exposure

    @staticmethod
    def test_limits_table_shape(params):
        var_result, exposure = TestMonitorLimits._results(params)
        res = monitor_limits(var_result, exposure, params)
        assert isinstance(res, LimitsResult)
        assert len(res.table) == 7
        assert res.summary()["n_limits"] == 7

    @staticmethod
    def test_var_breach_and_svar_warning(params):
        var_result, exposure = TestMonitorLimits._results(params)
        res = monitor_limits(var_result, exposure, params)
        table = res.table.set_index("limit")
        # VaR 3e8 > 2e8 → 超限；sVaR 3.8e8 处 4e8 的 95% → 预警
        assert table.loc["VaR 限额", "status"] == "超限"
        assert table.loc["sVaR 限额", "status"] == "预警"
        assert table.loc["VaR 限额", "utilization"] == pytest.approx(1.5)
        assert table.loc["sVaR 限额", "utilization"] == pytest.approx(0.95)
        assert res.n_breaches == 1
        assert res.alerts["limit"].tolist() == ["VaR 限额"]
        assert res.summary()["breached_limits"] == ["VaR 限额"]

    @staticmethod
    def test_exposure_limit_warning_and_stop_loss_normal(params):
        var_result, exposure = TestMonitorLimits._results(params)
        res = monitor_limits(var_result, exposure, params)
        table = res.table.set_index("limit")
        # 汇率净敞口 1.4e9 / 1.5e9 ≈ 93% → 预警
        assert table.loc["汇率净敞口限额", "status"] == "预警"
        # 利率等零敞口 → 正常
        assert table.loc["利率净敞口限额", "status"] == "正常"
        # 当日亏损 5e7 < 止损限额 1.5e8 → 正常
        assert table.loc["日损益止损限额", "status"] == "正常"
        assert res.n_warnings == 2

    @staticmethod
    def test_all_normal_when_values_zero(params):
        var_result = make_var_result([1.0e6], var_today=1.0e6, svar_today=2.0e6)
        exposure = make_exposure()
        res = monitor_limits(var_result, exposure, params)
        assert res.n_breaches == 0
        assert res.n_warnings == 0
        assert res.alerts.empty

    @staticmethod
    def test_param_version_recorded(params):
        var_result, exposure = TestMonitorLimits._results(params)
        res = monitor_limits(var_result, exposure, params)
        assert res.param_version == params.param_version
