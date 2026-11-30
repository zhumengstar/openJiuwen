"""What-If 仿真测试：动作落账规则 + 指标前后对比"""

import pandas as pd
import pytest
from liqrisk_engine import apply_actions, compute_all_metrics, run_whatif
from liqrisk_engine.ledger_input import LedgerMetricInput, WhatIfInput

FX = {"CNY": 1.0}

EMPTY_OB = pd.DataFrame(
    columns=["ob_id", "ob_type", "amount", "maturity_date", "remaining_days", "currency", "counterparty"]
)


def _assets():
    return pd.DataFrame(
        [
            {
                "asset_id": "A001",
                "product_type": "现金",
                "book_amount": 1000.0,
                "maturity_date": "",
                "remaining_days": -1,
                "is_pledged": False,
                "hqla_level": "一级",
                "currency": "CNY",
                "counterparty": "内部",
            },
            {
                "asset_id": "A002",
                "product_type": "债券投资",
                "book_amount": 500.0,
                "maturity_date": "",
                "remaining_days": 365,
                "is_pledged": False,
                "hqla_level": "一级",
                "currency": "CNY",
                "counterparty": "金融机构",
            },
            {
                "asset_id": "A003",
                "product_type": "同业资产",
                "book_amount": 300.0,
                "maturity_date": "",
                "remaining_days": 10,
                "is_pledged": False,
                "hqla_level": "非HQLA",
                "currency": "CNY",
                "counterparty": "金融机构",
            },
        ]
    )


def _liabs():
    return pd.DataFrame(
        [
            {
                "liab_id": "L001",
                "product_type": "零售存款",
                "balance": 800.0,
                "maturity_date": "",
                "remaining_days": -1,
                "is_stable": True,
                "currency": "CNY",
                "counterparty": "零售",
            },
            {
                "liab_id": "L002",
                "product_type": "对公存款",
                "balance": 400.0,
                "maturity_date": "",
                "remaining_days": 100,
                "is_stable": False,
                "currency": "CNY",
                "counterparty": "对公",
            },
        ]
    )


def _total(df, col, ptype=None):
    if ptype:
        df = df[df["product_type"] == ptype]
    return float(df[col].sum())


class TestApplyActions:
    """动作落账规则"""

    @staticmethod
    def test_deposit_outflow_consumes_deposit_and_cash():
        assets, liabs, _, desc = apply_actions(
            _assets(), _liabs(), EMPTY_OB, [{"type": "deposit_outflow", "amount": 300, "deposit_type": "retail"}]
        )
        assert _total(liabs, "balance", "零售存款") == pytest.approx(500)
        assert _total(assets, "book_amount", "现金") == pytest.approx(700)
        assert "存款流失" in desc[0]

    @staticmethod
    def test_add_bond_funded_by_cash():
        assets, liabs, _, desc = apply_actions(
            _assets(),
            _liabs(),
            EMPTY_OB,
            [{"type": "add_bond", "amount": 200, "hqla_level": "2A", "remaining_days": 730}],
        )
        bond = assets[(assets["product_type"] == "债券投资") & (assets["hqla_level"] == "2A")]
        assert len(bond) == 1
        assert bond.iloc[0]["book_amount"] == pytest.approx(200)
        assert bond.iloc[0]["remaining_days"] == 730
        assert _total(assets, "book_amount", "现金") == pytest.approx(800)
        # 现金足额出资 → 不新增同业负债
        assert len(liabs[liabs["product_type"] == "同业负债"]) == 0
        assert "新增债券投资" in desc[0]

    @staticmethod
    def test_add_bond_shortfall_raises_interbank():
        """现金不足部分以新增同业负债补足（资金平衡）。"""
        assets, liabs, _, _ = apply_actions(
            _assets(), _liabs(), EMPTY_OB, [{"type": "add_bond", "amount": 1200, "hqla_level": "2A"}]
        )
        assert _total(assets, "book_amount", "现金") == 0
        new_ib = liabs[liabs["product_type"] == "同业负债"]
        assert len(new_ib) == 1
        assert new_ib.iloc[0]["balance"] == pytest.approx(200)

    @staticmethod
    def test_interbank_asset_maturity_becomes_cash():
        assets, _, _, desc = apply_actions(
            _assets(), _liabs(), EMPTY_OB, [{"type": "interbank_asset_maturity", "amount": 100}]
        )
        assert _total(assets, "book_amount", "同业资产") == pytest.approx(200)
        assert _total(assets, "book_amount", "现金") == pytest.approx(1100)
        assert "同业资产到期" in desc[0]

    @staticmethod
    def test_pledge_bond_marks_pledged():
        assets, _, _, desc = apply_actions(_assets(), _liabs(), EMPTY_OB, [{"type": "pledge_bond", "amount": 500}])
        bond = assets[assets["product_type"] == "债券投资"]
        assert bool(bond.iloc[0]["is_pledged"]) is True
        assert "债券质押" in desc[0]

    @staticmethod
    def test_unknown_action_rejected():
        with pytest.raises(ValueError, match="未知"):
            apply_actions(_assets(), _liabs(), EMPTY_OB, [{"type": "sell_asset", "amount": 1}])

    @staticmethod
    def test_original_ledgers_not_mutated():
        assets, liabs = _assets(), _liabs()
        apply_actions(assets, liabs, EMPTY_OB, [{"type": "deposit_outflow", "amount": 300, "deposit_type": "retail"}])
        assert _total(assets, "book_amount", "现金") == pytest.approx(1000)
        assert _total(liabs, "balance", "零售存款") == pytest.approx(800)


class TestRunWhatIf:
    """动作序列 → 指标前后对比"""

    @staticmethod
    def test_empty_actions_no_change(params):
        res = run_whatif(WhatIfInput(_assets(), _liabs(), EMPTY_OB, FX, params, actions=[]))
        assert res.action_descriptions == []
        for key in ("lcr", "nsfr", "liquidity_ratio", "match_ratio", "hqla_adequacy"):
            assert res.delta[key] == pytest.approx(0.0)
            assert res.before[key] == pytest.approx(res.after[key])

    @staticmethod
    def test_delta_equals_after_minus_before(params):
        res = run_whatif(
            WhatIfInput(
                _assets(),
                _liabs(),
                EMPTY_OB,
                FX,
                params,
                actions=[{"type": "deposit_outflow", "amount": 200, "deposit_type": "retail"}],
            )
        )
        assert len(res.action_descriptions) == 1
        for key, delta in res.delta.items():
            assert delta == pytest.approx(res.after[key] - res.before[key])

    @staticmethod
    def test_pledge_bond_reduces_lcr(params):
        """质押一级 HQLA 债券 500 → 分子恰好减 500、分母不变 → LCR 下降。"""
        before_metrics = compute_all_metrics(LedgerMetricInput(_assets(), _liabs(), EMPTY_OB, FX, params))
        res = run_whatif(
            WhatIfInput(_assets(), _liabs(), EMPTY_OB, FX, params, actions=[{"type": "pledge_bond", "amount": 500}])
        )
        assert res.metrics_after.lcr.hqla + 500 == pytest.approx(before_metrics.lcr.hqla)
        assert res.metrics_after.lcr.outflow == pytest.approx(before_metrics.lcr.outflow)
        assert res.metrics_after.lcr.inflow == pytest.approx(before_metrics.lcr.inflow)
        assert res.delta["lcr"] < 0
        assert res.after["lcr"] < res.before["lcr"]

    @staticmethod
    def test_unknown_action_raises(params):
        with pytest.raises(ValueError):
            run_whatif(WhatIfInput(_assets(), _liabs(), EMPTY_OB, FX, params, actions=[{"type": "bogus", "amount": 1}]))
