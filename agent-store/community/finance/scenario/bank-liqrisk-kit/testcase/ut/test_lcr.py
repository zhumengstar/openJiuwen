"""LCR 流动性覆盖率测试：HQLA 扣减与上限瀑布 / 流出流入折算 / 75% 流入封顶（手工断言）"""

import math
from dataclasses import dataclass
from typing import Any

import pandas as pd
import pytest
from liqrisk_engine import compute_hqla, compute_lcr
from liqrisk_engine.ledger_input import LedgerMetricInput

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


def _ob(i, ob_type, amount, days=-1, ccy="CNY"):
    return {
        "ob_id": f"OB{i:03d}",
        "ob_type": ob_type,
        "amount": float(amount),
        "maturity_date": "",
        "remaining_days": days,
        "currency": ccy,
        "counterparty": "对公",
    }


EMPTY_LIABS = pd.DataFrame(columns=list(_liab(LiabArgs(0, "权益", 0, -1)).keys())).astype(
    {"balance": float, "remaining_days": int, "is_stable": bool}
)
EMPTY_OB = pd.DataFrame(columns=list(_ob(0, "担保", 0).keys()))


class TestComputeHqla:
    """HQLA 分子：扣减系数 + 二级/2B 上限瀑布"""

    @staticmethod
    def test_cap_waterfall_binds(params):
        """一级 100 → 二级上限 40/60×100=66.67，全部由 2A 占用，2B 计 0。"""
        assets = pd.DataFrame(
            [
                _asset(AssetArgs(1, "债券投资", 100, 365, hqla="一级")),
                _asset(AssetArgs(2, "债券投资", 1000, 365, hqla="2A")),
                _asset(AssetArgs(3, "债券投资", 1000, 365, hqla="2B")),
                _asset(AssetArgs(4, "债券投资", 1000, 365)),  # 非 HQLA，剔除
                _asset(AssetArgs(5, "债券投资", 500, 365, hqla="一级", pledged=True)),  # 已质押，剔除
            ]
        )
        total, detail = compute_hqla(assets, FX, params)
        assert total == pytest.approx(100 + 100 * (0.4 / 0.6))

        rows = detail.set_index("level")
        assert rows.loc["一级", "recognized"] == pytest.approx(100)
        assert rows.loc["2A", "after_haircut"] == pytest.approx(850)
        assert rows.loc["2A", "recognized"] == pytest.approx(100 * (0.4 / 0.6))
        assert rows.loc["2B", "recognized"] == pytest.approx(0)
        # 上限扣减 = (850 + 500) − 66.67
        assert rows.loc["上限扣减合计", "recognized"] == pytest.approx(1350 - 100 * (0.4 / 0.6))

    @staticmethod
    def test_caps_not_binding(params):
        assets = pd.DataFrame(
            [
                _asset(AssetArgs(1, "债券投资", 1000, 365, hqla="一级")),
                _asset(AssetArgs(2, "债券投资", 100, 365, hqla="2A")),
                _asset(AssetArgs(3, "债券投资", 10, 365, hqla="2B")),
            ]
        )
        total, _ = compute_hqla(assets, FX, params)
        assert total == pytest.approx(1000 + 85 + 5)

    @staticmethod
    def test_currency_scope(params):
        """单币种口径：只计该币种且不折汇；合并口径折 CNY，比例不变。"""
        assets = pd.DataFrame(
            [
                _asset(AssetArgs(1, "现金", 10, -1, hqla="一级", ccy="USD")),
                _asset(AssetArgs(2, "现金", 100, -1, hqla="一级", ccy="CNY")),
            ]
        )
        usd_only, _ = compute_hqla(assets, FX, params, "USD")
        all_scope, _ = compute_hqla(assets, FX, params, "all")
        assert usd_only == pytest.approx(10)
        assert all_scope == pytest.approx(100 + 10 * 7.1)


class TestComputeLcr:
    """LCR 全量手工断言"""

    @staticmethod
    @pytest.fixture
    def full_ledger():
        assets = pd.DataFrame(
            [
                _asset(AssetArgs(1, "债券投资", 100, 365, hqla="一级")),
                _asset(AssetArgs(2, "债券投资", 1000, 365, hqla="2A")),
                _asset(AssetArgs(3, "债券投资", 1000, 365, hqla="2B")),
                _asset(AssetArgs(4, "债券投资", 100, 5)),  # 非 HQLA 30 天内 → 流入 100
                _asset(AssetArgs(5, "贷款", 100, 10)),  # 流入 50
                _asset(AssetArgs(6, "同业资产", 100, 30)),  # 流入 100
            ]
        )
        liabs = pd.DataFrame(
            [
                _liab(LiabArgs(1, "零售存款", 100, -1, stable=True)),  # 100×5% = 5
                _liab(LiabArgs(2, "零售存款", 100, -1)),  # 100×10% = 10
                _liab(LiabArgs(3, "对公存款", 100, -1, stable=True)),  # 100×25% = 25（运营性，全额）
                _liab(LiabArgs(4, "对公存款", 100, -1)),  # 100×40% = 40
                _liab(LiabArgs(5, "对公存款", 100, 60)),  # 超 30 天，不计
                _liab(LiabArgs(6, "同业负债", 100, 20)),  # 100×100%
                _liab(LiabArgs(7, "同业负债", 100, 40)),  # 不计
                _liab(LiabArgs(8, "发行债券", 100, 30)),  # 100×100%
                _liab(LiabArgs(9, "发行债券", 100, 31)),  # 不计
            ]
        )
        ob = pd.DataFrame(
            [
                _ob(1, "不可撤销贷款承诺", 100),  # 10
                _ob(2, "担保", 100),  # 5
                _ob(3, "未使用授信额度", 100),  # 5
            ]
        )
        return assets, liabs, ob

    @staticmethod
    def test_manual_lcr(full_ledger, params):
        assets, liabs, ob = full_ledger
        res = compute_lcr(LedgerMetricInput(assets, liabs, ob, FX, params))

        assert res.hqla == pytest.approx(100 + 100 * (0.4 / 0.6))
        assert res.outflow == pytest.approx(5 + 10 + 25 + 40 + 100 + 100 + 10 + 5 + 5)
        assert res.inflow == pytest.approx(100 + 50 + 100)
        # 流入封顶 75%×300 = 225 < 250 → 触发
        assert res.inflow_cap_applied is True
        assert res.inflow_capped == pytest.approx(0.75 * 300)
        assert res.ncof == pytest.approx(300 - 225)
        assert res.lcr == pytest.approx(res.hqla / 75)
        assert res.threshold == 1.0
        assert res.breached is False

        assert len(res.outflow_detail) == 9
        assert len(res.inflow_detail) == 3
        assert res.outflow_detail["outflow"].sum() == pytest.approx(res.outflow)

    @staticmethod
    def test_inflow_cap_not_applied(params):
        """无现金流入时不触发封顶，NCOF = 流出全额。"""
        assets = pd.DataFrame([_asset(AssetArgs(1, "债券投资", 100, 365, hqla="一级"))])
        liabs = pd.DataFrame([_liab(LiabArgs(1, "零售存款", 100, -1, stable=True))])  # 流出 5
        res = compute_lcr(LedgerMetricInput(assets, liabs, EMPTY_OB, FX, params))
        assert res.inflow == 0
        assert res.inflow_cap_applied is False
        assert res.ncof == pytest.approx(5)
        assert res.lcr == pytest.approx(20.0)

    @staticmethod
    def test_hqla_bonds_not_counted_as_inflow(params):
        """HQLA 债券 30 天内到期不计入现金流入（仅非 HQLA 债券计入）。"""
        assets = pd.DataFrame([_asset(AssetArgs(1, "债券投资", 100, 5, hqla="一级"))])
        liabs = pd.DataFrame([_liab(LiabArgs(1, "零售存款", 100, -1, stable=True))])
        res = compute_lcr(LedgerMetricInput(assets, liabs, EMPTY_OB, FX, params))
        assert res.inflow == 0
        assert res.ncof == pytest.approx(5)

    @staticmethod
    def test_zero_outflow_gives_inf(params):
        assets = pd.DataFrame([_asset(AssetArgs(1, "债券投资", 100, 365, hqla="一级"))])
        res = compute_lcr(LedgerMetricInput(assets, EMPTY_LIABS, EMPTY_OB, FX, params))
        assert res.outflow == 0
        assert res.ncof == 0
        assert math.isinf(res.lcr)
        assert res.breached is False
        assert res.summary()["lcr"] is None

    @staticmethod
    def test_currency_scope_ratio_invariant(params):
        """同一台账：单币种口径与合并口径的 LCR 值一致（金额差汇率倍数）。"""
        assets = pd.DataFrame([_asset(AssetArgs(1, "现金", 10, -1, hqla="一级", ccy="USD"))])
        liabs = pd.DataFrame([_liab(LiabArgs(1, "零售存款", 100, -1, stable=True, ccy="USD"))])
        usd = compute_lcr(LedgerMetricInput(assets, liabs, EMPTY_OB, FX, params, "USD"))
        all_scope = compute_lcr(LedgerMetricInput(assets, liabs, EMPTY_OB, FX, params, "all"))
        assert usd.lcr == pytest.approx(2.0)
        assert all_scope.lcr == pytest.approx(2.0)
        assert all_scope.hqla == pytest.approx(usd.hqla * 7.1)
        assert all_scope.outflow == pytest.approx(usd.outflow * 7.1)

    @staticmethod
    def test_sim_data_lcr_positive(sim_data, params):
        res = compute_lcr(
            LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, sim_data.fx_rates, params)
        )
        assert res.hqla > 0
        assert res.ncof > 0
        assert math.isfinite(res.lcr) and res.lcr > 0


def test_fx_weighted_sum_empty_subset_returns_zero():
    """空子集必须返回 0.0（pandas 3.x 回归）。

    pandas 3.x 下 `float 序列 * str 序列.map(...)` 的空结果 dtype 为 `str`，
    `.sum()` 会退化成字符串拼接返回 ""，再 float() 抛 ValueError。
    """
    from liqrisk_engine import fx_weighted_sum

    empty_amounts = pd.Series([], dtype="float64")
    empty_ccy = pd.Series([], dtype="str")
    assert fx_weighted_sum(empty_amounts, empty_ccy, FX, "all") == 0.0

    amounts = pd.Series([100.0, 50.0], dtype="float64")
    ccy = pd.Series(["CNY", "USD"], dtype="str")
    assert fx_weighted_sum(amounts, ccy, FX, "all") == pytest.approx(100.0 + 50.0 * 7.1)
    assert fx_weighted_sum(amounts, ccy, FX, "CNY") == pytest.approx(150.0)


def test_compute_lcr_with_empty_buckets(params):
    """只有一级 HQLA、只有 CNY 资产时，其余层级/币种子集为空，LCR 仍应正常算。"""
    assets = pd.DataFrame(
        [
            _asset(AssetArgs(1, "现金", 1000, 1, hqla="一级", ccy="CNY")),
            _asset(AssetArgs(2, "国债", 500, 2000, hqla="一级", ccy="CNY")),
        ]
    )
    liabs = pd.DataFrame([_liab(LiabArgs(1, "零售存款", 200, -1, stable=True, ccy="CNY"))])
    res = compute_lcr(LedgerMetricInput(assets, liabs, EMPTY_OB, FX, params, "all"))
    assert res.hqla == pytest.approx(1500.0)
    assert math.isfinite(res.lcr) and res.lcr > 0

