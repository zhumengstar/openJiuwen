"""现金流分桶测试：行为模型 + 到期分桶的手工断言"""

from dataclasses import dataclass
from typing import Any

import pandas as pd
import pytest
from liqrisk_engine import compute_cashflows

FX = {"CNY": 1.0, "USD": 7.1}


@dataclass
class AssetArgs:
    i: Any
    ptype: Any
    amount: Any
    days: Any
    hqla: Any = "非HQLA"
    pledged: Any = False
    ccy: Any = "CNY"


def _asset(args: AssetArgs):
    i, ptype, amount, days, hqla, pledged, ccy = (
        args.i,
        args.ptype,
        args.amount,
        args.days,
        args.hqla,
        args.pledged,
        args.ccy,
    )
    return {
        "asset_id": f"A{i:03d}",
        "product_type": ptype,
        "book_amount": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "is_pledged": pledged,
        "hqla_level": hqla,
        "currency": ccy,
        "counterparty": "对公",
    }


@dataclass
class LiabArgs:
    i: Any
    ptype: Any
    amount: Any
    days: Any
    stable: Any = False
    ccy: Any = "CNY"


def _liab(args: LiabArgs):
    i, ptype, amount, days, stable, ccy = args.i, args.ptype, args.amount, args.days, args.stable, args.ccy
    return {
        "liab_id": f"L{i:03d}",
        "product_type": ptype,
        "balance": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "is_stable": stable,
        "currency": ccy,
        "counterparty": "对公",
    }


def _ob(i, ob_type, amount, days, ccy="CNY"):
    return {
        "ob_id": f"OB{i:03d}",
        "ob_type": ob_type,
        "amount": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "currency": ccy,
        "counterparty": "对公",
    }


EMPTY_ASSETS = pd.DataFrame(columns=list(_asset(AssetArgs(0, "现金", 0, -1)).keys()))
EMPTY_LIABS = pd.DataFrame(columns=list(_liab(LiabArgs(0, "权益", 0, -1)).keys()))
EMPTY_OB = pd.DataFrame(columns=list(_ob(0, "担保", 0, -1).keys()))


@pytest.fixture
def base_ledger():
    """手工可算的基准台账（全 CNY）。

    资产: 现金 100 / 央行存款 200(-1) / 债券 300(10d) / 贷款 400(-1) / 同业 500(3d)
    负债: 零售活期 1000(稳定) / 对公活期 1000 / 同业负债 800(5d) / 权益 500
    表外: 贷款承诺 1000(-1) / 未使用额度 500(100d)
    """
    assets = pd.DataFrame(
        [
            _asset(AssetArgs(1, "现金", 100, -1, hqla="一级")),
            _asset(AssetArgs(2, "央行存款", 200, -1, hqla="一级")),
            _asset(AssetArgs(3, "债券投资", 300, 10)),
            _asset(AssetArgs(4, "贷款", 400, -1)),
            _asset(AssetArgs(5, "同业资产", 500, 3)),
        ]
    )
    liabs = pd.DataFrame(
        [
            _liab(LiabArgs(1, "零售存款", 1000, -1, stable=True)),
            _liab(LiabArgs(2, "对公存款", 1000, -1)),
            _liab(LiabArgs(3, "同业负债", 800, 5)),
            _liab(LiabArgs(4, "权益", 500, -1)),
        ]
    )
    ob = pd.DataFrame(
        [
            _ob(1, "不可撤销贷款承诺", 1000, -1),
            _ob(2, "未使用授信额度", 500, 100),
        ]
    )
    return assets, liabs, ob


class TestCashflowBucketing:
    """分桶与行为模型手工断言"""

    @staticmethod
    def test_manual_gap_table(base_ledger, params):
        assets, liabs, ob = base_ledger
        cf = compute_cashflows(assets, liabs, ob, FX, params)
        ov = cf.overall

        # 资产流入：现金→隔夜；央行存款→>1Y；债券 10d→7d-30d；
        # 无到期贷款→隔夜 50% + >1Y 50%；同业 3d→1d-7d
        assert ov.loc["隔夜", "inflow"] == pytest.approx(100 + 400 * 0.5)
        assert ov.loc["1d-7d", "inflow"] == pytest.approx(500)
        assert ov.loc["7d-30d", "inflow"] == pytest.approx(300)
        assert ov.loc["30d-90d", "inflow"] == pytest.approx(0)
        assert ov.loc["90d-1Y", "inflow"] == pytest.approx(0)
        assert ov.loc[">1Y", "inflow"] == pytest.approx(200 + 400 * 0.5)

        # 负债流出：零售活期沉淀 70%（隔夜 30%）；对公活期沉淀 55%；
        # 同业负债 5d→1d-7d；权益无流出
        assert ov.loc["隔夜", "outflow"] == pytest.approx(1000 * 0.3 + 1000 * 0.45)
        assert ov.loc["1d-7d", "outflow"] == pytest.approx(800 + 1000 * 0.10)
        assert ov.loc["90d-1Y", "outflow"] == pytest.approx(500 * 0.10)
        assert ov.loc[">1Y", "outflow"] == pytest.approx(1000 * 0.7 + 1000 * 0.55)

        # 缺口与累计缺口
        assert ov.loc["隔夜", "gap"] == pytest.approx(300 - 750)
        assert ov.loc["隔夜", "cumulative_gap"] == pytest.approx(-450)
        assert ov.loc["1d-7d", "cumulative_gap"] == pytest.approx(-850)
        assert ov.loc[">1Y", "cumulative_gap"] == pytest.approx(-1450)

        assert cf.param_version == params.param_version

    @staticmethod
    def test_summary(base_ledger, params):
        assets, liabs, ob = base_ledger
        s = compute_cashflows(assets, liabs, ob, FX, params).summary()
        assert s["total_inflow"] == pytest.approx(1500)
        assert s["total_outflow"] == pytest.approx(2950)
        assert s["total_gap"] == pytest.approx(-1450)
        assert s["min_cumulative_gap"] == pytest.approx(-1450)
        assert s["first_negative_bucket"] == "隔夜"
        assert s["buckets"] == params.bucket_names

    @staticmethod
    def test_domestic_foreign_split(base_ledger, params):
        assets, liabs, ob = base_ledger
        cf = compute_cashflows(assets, liabs, ob, FX, params)
        # 全 CNY 台账：本币 = 合并，外币全零
        pd.testing.assert_frame_equal(cf.domestic, cf.overall)
        assert (cf.foreign["inflow"] == 0).all()
        assert (cf.foreign["outflow"] == 0).all()
        assert set(cf.by_currency) == {"CNY"}

    @staticmethod
    def test_foreign_currency_converted_to_cny(base_ledger, params):
        assets, liabs, ob = base_ledger
        usd = pd.DataFrame([_asset(AssetArgs(9, "同业资产", 100, 3, ccy="USD"))])
        cf = compute_cashflows(pd.concat([assets, usd], ignore_index=True), liabs, ob, FX, params)
        assert cf.by_currency["USD"].loc["1d-7d", "inflow"] == pytest.approx(710)
        assert cf.foreign["inflow"].sum() == pytest.approx(710)
        assert cf.overall.loc["1d-7d", "inflow"] == pytest.approx(500 + 710)
        assert cf.domestic.loc["1d-7d", "inflow"] == pytest.approx(500)

    @staticmethod
    def test_equity_never_outflow(params):
        liabs = pd.DataFrame([_liab(LiabArgs(1, "权益", 1000, -1))])
        cf = compute_cashflows(EMPTY_ASSETS, liabs, EMPTY_OB, FX, params)
        assert cf.overall["outflow"].sum() == 0

    @staticmethod
    def test_maturity_profiles(base_ledger, params):
        assets, liabs, ob = base_ledger
        cf = compute_cashflows(assets, liabs, ob, FX, params)
        # 资产到期分布合计 = 全部资产（折 CNY）；负债分布不含权益与表外
        assert cf.asset_profile.to_numpy().sum() == pytest.approx(1500)
        assert cf.liab_profile.to_numpy().sum() == pytest.approx(2800)
        assert "债券投资" in cf.asset_profile.columns
        assert "零售存款" in cf.liab_profile.columns

    @staticmethod
    def test_empty_ledgers(params):
        cf = compute_cashflows(EMPTY_ASSETS, EMPTY_LIABS, EMPTY_OB, FX, params)
        assert list(cf.overall.index) == params.bucket_names
        assert (cf.overall["inflow"] == 0).all()
        assert (cf.overall["outflow"] == 0).all()
        assert cf.summary()["first_negative_bucket"] is None
