"""模拟数据生成模块测试（可复现 / 结构正确 / 资产负债平衡 / 校验 / 导出）"""

import os

import pandas as pd
import pytest
from liqrisk_engine import (
    LiqriskSimulationConfig,
    generate_liqrisk_data,
    save_to_csv,
    validate_data,
)
from liqrisk_engine.data_generator import FX_RATES
from liqrisk_engine.schemas import CURRENCIES


class TestConfig:
    """生成配置校验"""

    @staticmethod
    def test_too_few_assets_rejected():
        with pytest.raises(ValueError, match="n_assets"):
            LiqriskSimulationConfig(n_assets=5)

    @staticmethod
    def test_too_few_liabs_rejected():
        with pytest.raises(ValueError, match="n_liabs"):
            LiqriskSimulationConfig(n_liabs=3)


class TestGenerate:
    """数据生成"""

    @staticmethod
    def test_reproducible_with_same_seed():
        sim1 = generate_liqrisk_data(LiqriskSimulationConfig(n_assets=40, n_liabs=30, seed=7))
        sim2 = generate_liqrisk_data(LiqriskSimulationConfig(n_assets=40, n_liabs=30, seed=7))
        pd.testing.assert_frame_equal(sim1.assets, sim2.assets)
        pd.testing.assert_frame_equal(sim1.liabilities, sim2.liabilities)
        pd.testing.assert_frame_equal(sim1.off_balance, sim2.off_balance)

    @staticmethod
    def test_different_seed_differs():
        sim1 = generate_liqrisk_data(LiqriskSimulationConfig(n_assets=40, n_liabs=30, seed=1))
        sim2 = generate_liqrisk_data(LiqriskSimulationConfig(n_assets=40, n_liabs=30, seed=2))
        assert not sim1.assets["book_amount"].equals(sim2.assets["book_amount"])

    @staticmethod
    def test_row_counts(sim_data):
        assert len(sim_data.assets) == sim_data.config.n_assets
        assert len(sim_data.liabilities) == sim_data.config.n_liabs
        assert len(sim_data.off_balance) == sim_data.config.n_ob

    @staticmethod
    def test_balance_sheet_balanced(sim_data):
        """资产总额 ≈ 负债+权益总额（折 CNY）。"""
        fx = sim_data.fx_rates
        total_assets = float((sim_data.assets["book_amount"] * sim_data.assets["currency"].map(fx)).sum())
        total_liabs = float((sim_data.liabilities["balance"] * sim_data.liabilities["currency"].map(fx)).sum())
        assert abs(total_assets - total_liabs) / total_assets < 0.005

    @staticmethod
    def test_equity_about_8_percent(sim_data):
        fx = sim_data.fx_rates
        total_assets = float((sim_data.assets["book_amount"] * sim_data.assets["currency"].map(fx)).sum())
        equity = sim_data.liabilities[sim_data.liabilities["product_type"] == "权益"]
        assert len(equity) == 2
        equity_cny = float((equity["balance"] * equity["currency"].map(fx)).sum())
        assert equity_cny == pytest.approx(0.08 * total_assets, rel=1e-3)

    @staticmethod
    def test_field_domains(sim_data):
        assets = sim_data.assets
        assert (assets["book_amount"] > 0).all()
        assert (assets["remaining_days"] >= -1).all()
        assert set(assets["currency"].unique()).issubset(CURRENCIES)
        # 质押只出现在债券上
        assert set(assets[assets["is_pledged"]]["product_type"].unique()).issubset({"债券投资"})
        # 贷款与同业资产均为非 HQLA
        assert set(assets[assets["product_type"].isin(["贷款", "同业资产"])]["hqla_level"].unique()) == {"非HQLA"}
        # 到期日与剩余天数一致：-1 ↔ 空串
        assert ((assets["remaining_days"] < 0) == (assets["maturity_date"] == "")).all()

        liabs = sim_data.liabilities
        assert (liabs["balance"] > 0).all()
        assert set(liabs["currency"].unique()).issubset(CURRENCIES)

        ob = sim_data.off_balance
        assert (ob["amount"] > 0).all()
        assert set(ob["ob_type"].unique()).issubset({"不可撤销贷款承诺", "担保", "未使用授信额度"})

    @staticmethod
    def test_market_data_and_fx(sim_data):
        assert sim_data.fx_rates == FX_RATES
        items = set(sim_data.market_data["item"])
        assert {"FX_CNY", "FX_USD", "FX_EUR", "FX_HKD"} <= items
        assert {"BOND_DISCOUNT_2A", "BOND_DISCOUNT_2B"} <= items

    @staticmethod
    def test_summary(sim_data):
        s = sim_data.summary()
        assert s["n_assets"] == len(sim_data.assets)
        assert s["total_assets_cny"] > 0
        assert s["total_liabilities_cny"] > 0
        assert s["off_balance_notional_cny"] > 0
        assert set(s["currencies"]).issubset(CURRENCIES)


class TestValidateAndExport:
    """数据校验与 CSV 导出"""

    @staticmethod
    def test_validate_passes(sim_data):
        assert validate_data(sim_data) == []

    @staticmethod
    def test_save_to_csv(sim_data, tmp_path):
        paths = save_to_csv(sim_data, str(tmp_path))
        assert set(paths) == {"assets", "liabilities", "off_balance", "market_data"}
        for path in paths.values():
            assert os.path.exists(path)
        assert len(pd.read_csv(paths["assets"])) == len(sim_data.assets)
        assert len(pd.read_csv(paths["liabilities"])) == len(sim_data.liabilities)
