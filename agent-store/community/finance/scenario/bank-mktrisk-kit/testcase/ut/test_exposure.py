"""敞口计量测试：交易账户净敞口与 IRRBB 缺口/NII/EVE 手工断言"""

from dataclasses import dataclass
from typing import Any

import pandas as pd
import pytest
from mktrisk_engine import compute_exposures, compute_irrbb

FX = {"CNY": 1.0, "USD": 7.10, "EUR": 7.85, "HKD": 0.91}

TRADING_COLS = [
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
BANKING_COLS = [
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


def _trading_df(rows):
    return pd.DataFrame(rows, columns=TRADING_COLS)


@dataclass
class RowArgs:
    i: Any
    category: Any
    factor: Any
    mv: Any
    direction: Any
    ccy: Any = "CNY"
    delta: Any = 1.0
    duration: Any = 0.0


def _row(args: RowArgs):
    i, category, factor, mv, direction, ccy, delta, duration = (
        args.i,
        args.category,
        args.factor,
        args.mv,
        args.direction,
        args.ccy,
        args.delta,
        args.duration,
    )
    return {
        "position_id": f"T{i:03d}",
        "account_type": "交易",
        "product_type": "债券",
        "risk_category": category,
        "currency": ccy,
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


@dataclass
class BankingRowArgs:
    i: Any
    ptype: Any
    balance: Any
    days: Any
    direction: Any
    rate_type: Any = "固定"
    ccy: Any = "CNY"
    rate: Any = 0.04


def _banking_row(args: BankingRowArgs):
    i, ptype, balance, days, direction, rate_type, ccy, rate = (
        args.i,
        args.ptype,
        args.balance,
        args.days,
        args.direction,
        args.rate_type,
        args.ccy,
        args.rate,
    )
    return {
        "position_id": f"B{i:03d}",
        "account_type": "银行",
        "product_type": ptype,
        "balance": float(balance),
        "rate_type": rate_type,
        "repricing_days": int(days),
        "currency": ccy,
        "direction": direction,
        "rate": rate,
    }


class TestComputeExposures:
    """交易账户净敞口（多空轧差 + delta 映射 + 汇率折算）"""

    @staticmethod
    def _ledger():
        return _trading_df(
            [
                _row(RowArgs(1, "利率", "RATE_3M", 1000, 1)),  # +1000
                _row(RowArgs(2, "利率", "RATE_1Y", 400, -1)),  # -400
                _row(RowArgs(3, "利率", "RATE_5Y", 2000, -1, delta=0.25)),  # -500
                _row(RowArgs(4, "汇率", "FX_USD", 1000, 1)),  # +1000
                _row(RowArgs(5, "股票", "EQ_INDEX", 3000, -1)),  # -3000
                _row(RowArgs(6, "商品", "CMD_GOLD", 500, 1, delta=2.0)),  # +1000
            ]
        )

    @staticmethod
    def test_net_exposure_manual(params):
        """逐笔手算带符号敞口，汇总到风险类别与因子两级。"""
        res = compute_exposures(TestComputeExposures._ledger(), FX, params)
        cat = res.by_category.set_index("risk_category")["net_exposure"]
        assert cat["利率"] == pytest.approx(100)  # 1000 - 400 - 500
        assert cat["汇率"] == pytest.approx(1000)
        assert cat["股票"] == pytest.approx(-3000)
        assert cat["商品"] == pytest.approx(1000)

        fac = res.by_factor.set_index("factor")["net_exposure"]
        assert fac["RATE_3M"] == pytest.approx(1000)
        assert fac["RATE_1Y"] == pytest.approx(-400)
        assert fac["RATE_5Y"] == pytest.approx(-500)  # 2000 × 0.25 空头
        assert fac["CMD_GOLD"] == pytest.approx(1000)  # 500 × 2.0 多头
        # 类别净敞口合计 = 全部带符号敞口合计
        total = float(res.by_category["net_exposure"].sum())
        signed = float((res.by_category["net_exposure"]).sum())
        assert total == signed == pytest.approx(-900)

    @staticmethod
    def test_long_short_table(params):
        res = compute_exposures(TestComputeExposures._ledger(), FX, params)
        long_short = res.long_short.set_index("side")
        # 多头/空头按市值（不含 delta）统计
        assert long_short.loc["多头", "gross"] == pytest.approx(2500)
        assert long_short.loc["空头", "gross"] == pytest.approx(5400)
        assert long_short.loc["多头", "net"] == pytest.approx(-2900)

    @staticmethod
    def test_foreign_currency_converted(params):
        """外币头寸按汇率折 CNY 后进入净敞口。"""
        ledger = _trading_df(
            [
                _row(RowArgs(1, "汇率", "FX_USD", 100, 1, ccy="USD")),
                _row(RowArgs(2, "汇率", "FX_EUR", 200, 1, ccy="EUR")),
            ]
        )
        res = compute_exposures(ledger, FX, params)
        assert res.by_category.set_index("risk_category").loc["汇率", "net_exposure"] == pytest.approx(
            100 * 7.10 + 200 * 7.85
        )

    @staticmethod
    def test_empty_ledger_returns_empty(params):
        """空交易台账不应抛异常（pandas 空表边界）。"""
        empty = _trading_df([])
        res = compute_exposures(empty, FX, params)
        assert res.by_category.empty
        assert res.by_factor.empty
        summary = res.summary()
        assert summary == {"interest_rate": 0.0, "fx": 0.0, "equity": 0.0, "commodity": 0.0}

    @staticmethod
    def test_param_version_recorded(params):
        res = compute_exposures(TestComputeExposures._ledger(), FX, params)
        assert res.param_version == params.param_version


class TestComputeIrrbb:
    """银行账户 IRRBB：重定价缺口表 / NII / EVE"""

    @staticmethod
    def _banking():
        return pd.DataFrame(
            [
                _banking_row(BankingRowArgs(1, "贷款", 100, 30, 1)),  # → 1M 资产
                _banking_row(BankingRowArgs(2, "存款", 150, 30, -1)),  # → 1M 负债
                _banking_row(BankingRowArgs(3, "持有至到期债券", 200, 1095, 1)),  # → 3Y 资产
                _banking_row(BankingRowArgs(4, "FTP台账", 50, 180, -1)),  # → 6M 负债
            ],
            columns=BANKING_COLS,
        )

    @staticmethod
    def test_gap_table_manual(params):
        res = compute_irrbb(TestComputeIrrbb._banking(), FX, params)
        assert list(res.gap_table.index) == params.bucket_names
        gap = res.gap_table["gap"]
        assert gap["1M"] == pytest.approx(-50)  # 100 − 150
        assert gap["3M"] == pytest.approx(0)
        assert gap["6M"] == pytest.approx(-50)  # 0 − 50
        assert gap["3Y"] == pytest.approx(200)  # 200 − 0
        cum = res.gap_table["cumulative_gap"]
        assert cum["1M"] == pytest.approx(-50)
        assert cum["6M"] == pytest.approx(-100)
        assert cum["3Y"] == pytest.approx(100)
        assert cum[">5Y"] == pytest.approx(100)  # 最终累计 = 缺口合计
        assert res.gap_table["gap"].sum() == pytest.approx(100)

    @staticmethod
    def test_nii_and_eve_manual(params):
        """NII = Σ缺口 × 1%(100bp)；EVE = Σ桶缺口×桶权重 × 2%(200bp)。"""
        res = compute_irrbb(TestComputeIrrbb._banking(), FX, params)
        gap = res.gap_table["gap"]
        weights = params.irrbb["eve_weights"]
        # 桶权重顺序：1M=0.008 / 3M=0.025 / 6M=0.048 / 1Y=0.095 / 3Y=0.26 …
        expected_weighted = sum(gap[b] * w for b, w in zip(params.bucket_names, weights))
        # 缺口合计 100 × 0.01 = 1.0
        assert res.nii_impact == pytest.approx(1.0)
        # (-50×0.008) + (-50×0.048) + (200×0.26) = 49.2；× 0.02 = 0.984
        assert expected_weighted == pytest.approx(49.2)
        assert res.eve_impact == pytest.approx(49.2 * 0.02)
        assert res.nii_shock_bp == 100
        assert res.eve_shock_bp == 200

    @staticmethod
    def test_summary_worst_gap_bucket(params):
        res = compute_irrbb(TestComputeIrrbb._banking(), FX, params)
        s = res.summary()
        assert s["worst_gap_bucket"] == "3Y"
        assert s["nii_impact"] == pytest.approx(res.nii_impact)

    @staticmethod
    def test_empty_banking_table(params):
        """空银行账户台账 → 全桶零缺口、零冲击（空表边界）。"""
        empty = pd.DataFrame(columns=BANKING_COLS)
        res = compute_irrbb(empty, FX, params)
        assert len(res.gap_table) == len(params.bucket_names)
        assert (res.gap_table["gap"] == 0.0).all()
        assert res.nii_impact == 0.0
        assert res.eve_impact == 0.0
        assert res.gap_table.index[-1] == ">5Y"
