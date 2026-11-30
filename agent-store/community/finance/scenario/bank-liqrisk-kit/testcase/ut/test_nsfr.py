"""NSFR 净稳定资金比例测试：ASF / RSF 加权手工断言"""

import math

import pandas as pd
import pytest
from liqrisk_engine import compute_nsfr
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


def _ob(i, amount, days=90):
    return {
        "ob_id": f"OB{i:03d}",
        "ob_type": "担保",
        "amount": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "currency": "CNY",
        "counterparty": "对公",
    }


EMPTY_ASSETS = pd.DataFrame(columns=list(_asset(0, "现金", 0, -1).keys()))
EMPTY_OB = pd.DataFrame(columns=list(_ob(0, 0).keys()))


@pytest.fixture
def full_ledger():
    """手工可算台账（全 CNY）。ASF=2740，RSF=4855+表外 100=4955。"""
    assets = pd.DataFrame(
        [
            _asset(1, "现金", 100, -1, hqla="一级"),  # RSF 0%
            _asset(2, "央行存款", 200, -1, hqla="一级"),  # RSF 0%
            _asset(3, "债券投资", 300, 365, hqla="一级"),  # 0%
            _asset(4, "债券投资", 400, 365, hqla="2A"),  # 15% → 60
            _asset(5, "债券投资", 500, 365, hqla="2B"),  # 50% → 250
            _asset(6, "贷款", 600, 90),  # <6m 50% → 300
            _asset(7, "贷款", 700, 200),  # 6m~1y 85% → 595
            _asset(8, "贷款", 800, 400),  # >1y 85% → 680
            _asset(9, "贷款", 100, -1),  # 无到期视为 >1y → 85
            _asset(10, "同业资产", 900, 30),  # 15% → 135
            _asset(11, "同业资产", 1000, 400),  # 100% → 1000
            _asset(12, "债券投资", 1100, 100),  # 非HQLA <1y 50% → 550
            _asset(13, "债券投资", 1200, 400),  # 非HQLA >1y 100% → 1200
        ]
    )
    liabs = pd.DataFrame(
        [
            _liab(1, "权益", 1000, -1, stable=True),  # 100% → 1000
            _liab(2, "零售存款", 1000, -1, stable=True),  # 95% → 950
            _liab(3, "零售存款", 100, 100),  # 90% → 90
            _liab(4, "对公存款", 200, -1, stable=True),  # 运营性 50% → 100
            _liab(5, "对公存款", 300, -1),  # 0%
            _liab(6, "同业负债", 400, 100),  # 批发 <1y 0%
            _liab(7, "发行债券", 500, 400),  # ≥1y 100% → 500
            _liab(8, "同业负债", 100, 400),  # ≥1y 100% → 100
        ]
    )
    ob = pd.DataFrame([_ob(1, 2000)])  # 5% → 100
    return assets, liabs, ob


class TestNsfr:
    """NSFR 手工断言"""

    @staticmethod
    def test_manual_asf_rsfr(full_ledger, params):
        assets, liabs, ob = full_ledger
        res = compute_nsfr(LedgerMetricInput(assets, liabs, ob, FX, params))

        assert res.asf == pytest.approx(2740)
        assert res.rsf == pytest.approx(4855 + 2000 * 0.05)
        assert res.nsfr == pytest.approx(2740 / 4955)
        assert res.threshold == 1.0
        assert res.breached is True

    @staticmethod
    def test_asf_detail_categories(full_ledger, params):
        assets, liabs, ob = full_ledger
        res = compute_nsfr(LedgerMetricInput(assets, liabs, ob, FX, params))
        asf = res.asf_detail.set_index("category")
        assert asf.loc["权益", "weighted"] == pytest.approx(1000)
        assert asf.loc["零售稳定存款", "weighted"] == pytest.approx(950)
        assert asf.loc["零售其他存款", "weighted"] == pytest.approx(90)
        assert asf.loc["对公运营性存款", "weighted"] == pytest.approx(100)
        assert asf.loc["批发融资（1年内）", "rate"] == 0.0
        assert asf.loc["负债（剩余期限≥1年）", "weighted"] == pytest.approx(600)

    @staticmethod
    def test_rsf_detail_categories(full_ledger, params):
        assets, liabs, ob = full_ledger
        res = compute_nsfr(LedgerMetricInput(assets, liabs, ob, FX, params))
        rsf = res.rsf_detail.set_index("category")
        assert rsf.loc["现金", "weighted"] == pytest.approx(0)
        assert rsf.loc["HQLA 2A资产", "weighted"] == pytest.approx(60)
        assert rsf.loc["贷款（<6个月）", "weighted"] == pytest.approx(300)
        assert rsf.loc["贷款（6个月~1年）", "weighted"] == pytest.approx(595)
        assert rsf.loc["贷款（>1年/无到期）", "weighted"] == pytest.approx(680 + 85)
        assert rsf.loc["同业资产（1年内）", "weighted"] == pytest.approx(135)
        assert rsf.loc["表外敞口", "balance"] == pytest.approx(2000)
        assert rsf.loc["表外敞口", "rate"] == pytest.approx(0.05)

    @staticmethod
    def test_zero_rsf_gives_inf(params):
        """仅有权益、无资产无表外 → RSF=0 → NSFR 为 inf。"""
        liabs = pd.DataFrame([_liab(1, "权益", 1000, -1, stable=True)])
        res = compute_nsfr(LedgerMetricInput(EMPTY_ASSETS, liabs, EMPTY_OB, FX, params))
        assert res.rsf == 0
        assert math.isinf(res.nsfr)
        assert res.breached is False

    @staticmethod
    def test_sim_data_nsfr_positive(sim_data, params):
        res = compute_nsfr(
            LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, sim_data.fx_rates, params)
        )
        assert res.asf > 0
        assert res.rsf > 0
        assert math.isfinite(res.nsfr) and res.nsfr > 0


class TestEmptySubsetPandas3:
    """pandas 3.x 回归：表外/币种子集为空时折算求和不得抛 ValueError（issue #333）。"""

    @staticmethod
    def test_empty_off_balance(params):
        assets = pd.DataFrame([_asset(1, "贷款", 1000.0, 100)])
        liabs = pd.DataFrame([_liab(1, "权益", 1000.0, -1)])
        res = compute_nsfr(LedgerMetricInput(assets, liabs, EMPTY_OB, FX, params))
        assert res.asf == pytest.approx(1000.0)
        assert math.isfinite(res.nsfr)

    @staticmethod
    def test_empty_currency_scope(params):
        assets = pd.DataFrame([_asset(1, "现金", 1000.0, -1)])
        liabs = pd.DataFrame([_liab(1, "权益", 1000.0, -1)])
        res = compute_nsfr(
            LedgerMetricInput(assets, liabs, EMPTY_OB, {"CNY": 1.0, "USD": 7.1}, params, "USD")
        )
        assert res.asf == 0.0
        assert math.isinf(res.nsfr)
