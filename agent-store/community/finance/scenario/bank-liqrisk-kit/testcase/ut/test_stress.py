"""压力测试引擎测试：情景公式复算 / 单调性 / 生存周期"""

import pandas as pd
import pytest
from liqrisk_engine import (
    SCENARIO_TYPE_LABELS,
    SEVERITY_LABELS,
    CashflowResult,
    compute_lcr,
    run_stress_test,
)
from liqrisk_engine.ledger_input import LedgerMetricInput, StressTestInput
from liqrisk_engine.stress import _survival_days

BUCKETS = ["隔夜", "1d-7d", "7d-30d", "30d-90d", "90d-1Y", ">1Y"]


def _flat_cashflow(inflow=None, outflow=None):
    """构造合成现金流结果（供生存周期单测使用）。"""
    inflow = inflow or [0.0] * 6
    outflow = outflow or [0.0] * 6
    df = pd.DataFrame({"inflow": inflow, "outflow": outflow}, index=BUCKETS)
    df["gap"] = df["inflow"] - df["outflow"]
    df["cumulative_gap"] = df["gap"].cumsum()
    return CashflowResult(
        overall=df,
        domestic=df,
        foreign=df,
        by_currency={},
        asset_profile=pd.DataFrame(index=BUCKETS),
        liab_profile=pd.DataFrame(index=BUCKETS),
        param_version="t",
    )


def _cny_total(df, col, fx):
    return float((df[col] * df["currency"].map(fx)).sum())


class TestStressScenarios:
    """全情景压力测试"""

    @staticmethod
    @pytest.fixture(scope="class")
    def stress_ctx(sim_data, params):
        fx = sim_data.fx_rates
        lcr = compute_lcr(LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, fx, params))
        stress = run_stress_test(
            StressTestInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, fx, params, lcr_result=lcr)
        )
        return sim_data, params, fx, lcr, stress

    @staticmethod
    def test_nine_scenarios(stress_ctx):
        _, _, _, lcr, stress = stress_ctx
        assert len(stress.details) == 9
        assert len(stress.scenarios) == 9
        assert stress.baseline_lcr == pytest.approx(lcr.lcr)
        # 结果表使用中文标签
        assert set(stress.scenarios["severity"].unique()) == set(SEVERITY_LABELS.values())
        assert set(stress.scenarios["scenario_type"].unique()) == set(SCENARIO_TYPE_LABELS.values())

    @staticmethod
    def test_scenario_formulas(stress_ctx):
        """逐情景复算：额外流出 / 压力后 HQLA / 流入 / NCOF / 压力后 LCR。"""
        sim_data, params, fx, lcr, stress = stress_ctx
        retail = _cny_total(sim_data.liabilities[sim_data.liabilities["product_type"] == "零售存款"], "balance", fx)
        corp = _cny_total(sim_data.liabilities[sim_data.liabilities["product_type"] == "对公存款"], "balance", fx)
        ib = _cny_total(sim_data.liabilities[sim_data.liabilities["product_type"] == "同业负债"], "balance", fx)
        ob = _cny_total(sim_data.off_balance, "amount", fx)

        for d in stress.details:
            sp = params.stress_scenarios[d.severity][d.scenario_type]
            extra = (
                retail * sp.retail_outflow_rate
                + corp * sp.corporate_outflow_rate
                + ib * sp.wholesale_cutoff_rate
                + ob * sp.drawdown_rate
            )
            assert d.stressed_outflow == pytest.approx(lcr.outflow + extra)
            assert d.stressed_hqla == pytest.approx(lcr.hqla * (1 - sp.hqla_discount))
            inflow_stressed = lcr.inflow * (1 - sp.inflow_reduction)
            assert d.stressed_inflow == pytest.approx(inflow_stressed)
            ncof = d.stressed_outflow - min(inflow_stressed, 0.75 * d.stressed_outflow)
            assert d.stressed_ncof == pytest.approx(ncof)
            assert d.stressed_lcr == pytest.approx(d.stressed_hqla / ncof)
            assert d.lcr_change == pytest.approx(d.stressed_lcr - lcr.lcr)

    @staticmethod
    def test_stressed_lcr_not_above_baseline(stress_ctx):
        """任何压力情景的 LCR 不高于基期（参数均 ≥0）。"""
        _, _, _, lcr, stress = stress_ctx
        for d in stress.details:
            assert d.stressed_lcr <= lcr.lcr + 1e-12

    @staticmethod
    def test_worst_scenario_is_minimum(stress_ctx):
        _, _, _, _, stress = stress_ctx
        summary = stress.summary()
        worst = min(stress.details, key=lambda d: d.stressed_lcr)
        assert summary["worst_stressed_lcr"] == pytest.approx(worst.stressed_lcr)
        assert summary["worst_scenario"] == (
            f"{SEVERITY_LABELS[worst.severity]}-{SCENARIO_TYPE_LABELS[worst.scenario_type]}"
        )
        assert summary["n_scenarios"] == 9

    @staticmethod
    def test_survival_days_domain(stress_ctx):
        _, _, _, _, stress = stress_ctx
        if stress.baseline_survival_days is not None:
            assert stress.baseline_survival_days > 0
        for d in stress.details:
            assert d.survival_days is None or d.survival_days > 0


class TestSurvivalDays:
    """生存周期逐桶累计逻辑"""

    @staticmethod
    def test_depletes_in_overnight(params):
        cf = _flat_cashflow()
        # 缓冲 100，隔夜额外流出 150 → 隔夜即耗尽（上限 1 天）
        assert _survival_days(cf, 100.0, 150.0, 0.0, params) == 1.0

    @staticmethod
    def test_survives_all_buckets(params):
        cf = _flat_cashflow()
        assert _survival_days(cf, 1000.0, 0.0, 0.0, params) is None

    @staticmethod
    def test_inflow_reduction_applied_within_30d(params):
        cf = _flat_cashflow(inflow=[100.0, 0.0, 0.0, 0.0, 0.0, 0.0], outflow=[0.0, 60.0, 0.0, 0.0, 0.0, 0.0])
        # 无减少：隔夜 +100，1d-7d −60 → 全桶存活
        assert _survival_days(cf, 0.0, 0.0, 0.0, params) is None
        # 流入减少 50%：100×0.5 − 60 = −10 → 1d-7d 耗尽（上限 7 天）
        assert _survival_days(cf, 0.0, 0.0, 0.5, params) == 7.0
