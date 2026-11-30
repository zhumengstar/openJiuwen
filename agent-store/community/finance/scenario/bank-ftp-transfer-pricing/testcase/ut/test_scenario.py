"""利率场景模拟单元测试"""

from ftp_engine import (
    ScenarioConfig,
    ScenarioData,
    ScenarioResult,
    aggregate_customer_profit,
    run_batch_scenarios,
    run_ftp_pricing,
    run_rate_scenarios,
    simulate_scenario,
)
from ftp_engine.scenario import _shift_risk_level


class TestScenario:
    """场景模拟测试"""

    @staticmethod
    def base_profit(base_curve, ftp_data):
        dep_ftp, loan_ftp = run_ftp_pricing(ftp_data.deposits, ftp_data.loans, base_curve)
        return aggregate_customer_profit(dep_ftp, loan_ftp).customer_profit

    @staticmethod
    def test_up_scenario_curve_higher(base_curve, ftp_data):
        data = ScenarioData(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
            TestScenario.base_profit(base_curve, ftp_data),
        )
        res = simulate_scenario(data, bps=50)
        assert isinstance(res, ScenarioResult)
        assert res.scenario == "up"
        # 升息后曲线利率更高
        assert res.curve.rates[0] > base_curve.rates[0]

    @staticmethod
    def test_down_scenario_curve_lower(base_curve, ftp_data):
        data = ScenarioData(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
            TestScenario.base_profit(base_curve, ftp_data),
        )
        res = simulate_scenario(data, bps=-50)
        assert res.scenario == "down"
        assert res.curve.rates[0] < base_curve.rates[0]

    @staticmethod
    def test_transitions_direction_valid(base_curve, ftp_data):
        data = ScenarioData(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
            TestScenario.base_profit(base_curve, ftp_data),
        )
        res = simulate_scenario(data, bps=50)
        if not res.transitions.empty:
            assert set(res.transitions["direction"].unique()).issubset({"盈利→亏损", "亏损→盈利"})

    @staticmethod
    def test_transitions_eva_change_consistent(base_curve, ftp_data):
        data = ScenarioData(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
            TestScenario.base_profit(base_curve, ftp_data),
        )
        res = simulate_scenario(data, bps=50)
        if not res.transitions.empty:
            for _, row in res.transitions.iterrows():
                assert abs(row["scenario_eva"] - row["base_eva"] - row["eva_change"]) < 1.0

    @staticmethod
    def test_run_rate_scenarios_returns_both(base_curve, ftp_data):
        data = ScenarioData(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
            TestScenario.base_profit(base_curve, ftp_data),
        )
        results = run_rate_scenarios(
            data,
            config=ScenarioConfig(rate_up_bps=50, rate_down_bps=-50),
        )
        assert set(results.keys()) == {"up", "down"}

    @staticmethod
    def test_up_scenario_more_loans_lose(base_curve, ftp_data):
        """升息通常使更多客户亏损（贷款 FTP 成本上升）"""
        base_profit = TestScenario.base_profit(base_curve, ftp_data)
        base_loss = int((base_profit["eva"] <= 0).sum())
        data = ScenarioData(ftp_data.deposits, ftp_data.loans, base_curve, base_profit)
        up = simulate_scenario(data, bps=50)
        up_loss = int((up.customer_profit["eva"] <= 0).sum())
        assert up_loss >= base_loss

    # ── 批量情景仿真 ────────────────────────────────────────────────────

    @staticmethod
    def batch_data(base_curve, ftp_data):
        return ScenarioData(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
            TestScenario.base_profit(base_curve, ftp_data),
        )

    @staticmethod
    def test_batch_scenario_grid_size(base_curve, ftp_data):
        """批量情景应覆盖 利率(3) × 风险(3) = 9 组网格"""
        results = run_batch_scenarios(TestScenario.batch_data(base_curve, ftp_data))
        assert len(results) == 9
        # 每个 (rate_bps, risk_delta) 唯一
        assert len({(r.rate_bps, r.risk_delta) for r in results}) == 9

    @staticmethod
    def test_batch_base_cell_equals_base(base_curve, ftp_data):
        """(0bps, 风险0) 基准格应与基准盈利一致、变化量为 0"""
        data = TestScenario.batch_data(base_curve, ftp_data)
        results = run_batch_scenarios(data)
        base_cell = next(r for r in results if r.rate_bps == 0 and r.risk_delta == 0)
        assert abs(base_cell.eva_change) < 0.01
        assert abs(base_cell.total_eva - float(data.base_profit["eva"].sum())) < 0.01

    @staticmethod
    def test_batch_risk_up_increases_losses(base_curve, ftp_data):
        """风险上迁（信用恶化）使亏损客户数不减"""
        data = TestScenario.batch_data(base_curve, ftp_data)
        base_loss = int((data.base_profit["eva"] < 0).sum())
        results = run_batch_scenarios(data)
        risk_up = next(r for r in results if r.rate_bps == 0 and r.risk_delta == 1)
        assert risk_up.n_loss >= base_loss

    @staticmethod
    def test_batch_combined_is_additive(base_curve, ftp_data):
        """EVA 对 curve 与 risk spread 近似线性，双重压力 ≈ 单因子之和"""
        results = run_batch_scenarios(TestScenario.batch_data(base_curve, ftp_data))

        def cell(r, d):
            return next(x for x in results if x.rate_bps == r and x.risk_delta == d)

        combined = cell(50, 1).eva_change
        rate_only = cell(50, 0).eva_change
        risk_only = cell(0, 1).eva_change
        assert abs(combined - (rate_only + risk_only)) < 1.0

    @staticmethod
    def test_shift_risk_level_clamps(base_curve, ftp_data):
        """风险等级平移需 clamp 到 [1,5]"""
        dep = ftp_data.deposits.copy()
        loan = ftp_data.loans.copy()
        dep["customer_risk_level"] = 1
        loan["customer_risk_level"] = 5

        dep_down, loan_down = _shift_risk_level(dep, loan, -1)
        assert (dep_down["customer_risk_level"] == 1).all()  # 1 - 1 → clamp 到 1
        assert (loan_down["customer_risk_level"] == 4).all()  # 5 - 1 = 4

        dep_up, loan_up = _shift_risk_level(dep, loan, +1)
        assert (dep_up["customer_risk_level"] == 2).all()  # 1 + 1 = 2
        assert (loan_up["customer_risk_level"] == 5).all()  # 5 + 1 → clamp 到 5
