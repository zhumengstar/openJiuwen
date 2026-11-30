"""监管资本计量（基本指标法 + 新标准法）测试"""

import math

import pandas as pd
import pytest
from oprisk_engine import (
    TsaConfig,
    compute_bia,
    compute_bic,
    compute_ilm,
    compute_tsa,
)


def income_statement():
    """构造 3 年损益表（各科目逐年相同，便于手算）。"""
    return pd.DataFrame(
        [
            {
                "year": y,
                "interest_income": 100.0,
                "interest_expense": 60.0,
                "dividend_income": 10.0,
                "dividend_expense": 4.0,
                "fee_income": 20.0,
                "other_income": 8.0,
                "trading_pnl": 5.0,
                "banking_pnl": 3.0,
            }
            for y in (2021, 2022, 2023)
        ]
    )


class TestBia:
    """基本指标法测试"""

    @staticmethod
    def test_positive_only_average():
        # 正收入 [100, 120]，均值 110，资本 = 110 × 0.15 = 16.5
        result = compute_bia([100.0, 120.0, -50.0])
        assert result.capital == pytest.approx(16.5)
        assert result.positive_incomes == [100.0, 120.0]

    @staticmethod
    def test_all_negative_zero_capital():
        result = compute_bia([-10.0, -20.0, -5.0])
        assert result.capital == 0.0

    @staticmethod
    def test_custom_alpha():
        result = compute_bia([100.0, 100.0, 100.0], alpha=0.2)
        assert result.capital == pytest.approx(20.0)


class TestTsa:
    """新标准法测试"""

    @staticmethod
    def test_bic_buckets():
        config = TsaConfig()
        # 第一档：bi <= 10e8 → 12%
        assert compute_bic(5e8, config)["bic"] == pytest.approx(6e7)
        # 第二档：10e8×12% + (20e8-10e8)×15%
        assert compute_bic(20e8, config)["bic"] == pytest.approx(1.2e8 + 1.5e8)
        assert compute_bic(20e8, config)["bucket"].startswith("第二档")

    @staticmethod
    def test_ilm_boundaries():
        bic = 100.0
        # LC = BIC → ratio=1 → ln(e-1+1)=ln(e)=1
        assert compute_ilm(bic, bic) == pytest.approx(1.0)
        # LC = 0 → ratio=0 → ln(e-1)
        assert compute_ilm(0.0, bic) == pytest.approx(math.log(math.e - 1))
        # BIC = 0 → 返回 1（避免除零）
        assert compute_ilm(50.0, 0.0) == 1.0

    @staticmethod
    def test_tsa_component_decomposition():
        stmt = income_statement()
        annual_losses = [100.0, 200.0, 300.0]
        result = compute_tsa(stmt, annual_losses, config=TsaConfig())

        # BI = ILDC + SC + FC
        assert result.bi == pytest.approx(result.ildc + result.sc + result.fc)
        # ORC = BIC × ILM
        assert result.orc == pytest.approx(result.bic * result.ilm)
        # ILM 与分量一致
        assert result.ilm == pytest.approx(compute_ilm(result.lc, result.bic))

    @staticmethod
    def test_tsa_ildc_hand_computed():
        stmt = income_statement()
        result = compute_tsa(stmt, [0.0, 0.0, 0.0], config=TsaConfig())
        # II = 40（三年相同），|IĪ|=40 → min(40, 2.25%×40)=0.9
        # FD = 6 → min(6, 2.25%×6)=0.135
        # other_income = 8 → ILDC = 0.9 + 0.135 + 8 = 9.035
        assert result.ildc == pytest.approx(9.035)
        # SC = 3% × max(20, 1.5%×20) = 0.6
        assert result.sc == pytest.approx(0.6)
        # FC = 12% × (5+3) = 0.96
        assert result.fc == pytest.approx(0.96)
