"""标准法资本计量测试：利率三区域/垂直/水平抵消与汇股商公式手算断言"""

from dataclasses import dataclass
from typing import Any

import pandas as pd
import pytest
from mktrisk_engine import compute_standard_capital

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
class PosArgs:
    i: Any
    category: Any
    factor: Any
    mv: Any
    direction: Any
    delta: Any = 1.0
    duration: Any = 0.0


def _pos(args: PosArgs):
    i, category, factor, mv, direction, delta, duration = (
        args.i,
        args.category,
        args.factor,
        args.mv,
        args.direction,
        args.delta,
        args.duration,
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


def _positions():
    """确定性小台账：涵盖利率三区域、汇率双币种、股票与商品多空。"""
    return pd.DataFrame(
        [
            # 利率：区域0 多空并存（触发垂直抵消）、区域1 空头、区域2 多头
            _pos(PosArgs(1, "利率", "RATE_3M", 1.0e8, 1)),  # 区域0 多头
            _pos(PosArgs(2, "利率", "RATE_3M", 2.0e7, -1)),  # 区域0 空头（匹配 2e7）
            _pos(PosArgs(3, "利率", "RATE_1Y", 4.0e7, -1)),  # 区域1 空头
            _pos(PosArgs(4, "利率", "RATE_5Y", 2.0e7, 1)),  # 区域2 多头
            # 汇率：USD 轧差后 -6e7、EUR +3e7 → 总净敞口 9e7
            _pos(PosArgs(5, "汇率", "FX_USD", 1.0e8, -1)),
            _pos(PosArgs(6, "汇率", "FX_USD", 4.0e7, 1)),
            _pos(PosArgs(7, "汇率", "FX_EUR", 3.0e7, 1)),
            # 股票：总额 1e8、净额 1e8
            _pos(PosArgs(8, "股票", "EQ_INDEX", 1.0e8, 1)),
            # 商品：总额 1.2e8、净额 8e7
            _pos(PosArgs(9, "商品", "CMD_GOLD", 1.0e8, 1)),
            _pos(PosArgs(10, "商品", "CMD_COPPER", 2.0e7, -1)),
        ],
        columns=POS_COLS,
    )


class TestStandardCapitalManual:
    """四类风险资本手算断言"""

    @staticmethod
    def test_interest_rate_capital(params):
        res = compute_standard_capital(_positions(), FX, params)
        # 区域1（RATE_3M，zone0）：多头 1e8、空头 2e7 → 匹配 2e7 保留 10%，
        #   资本 = 8e7×0.007 + 2e7×0.007×0.10 = 574,000
        # 区域2（RATE_1Y，zone1）：空头 4e7 → 4e7×0.0125 = 500,000
        # 区域3（RATE_5Y，zone2）：多头 2e7 → 2e7×0.0175 = 350,000
        # 水平抵消 = 0.4×min(574k,500k) + 0.4×min(500k,350k) + 0.7×min(574k,350k)
        assert res.interest_rate == pytest.approx(839_000.0)
        zones = {z["zone"]: z for z in res.ir_breakdown["zones"]}
        assert len(zones) == 3
        assert zones["区域1"]["long"] == pytest.approx(1.0e8)
        assert zones["区域1"]["short"] == pytest.approx(2.0e7)
        assert zones["区域1"]["charge"] == pytest.approx(574_000.0)
        assert zones["区域2"]["long"] == pytest.approx(0.0)
        assert zones["区域2"]["short"] == pytest.approx(4.0e7)
        assert zones["区域2"]["residual"] == pytest.approx(-4.0e7)
        assert zones["区域2"]["charge"] == pytest.approx(500_000.0)
        assert res.ir_breakdown["diversification"] == pytest.approx(585_000.0)

    @staticmethod
    def test_fx_capital_cross_currency(params):
        res = compute_standard_capital(_positions(), FX, params)
        # USD 净 -6e7、EUR 净 +3e7 → 总净敞口 9e7 × 8% = 720 万
        assert res.fx == pytest.approx(7_200_000.0)

    @staticmethod
    def test_equity_capital(params):
        res = compute_standard_capital(_positions(), FX, params)
        # 特定 4%×1e8 + 一般 8%×1e8 = 1,200 万
        assert res.equity == pytest.approx(12_000_000.0)

    @staticmethod
    def test_commodity_capital(params):
        res = compute_standard_capital(_positions(), FX, params)
        # 总额 1.2e8×15% + 净额 8e7×3% = 2,040 万
        assert res.commodity == pytest.approx(20_400_000.0)

    @staticmethod
    def test_total_and_detail(params):
        res = compute_standard_capital(_positions(), FX, params)
        assert res.total == pytest.approx(40_439_000.0)
        assert len(res.detail) == 4
        assert res.detail["capital"].sum() == pytest.approx(res.total)
        assert res.param_version == params.param_version
        summary = res.summary()
        assert summary["total"] == pytest.approx(res.total)

    @staticmethod
    def test_empty_positions_zero_capital(params):
        empty = pd.DataFrame(columns=POS_COLS)
        res = compute_standard_capital(empty, FX, params)
        assert res.total == 0.0
        assert res.interest_rate == 0.0
        assert res.fx == 0.0
        assert res.equity == 0.0
        assert res.commodity == 0.0
