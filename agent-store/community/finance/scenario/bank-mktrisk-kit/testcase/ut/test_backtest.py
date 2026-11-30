"""VaR 回测测试：构造受控突破次数并验证监管三色区边界"""

import numpy as np
import pandas as pd
import pytest
from mktrisk_engine import (
    VarResult,
    run_backtest,
)

HORIZON = 250  # 回测窗口（与默认 config 一致）


def make_var_result(pnl):
    """构造回测所需的 VarResult 桩（pnl 为主要输入）。"""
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
        var_today=0.0,
        var_avg=0.0,
        stress_window=(0, 0),
        stress_pnl=empty,
        svar_today=0.0,
        svar_avg=0.0,
        capital=0.0,
        multiplier=3.0,
        avg_window=60,
        param_version="t",
    )


def pnl_with_exceptions(n_exceptions):
    """构造确定性损益序列：
    - 前 250 天为 0（供 1d-VaR 预测建立基线）；
    - 后 250 天中连续注入 n 笔逐日加深的亏损（-100,-110,…）。
    因每个新亏损都深于其回看窗口内任一历史亏损，滚动 1% 分位数
    恒浅于当前亏损 → 恰好产生 n 次突破。
    """
    values = np.zeros(2 * HORIZON)
    for k in range(int(n_exceptions)):
        values[HORIZON + k] = -(100.0 + 10.0 * k)
    return pd.Series(values)


def _expected_zone_and_plus(params, n_exceptions):
    """从配置推导分区与附加乘数。"""
    bt = params.backtest
    if n_exceptions >= int(bt["red_zone_min_exceptions"]):
        return bt["red_zone_label"], 0.0, True
    for rule in bt["plus_factors"]:
        if n_exceptions <= int(rule["max_exceptions"]):
            return rule["zone"], float(rule["plus"]), False
    return bt["plus_factors"][0]["zone"], 0.0, False


class TestBacktestZones:
    """三色区边界"""

    @staticmethod
    @pytest.mark.parametrize(
        "n_exceptions,zone,plus,rejected",
        [
            (0, "绿区", 0.00, False),
            (4, "绿区", 0.00, False),  # 绿区上限：恰好 4 次
            (5, "黄区", 0.40, False),
            (9, "黄区", 0.85, False),  # 黄区上限
            (10, "红区", 0.00, True),  # 红区下限：恰好 10 次
        ],
    )
    def test_zone_boundaries(params, n_exceptions, zone, plus, rejected):
        pnl = pnl_with_exceptions(n_exceptions)
        res = run_backtest(make_var_result(pnl), params)
        assert res.n_exceptions == n_exceptions
        assert res.zone == zone
        assert res.plus_factor == pytest.approx(plus)
        assert res.model_rejected is rejected
        assert res.horizon_days == HORIZON
        assert res.exception_rate == pytest.approx(n_exceptions / HORIZON)

    @staticmethod
    def test_zone_matches_config_mapping(params):
        """从配置独立推导的分区与引擎输出一致（参数外置可复现）。"""
        for n in (1, 4, 6, 9, 10):
            res = run_backtest(make_var_result(pnl_with_exceptions(n)), params)
            exp_zone, exp_plus, exp_rejected = _expected_zone_and_plus(params, n)
            assert res.zone == exp_zone
            assert res.plus_factor == pytest.approx(exp_plus)
            assert res.model_rejected is exp_rejected

    @staticmethod
    def test_exceptions_detail_structure(params):
        res = run_backtest(make_var_result(pnl_with_exceptions(3)), params)
        detail = res.exceptions_detail
        assert list(detail.columns) == ["date", "pnl", "var_1d", "exception"]
        assert len(detail) == HORIZON
        assert int(detail["exception"].sum()) == 3
        # 每个突破行：pnl < -var_1d 严格成立
        breached = detail[detail["exception"]]
        assert (breached["pnl"] < -breached["var_1d"]).all()

    @staticmethod
    def test_red_zone_summary(params):
        res = run_backtest(make_var_result(pnl_with_exceptions(10)), params)
        s = res.summary()
        assert s["zone"] == "红区"
        assert s["n_exceptions"] == 10
        assert s["model_rejected"] is True
        assert res.param_version == params.param_version
