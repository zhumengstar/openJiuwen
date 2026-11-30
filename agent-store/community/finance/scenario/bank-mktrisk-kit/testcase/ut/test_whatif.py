"""What-If 仿真测试：add/reduce 动作落账规则与前后对比"""

from dataclasses import dataclass
from typing import Any

import pandas as pd
import pytest
from mktrisk_engine import apply_actions, compute_exposures, run_whatif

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


@dataclass
class RowArgs:
    i: Any
    category: Any
    factor: Any
    mv: Any
    direction: Any
    delta: Any = 1.0


def _row(args: RowArgs):
    i, category, factor, mv, direction, delta = args.i, args.category, args.factor, args.mv, args.direction, args.delta
    return {
        "position_id": f"T{i:03d}",
        "account_type": "交易",
        "product_type": "债券",
        "risk_category": category,
        "currency": "CNY",
        "notional": float(mv),
        "market_value": float(mv),
        "duration": 0.0,
        "convexity": 0.0,
        "maturity_date": "",
        "remaining_days": -1,
        "factor": factor,
        "direction": direction,
        "delta": float(delta),
    }


def _positions():
    return pd.DataFrame(
        [
            _row(RowArgs(1, "利率", "RATE_3M", 1000, 1)),
            _row(RowArgs(2, "汇率", "FX_USD", 2000, 1)),
            _row(RowArgs(3, "股票", "EQ_INDEX", 3000, -1)),
        ],
        columns=POS_COLS,
    )


def _lookup(df, position_id):
    return df[df["position_id"] == position_id].iloc[0]


class TestApplyActions:
    """动作落账规则"""

    @staticmethod
    def test_add_position_defaults():
        df, desc = apply_actions(
            _positions(),
            [
                {"type": "add_position", "amount": 500},
            ],
        )
        assert len(df) == 4
        added = _lookup(df, "WA_00003")
        assert added["risk_category"] == "利率"
        assert added["factor"] == "RATE_5Y"  # 利率默认因子
        assert added["product_type"] == "债券"
        assert added["direction"] == 1
        assert added["currency"] == "CNY"
        assert added["market_value"] == pytest.approx(500.0)
        assert "新增头寸" in desc[0] and "RATE_5Y" in desc[0]

    @staticmethod
    def test_add_position_overrides():
        df, desc = apply_actions(
            _positions(),
            [
                {
                    "type": "add_position",
                    "risk_category": "商品",
                    "factor": "CMD_GOLD",
                    "amount": 800,
                    "direction": -1,
                    "delta": 1.5,
                    "duration": 1.2,
                },
            ],
        )
        added = _lookup(df, "WA_00003")
        assert added["factor"] == "CMD_GOLD"
        assert added["direction"] == -1
        assert added["delta"] == pytest.approx(1.5)
        assert added["duration"] == pytest.approx(1.2)
        assert "空头" in desc[0] and "CMD_GOLD" in desc[0]

    @staticmethod
    def test_reduce_by_position_id():
        df, desc = apply_actions(
            _positions(),
            [
                {"type": "reduce_position", "position_id": "T001", "amount": 300},
            ],
        )
        assert len(df) == 3
        row = _lookup(df, "T001")
        # 调减比例 300/1000 = 30% → 市值与名义同步 ×70%
        assert row["market_value"] == pytest.approx(700.0)
        assert row["notional"] == pytest.approx(700.0)
        assert "T001" in desc[0]

    @staticmethod
    def test_reduce_by_category():
        df, desc = apply_actions(
            _positions(),
            [
                {"type": "reduce_position", "risk_category": "汇率", "amount": 600},
            ],
        )
        row = _lookup(df, "T002")
        assert row["market_value"] == pytest.approx(1400.0)  # 2000 × (1-0.3)
        assert "汇率" in desc[0]

    @staticmethod
    def test_reduce_full_amount_removes_row():
        df, _ = apply_actions(
            _positions(),
            [
                {"type": "reduce_position", "position_id": "T003", "amount": 5000},
            ],
        )
        assert len(df) == 2
        assert "T003" not in set(df["position_id"])

    @staticmethod
    def test_empty_actions_no_change():
        df, desc = apply_actions(_positions(), [])
        assert len(df) == 3
        assert desc == []
        assert df["market_value"].sum() == pytest.approx(6000.0)

    @staticmethod
    def test_original_not_mutated():
        original = _positions()
        apply_actions(
            original,
            [
                {"type": "reduce_position", "position_id": "T002", "amount": 1000},
            ],
        )
        assert original["market_value"].sum() == pytest.approx(6000.0)

    @staticmethod
    @pytest.mark.parametrize(
        "action",
        [
            {"type": "add_position", "amount": 0},
            {"type": "add_position", "risk_category": "信用", "amount": 100},
            {"type": "reduce_position", "amount": 100},
            {"type": "reduce_position", "position_id": "T999", "amount": 100},
            {"type": "bogus_action", "amount": 100},
        ],
    )
    def test_invalid_actions_rejected(action):
        with pytest.raises(ValueError):
            apply_actions(_positions(), [action])


class TestRunWhatIf:
    """动作 → 指标前后对比"""

    @staticmethod
    def test_empty_actions_zero_delta(sim_data, params_small):
        res = run_whatif(
            sim_data.trading_positions, sim_data.factor_returns, sim_data.fx_rates, params_small, actions=[]
        )
        assert res.action_descriptions == []
        assert res.limits_before is not None and res.limits_after is not None
        for key, delta in res.delta.items():
            assert delta == pytest.approx(0.0, abs=1e-6)
            assert res.after[key] == pytest.approx(res.before[key], rel=1e-9)

    @staticmethod
    def test_delta_equals_after_minus_before(sim_data, params_small):
        res = run_whatif(
            sim_data.trading_positions,
            sim_data.factor_returns,
            sim_data.fx_rates,
            params_small,
            actions=[
                {"type": "add_position", "risk_category": "汇率", "factor": "FX_USD", "amount": 1.0e8, "direction": 1},
                {"type": "reduce_position", "risk_category": "股票", "amount": 1.0e7},
            ],
        )
        assert len(res.action_descriptions) == 2
        for key, delta in res.delta.items():
            assert delta == pytest.approx(res.after[key] - res.before[key], rel=1e-9, abs=1e-6)

    @staticmethod
    def test_add_long_fx_increases_fx_exposure(sim_data, params_small):
        before = compute_exposures(sim_data.trading_positions, sim_data.fx_rates, params_small).summary()
        res = run_whatif(
            sim_data.trading_positions,
            sim_data.factor_returns,
            sim_data.fx_rates,
            params_small,
            actions=[
                {"type": "add_position", "risk_category": "汇率", "factor": "FX_USD", "amount": 1.0e8, "direction": 1}
            ],
        )
        assert res.delta["exposure_fx"] == pytest.approx(1.0e8)
        assert res.after["exposure_fx"] == pytest.approx(before["fx"] + 1.0e8)
        assert res.before["var_10d"] > 0 and res.after["capital_im"] > 0

    @staticmethod
    def test_invalid_action_raises(sim_data, params_small):
        with pytest.raises(ValueError):
            run_whatif(
                sim_data.trading_positions,
                sim_data.factor_returns,
                sim_data.fx_rates,
                params_small,
                actions=[{"type": "bogus", "amount": 1}],
            )
