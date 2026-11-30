import math
"""辅助监管指标测试：流动性比例 / 流动性匹配率 / 充足率 / 告警（手工断言）"""

import pandas as pd
import pytest
from liqrisk_engine import (
    RatioResult,
    check_alerts,
    compute_all_metrics,
    compute_hqla_adequacy,
    compute_lcr,
    compute_liquidity_match_ratio,
    compute_liquidity_ratio,
)
from liqrisk_engine.ledger_input import LedgerMetricInput

FX = {"CNY": 1.0}


def _asset(i, ptype, amount, days, hqla="非HQLA"):
    return {
        "asset_id": f"A{i:03d}",
        "product_type": ptype,
        "book_amount": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "is_pledged": False,
        "hqla_level": hqla,
        "currency": "CNY",
        "counterparty": "对公",
    }


def _liab(i, ptype, amount, days, stable=False):
    return {
        "liab_id": f"L{i:03d}",
        "product_type": ptype,
        "balance": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "is_stable": stable,
        "currency": "CNY",
        "counterparty": "对公",
    }


class TestLiquidityRatio:
    """流动性比例 = 流动性资产 / 流动性负债（≤1 年口径）"""

    @staticmethod
    def test_manual_ratio(params):
        assets = pd.DataFrame(
            [
                _asset(1, "现金", 100, -1),  # 现金类，计入
                _asset(2, "央行存款", 100, -1),  # 现金类，计入
                _asset(3, "债券投资", 300, 200),  # ≤365 天，计入
                _asset(4, "贷款", 500, 400),  # >365 天，不计
            ]
        )
        liabs = pd.DataFrame(
            [
                _liab(1, "零售存款", 400, -1),  # 活期，计入
                _liab(2, "对公存款", 600, 100),  # ≤365 天，计入
                _liab(3, "同业负债", 700, 400),  # >365 天，不计
                _liab(4, "权益", 1000, -1),  # 权益除外
            ]
        )
        res = compute_liquidity_ratio(assets, liabs, FX, params)
        assert res.numerator == pytest.approx(500)
        assert res.denominator == pytest.approx(1000)
        assert res.value == pytest.approx(0.5)
        assert res.threshold == 0.25
        assert res.breached is False


class TestLiquidityMatchRatio:
    """流动性匹配率 = 加权资金来源 / 加权资金运用（三档简化）"""

    @staticmethod
    def test_manual_ratio(params):
        liabs = pd.DataFrame(
            [
                _liab(1, "权益", 1000, -1),  # 1.00 → 1000
                _liab(2, "同业负债", 500, 60),  # ≤3m 0.30 → 150
                _liab(3, "发行债券", 500, 180),  # 3m~1y 0.50 → 250
                _liab(4, "发行债券", 500, 400),  # >1y 0.80 → 400
            ]
        )
        assets = pd.DataFrame(
            [
                _asset(1, "现金", 100, -1),  # 不计权重 → 0
                _asset(2, "债券投资", 500, 60),  # ≤3m 0.30 → 150
                _asset(3, "贷款", 500, 180),  # 3m~1y 0.60 → 300
                _asset(4, "贷款", 500, 400),  # >1y 1.00 → 500
                _asset(5, "贷款", 500, -1),  # 无到期按长期 1.00 → 500
            ]
        )
        res = compute_liquidity_match_ratio(assets, liabs, FX, params)
        assert res.numerator == pytest.approx(1800)
        assert res.denominator == pytest.approx(1450)
        assert res.value == pytest.approx(1800 / 1450)
        assert res.threshold == 1.0
        assert res.breached is False
        # 明细含资金来源与资金运用两侧
        assert set(res.detail["side"].unique()) == {"资金来源", "资金运用"}


class TestHqlaAdequacy:
    """优质流动性资产充足率 = HQLA / 30 天现金流出"""

    @staticmethod
    def test_consistent_with_lcr(sim_data, params):
        fx = sim_data.fx_rates
        res = compute_hqla_adequacy(
            LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, fx, params)
        )
        lcr = compute_lcr(LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, fx, params))
        assert res.numerator == pytest.approx(lcr.hqla)
        assert res.denominator == pytest.approx(lcr.outflow)
        assert res.value == pytest.approx(lcr.hqla / lcr.outflow)


class TestAlertsAndAllMetrics:
    """告警判定与全指标汇总"""

    @staticmethod
    def test_check_alerts_filters_breached():
        ok = RatioResult(name="A", value=1.2, threshold=1.0, breached=False, numerator=1.2, denominator=1.0)
        bad = RatioResult(name="B", value=0.8, threshold=1.0, breached=True, numerator=0.8, denominator=1.0)
        df = check_alerts([ok, bad])
        assert len(df) == 1
        assert df.iloc[0]["indicator"] == "B"
        assert df.iloc[0]["status"] == "告警"
        assert check_alerts([ok]).empty

    @staticmethod
    def test_compute_all_metrics(sim_data, params):
        fx = sim_data.fx_rates
        m = compute_all_metrics(
            LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, fx, params)
        )
        # 五指标齐备且与单独计算一致
        lcr = compute_lcr(LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, fx, params))
        assert m.lcr.lcr == pytest.approx(lcr.lcr)
        assert m.liquidity_ratio.threshold == 0.25
        assert m.match_ratio.threshold == 1.0
        assert m.hqla_adequacy.threshold == 1.0

        # 告警表只含低于阈值的指标
        for _, row in m.alerts.iterrows():
            assert row["status"] == "告警"
            assert row["value"] < row["threshold"]
        assert m.summary()["n_alerts"] == len(m.alerts)


EMPTY_ASSETS = pd.DataFrame(columns=list(_asset(0, "现金", 0.0, -1).keys()))
EMPTY_LIABS = pd.DataFrame(columns=list(_liab(0, "零售存款", 0.0, -1).keys()))


class TestEmptySubsetPandas3:
    """pandas 3.x 回归：空子集折算求和不得退化成字符串拼接（issue #333）。"""

    @staticmethod
    def test_empty_liabilities_denominator_zero(params):
        assets = pd.DataFrame([_asset(1, "债券投资", 100.0, 100)])
        res = compute_liquidity_ratio(assets, EMPTY_LIABS, FX, params)
        assert res.denominator == 0.0
        assert math.isinf(res.value)

    @staticmethod
    def test_empty_currency_scope(params):
        """台账全为 CNY 时取 USD 口径 → 资产/负债两侧同时为空集，不得抛 ValueError。"""
        assets = pd.DataFrame([_asset(1, "现金", 100.0, -1)])
        liabs = pd.DataFrame([_liab(1, "零售存款", 100.0, -1)])
        res = compute_liquidity_ratio(assets, liabs, {"CNY": 1.0, "USD": 7.1}, params, "USD")
        assert res.numerator == 0.0
        assert res.denominator == 0.0
        assert math.isinf(res.value)

    @staticmethod
    def test_match_ratio_empty_scope(params):
        assets = pd.DataFrame([_asset(1, "现金", 100.0, -1)])
        liabs = pd.DataFrame([_liab(1, "权益", 100.0, -1)])
        res = compute_liquidity_match_ratio(assets, liabs, {"CNY": 1.0, "USD": 7.1}, params, "USD")
        assert res.numerator == 0.0
        assert res.denominator == 0.0
