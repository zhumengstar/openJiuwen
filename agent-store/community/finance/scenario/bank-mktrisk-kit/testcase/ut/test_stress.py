"""压力测试测试：假设情景逐项公式复算 / 历史情景计数 / 击穿与最不利情景"""

from dataclasses import dataclass
from typing import Any

import pandas as pd
import pytest
from mktrisk_engine import (
    SCENARIO_LABELS,
    compute_exposures,
    compute_irrbb,
    compute_var,
    run_stress_test,
)
from mktrisk_engine.call_inputs import StressTestInput
from test_var import make_var_result

FX = {"CNY": 1.0, "USD": 7.10, "EUR": 7.85, "HKD": 0.91}

POS_COLS = [
    "position_id",
    "account_type",
    "product_type",
    "risk_category",
    "currency",
    "notional",
    "market_value",
    "duration",
    "convexity",
    "maturity_date",
    "remaining_days",
    "factor",
    "direction",
    "delta",
]
BANK_COLS = [
    "position_id",
    "account_type",
    "product_type",
    "balance",
    "rate_type",
    "repricing_days",
    "currency",
    "direction",
    "rate",
]

VAR_TODAY = 5.0e7


@dataclass
class PosArgs:
    i: Any
    category: Any
    factor: Any
    mv: Any
    direction: Any
    duration: Any = 0.0
    delta: Any = 1.0


def _pos(args: PosArgs):
    i, category, factor, mv, direction, duration, delta = (
        args.i,
        args.category,
        args.factor,
        args.mv,
        args.direction,
        args.duration,
        args.delta,
    )
    return {
        "position_id": f"T{i:03d}",
        "account_type": "交易",
        "product_type": "债券",
        "risk_category": category,
        "currency": "CNY",
        "notional": float(mv),
        "market_value": float(mv),
        "duration": duration,
        "convexity": 0.0,
        "maturity_date": "",
        "remaining_days": -1,
        "factor": factor,
        "direction": direction,
        "delta": float(delta),
    }


def _rate_ledger(mv, with_fx=False):
    """利率多头（RATE_5Y，带久期）+ 可选汇率多头。"""
    rows = [_pos(PosArgs(1, "利率", "RATE_5Y", mv, 1, duration=5.0))]
    if with_fx:
        rows.append(_pos(PosArgs(2, "汇率", "FX_USD", 2.0e8, 1)))
    return pd.DataFrame(rows, columns=POS_COLS)


def _empty_banking(params):
    return compute_irrbb(pd.DataFrame(columns=BANK_COLS), FX, params)


@dataclass
class ExpectedRowArgs:
    sc: Any
    rate_mv: Any
    rate_dur: Any
    fx_net: Any
    eq_net: Any
    cmd_net: Any
    var_limit: Any


def _expected_row(args: ExpectedRowArgs):
    """按引擎口径复算单情景 ΔMV/资本增幅/击穿标记（NII/EVE 因空台账恒为零）。"""
    sc, rate_mv, rate_dur, fx_net, eq_net, cmd_net, var_limit = (
        args.sc,
        args.rate_mv,
        args.rate_dur,
        args.fx_net,
        args.eq_net,
        args.cmd_net,
        args.var_limit,
    )
    long_bp = float(sc.get("rate_shock_bp", sc.get("rate_long_bp", 0.0)))
    delta_mv = 0.0
    if rate_mv:
        # 台账全部为 RATE_5Y → 使用 long_bp
        delta_mv += -rate_mv * rate_dur * (long_bp / 10000.0)
    delta_mv += fx_net * float(sc.get("fx_shock", 0.0))
    delta_mv += eq_net * float(sc.get("equity_shock", 0.0))
    delta_mv += cmd_net * float(sc.get("commodity_shock", 0.0))
    stressed_var = max(VAR_TODAY, abs(min(delta_mv, 0.0)))
    capital_increase = 3.0 * max(stressed_var - VAR_TODAY, 0.0)
    breached = abs(min(delta_mv, 0.0)) > var_limit
    return {
        "delta_mv": delta_mv,
        "delta_nii": 0.0,
        "delta_eve": 0.0,
        "capital_increase": capital_increase,
        "limit_breached": breached,
    }


def _run_all_scenarios(ledger, params, factor_returns=None):
    """组装 exposure/irrbb/VaR 桩并执行压力测试。"""
    exposure = compute_exposures(ledger, FX, params)
    irrbb = _empty_banking(params)
    var_result = make_var_result(pd.Series([0.0]), var_today=VAR_TODAY, multiplier=3.0)
    return run_stress_test(
        StressTestInput(ledger, FX, params, var_result, exposure, irrbb, factor_returns=factor_returns)
    )


class TestHypotheticalScenarios:
    """假设情景逐项公式复算"""

    @staticmethod
    def test_rate_up_formula(params):
        """利率多头 1e8×5Y：+200bp → ΔMV = -(1e8×5×0.02) = -1e7。"""
        sc = params.stress_scenarios["rate_parallel_up"]
        expected = _expected_row(ExpectedRowArgs(sc, 1.0e8, 5.0, 0.0, 0.0, 0.0, float(params.limits["var_limit"])))
        assert expected["delta_mv"] == pytest.approx(-1.0e7)
        stress = _run_all_scenarios(_rate_ledger(1.0e8), params)
        row = stress.scenarios.set_index("scenario").loc["利率平行上移 200bp"]
        assert row["delta_mv"] == pytest.approx(expected["delta_mv"])
        assert row["capital_increase"] == pytest.approx(expected["capital_increase"])
        assert bool(row["limit_breached"]) is expected["limit_breached"]
        # 损失 1e7 低于 VaR 当日 5e7 → 无额外资本
        assert row["capital_increase"] == pytest.approx(0.0)

    @staticmethod
    def test_fx_devaluation_formula(params):
        """汇率多头 2e8：-20% → ΔMV = -4e7；小于 VaR 当日则资本增幅为零。"""
        stress = _run_all_scenarios(_rate_ledger(1.0e8, with_fx=True), params)
        row = stress.scenarios.set_index("scenario").loc[SCENARIO_LABELS["fx_devaluation"]]
        assert row["delta_mv"] == pytest.approx(-4.0e7)
        assert row["capital_increase"] == pytest.approx(0.0)
        assert bool(row["limit_breached"]) is False

    @staticmethod
    def test_all_hypothetical_rows_match_formula(params):
        """8 个假设情景逐行与复算值一致。"""
        ledger = _rate_ledger(1.0e8, with_fx=True)
        stress = _run_all_scenarios(ledger, params)
        exposure = compute_exposures(ledger, FX, params)
        cat = exposure.summary()
        var_limit = float(params.limits["var_limit"])
        assert len(stress.scenarios) == len(params.stress_scenarios)
        for key, sc in params.stress_scenarios.items():
            label = SCENARIO_LABELS[key]
            expected = _expected_row(ExpectedRowArgs(sc, 1.0e8, 5.0, cat["fx"], 0.0, 0.0, var_limit))
            row = stress.scenarios.set_index("scenario").loc[label]
            assert row["delta_mv"] == pytest.approx(expected["delta_mv"], abs=1e-4)
            assert row["capital_increase"] == pytest.approx(expected["capital_increase"], abs=1e-4)
            assert bool(row["limit_breached"]) is expected["limit_breached"]

    @staticmethod
    def test_worst_scenario_selected(params):
        """最不利情景取市值损失最大者：汇率贬值 -4e7 为最大损失。"""
        stress = _run_all_scenarios(_rate_ledger(1.0e8, with_fx=True), params)
        assert stress.worst_scenario == SCENARIO_LABELS["fx_devaluation"]
        assert stress.worst_loss == pytest.approx(4.0e7)
        assert stress.n_breached == 0


class TestBreachAndHistorical:
    """限额击穿与历史情景"""

    @staticmethod
    def test_large_loss_breaches_limit(params):
        """4e9×5Y 头寸 +200bp → 损失 4e8 > VaR 限额 2e8 → 击穿。"""
        stress = _run_all_scenarios(_rate_ledger(4.0e9), params)
        row = stress.scenarios.set_index("scenario").loc["利率平行上移 200bp"]
        assert row["delta_mv"] == pytest.approx(-4.0e8)
        assert row["capital_increase"] == pytest.approx(3.0 * (4.0e8 - VAR_TODAY))
        assert bool(row["limit_breached"]) is True
        assert stress.n_breached >= 1
        assert stress.worst_loss == pytest.approx(4.0e8)
        assert stress.worst_scenario == "利率平行上移 200bp"

    @staticmethod
    def test_historical_scenarios_included(sim_data, params):
        """提供因子时序时计入 2 个历史情景，合计 8+2 行。"""
        fx = sim_data.fx_rates
        var_result = compute_var(sim_data.trading_positions, sim_data.factor_returns, fx, params)
        exposure = compute_exposures(sim_data.trading_positions, fx, params)
        irrbb = compute_irrbb(sim_data.banking_positions, fx, params)
        stress = run_stress_test(
            StressTestInput(
                sim_data.trading_positions, fx, params, var_result, exposure, irrbb, sim_data.factor_returns
            )
        )
        assert len(stress.scenarios) == len(params.stress_scenarios) + 2
        types = set(stress.scenarios["type"])
        assert {"历史情景", "假设情景"} <= types
        assert stress.worst_loss >= 0.0
        assert stress.summary()["n_scenarios"] == len(stress.scenarios)

    @staticmethod
    def test_historical_type_rows_have_scenario_name(sim_data, params):
        fx = sim_data.fx_rates
        var_result = compute_var(sim_data.trading_positions, sim_data.factor_returns, fx, params)
        exposure = compute_exposures(sim_data.trading_positions, fx, params)
        irrbb = compute_irrbb(sim_data.banking_positions, fx, params)
        stress = run_stress_test(
            StressTestInput(
                sim_data.trading_positions, fx, params, var_result, exposure, irrbb, sim_data.factor_returns
            )
        )
        hist = stress.scenarios[stress.scenarios["type"] == "历史情景"]
        assert len(hist) == 2
        assert set(hist["scenario"]) == {"股灾与流动性危机", "汇率剧烈波动"}
