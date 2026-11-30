"""模拟数据生成测试（配置校验 / 可复现 / 结构 / 校验 / CSV 导出 / 空表边界）"""

import os

import pandas as pd
import pytest
from mktrisk_engine import (
    MktriskSimulationConfig,
    MktriskSimulationResult,
    generate_mktrisk_data,
    save_to_csv,
    validate_data,
)
from mktrisk_engine.data_generator import FX_RATES
from mktrisk_engine.schemas import CURRENCIES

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


class TestConfig:
    """生成配置校验"""

    @staticmethod
    def test_too_few_trading_rejected():
        with pytest.raises(ValueError, match="n_trading"):
            MktriskSimulationConfig(n_trading=5)

    @staticmethod
    def test_too_few_banking_rejected():
        with pytest.raises(ValueError, match="n_banking"):
            MktriskSimulationConfig(n_banking=3)

    @staticmethod
    def test_default_values():
        cfg = MktriskSimulationConfig()
        assert cfg.n_trading == 90
        assert cfg.n_banking == 80
        assert cfg.seed == 42


class TestGenerate:
    """数据生成"""

    @staticmethod
    def test_reproducible_with_same_seed():
        cfg = MktriskSimulationConfig(n_trading=18, n_banking=14, seed=7)
        sim1 = generate_mktrisk_data(cfg)
        sim2 = generate_mktrisk_data(cfg)
        pd.testing.assert_frame_equal(sim1.trading_positions, sim2.trading_positions)
        pd.testing.assert_frame_equal(sim1.banking_positions, sim2.banking_positions)
        pd.testing.assert_frame_equal(sim1.factor_returns, sim2.factor_returns)

    @staticmethod
    def test_different_seed_differs():
        cfg1 = MktriskSimulationConfig(n_trading=18, n_banking=14, seed=1)
        cfg2 = MktriskSimulationConfig(n_trading=18, n_banking=14, seed=2)
        sim1 = generate_mktrisk_data(cfg1)
        sim2 = generate_mktrisk_data(cfg2)
        assert not sim1.trading_positions["market_value"].equals(sim2.trading_positions["market_value"])

    @staticmethod
    def test_row_counts(sim_data):
        assert len(sim_data.trading_positions) == sim_data.config.n_trading
        assert len(sim_data.banking_positions) == sim_data.config.n_banking
        assert len(sim_data.market_data) == len(FX_RATES)

    @staticmethod
    def test_field_domains(sim_data):
        trading = sim_data.trading_positions
        assert (trading["market_value"] > 0).all()
        assert (trading["notional"] > 0).all()
        assert (trading["remaining_days"] >= -1).all()
        assert (trading["delta"] > 0).all()
        assert set(trading["direction"].unique()) <= {1, -1}
        assert set(trading["currency"].unique()).issubset(CURRENCIES)
        assert set(trading["factor"].unique()).issubset(set(sim_data.factor_returns.columns))
        # 到期日与剩余天数一致：-1 ↔ 空串
        assert ((trading["remaining_days"] < 0) == (trading["maturity_date"] == "")).all()

        banking = sim_data.banking_positions
        assert (banking["balance"] > 0).all()
        assert (banking["repricing_days"] >= 0).all()
        assert set(banking["currency"].unique()).issubset(CURRENCIES)
        assert set(banking["direction"].unique()) <= {1, -1}
        assert set(banking["rate_type"].unique()) <= {"固定", "浮动"}

    @staticmethod
    def test_market_data_and_fx(sim_data):
        assert sim_data.fx_rates == FX_RATES
        items = set(sim_data.market_data["item"])
        assert {"FX_CNY", "FX_USD", "FX_EUR", "FX_HKD"} <= items

    @staticmethod
    def test_factor_timeseries_shape(sim_data):
        returns, levels = sim_data.factor_returns, sim_data.factor_levels
        assert len(returns) == len(levels) > 250
        assert list(returns.columns) == list(levels.columns)
        assert returns.shape[1] == len(sim_data.factor_returns.columns)

    @staticmethod
    def test_summary(sim_data):
        s = sim_data.summary()
        assert s["as_of_date"] == sim_data.config.as_of_date
        assert s["n_trading"] == len(sim_data.trading_positions)
        assert s["n_banking"] == len(sim_data.banking_positions)
        assert s["trading_mv_cny"] > 0
        assert s["banking_balance_cny"] > 0
        assert s["n_factor_days"] == len(sim_data.factor_returns)
        assert set(s["risk_factors"]) == set(sim_data.factor_returns.columns)

    @staticmethod
    def test_result_type_and_fx_property(sim_data):
        assert isinstance(sim_data, MktriskSimulationResult)
        assert sim_data.fx_rates["USD"] == pytest.approx(7.10)


class TestValidateAndExport:
    """数据校验与 CSV 导出"""

    @staticmethod
    def test_validate_passes(sim_data):
        assert validate_data(sim_data) == []

    @staticmethod
    def test_validate_detects_unknown_factor(sim_data):
        bad = MktriskSimulationResult(
            trading_positions=sim_data.trading_positions.copy(),
            banking_positions=sim_data.banking_positions.copy(),
            factor_returns=sim_data.factor_returns.copy(),
            factor_levels=sim_data.factor_levels.copy(),
            market_data=sim_data.market_data.copy(),
            config=sim_data.config,
        )
        bad.trading_positions.loc[bad.trading_positions.index[0], "factor"] = "UNKNOWN"
        issues = validate_data(bad)
        assert any("未知风险因子" in issue for issue in issues)

    @staticmethod
    def test_validate_negative_market_value_detected(sim_data):
        bad = MktriskSimulationResult(
            trading_positions=sim_data.trading_positions.copy(),
            banking_positions=sim_data.banking_positions.copy(),
            factor_returns=sim_data.factor_returns.copy(),
            factor_levels=sim_data.factor_levels.copy(),
            market_data=sim_data.market_data.copy(),
            config=sim_data.config,
        )
        bad.trading_positions.loc[bad.trading_positions.index[0], "market_value"] = -1.0
        issues = validate_data(bad)
        assert any("交易头寸" in issue for issue in issues)

    @staticmethod
    def test_validate_empty_ledgers_reports_non_positive_total():
        """空台账不应抛异常：仅报非正总额问题（pandas 空表边界）。"""
        empty_trading = pd.DataFrame(columns=TRADING_COLS).astype({"market_value": float, "notional": float})
        empty_banking = pd.DataFrame(columns=BANKING_COLS).astype({"balance": float})
        sim = MktriskSimulationResult(
            trading_positions=empty_trading,
            banking_positions=empty_banking,
            factor_returns=pd.DataFrame({"RATE_3M": [], "FX_USD": []}),
            factor_levels=pd.DataFrame({"RATE_3M": [], "FX_USD": []}),
            market_data=pd.DataFrame(columns=["item", "value"]),
            config=MktriskSimulationConfig(),
        )
        issues = validate_data(sim)
        assert any("交易账户总市值非正" in issue for issue in issues)
        assert any("银行账户总余额非正" in issue for issue in issues)

    @staticmethod
    def test_save_to_csv(sim_data, tmp_path):
        paths = save_to_csv(sim_data, str(tmp_path))
        assert set(paths) == {
            "trading_positions",
            "banking_positions",
            "factor_returns",
            "market_data",
        }
        for path in paths.values():
            assert os.path.exists(path) and os.path.getsize(path) > 0
        assert len(pd.read_csv(paths["trading_positions"])) == len(sim_data.trading_positions)
        assert len(pd.read_csv(paths["banking_positions"])) == len(sim_data.banking_positions)
        assert len(pd.read_csv(paths["factor_returns"])) == len(sim_data.factor_returns)
