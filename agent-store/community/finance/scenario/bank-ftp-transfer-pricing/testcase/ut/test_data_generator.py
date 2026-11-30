"""FTP 模拟数据生成器单元测试"""

import os

import pandas as pd
from ftp_engine.data_generator import (
    FtpSimulationConfig,
    FtpSimulationResult,
    generate_ftp_data,
    save_to_csv,
)

DEPOSIT_COLS = [
    "cust_id",
    "biz_id",
    "cust_type",
    "deposit_type",
    "principal",
    "biz_start_date",
    "biz_maturity_date",
    "contract_rate",
    "customer_risk_level",
]
LOAN_COLS = [
    "cust_id",
    "biz_id",
    "cust_type",
    "loan_type",
    "principal",
    "biz_start_date",
    "biz_maturity_date",
    "contract_rate",
    "customer_risk_level",
    "collateral_flag",
    "repayment_type",
]


class TestFtpDataGenerator:
    """模拟数据生成测试"""

    @staticmethod
    def test_default_generation():
        result = generate_ftp_data()
        assert isinstance(result, FtpSimulationResult)
        assert len(result.deposits) == 300
        assert len(result.loans) == 250
        assert len(result.customers) == 200

    @staticmethod
    def test_deposit_fields():
        result = generate_ftp_data()
        for col in DEPOSIT_COLS:
            assert col in result.deposits.columns, f"缺少字段 {col}"

    @staticmethod
    def test_loan_fields():
        result = generate_ftp_data()
        for col in LOAN_COLS:
            assert col in result.loans.columns, f"缺少字段 {col}"

    @staticmethod
    def test_biz_id_unique():
        result = generate_ftp_data()
        assert result.deposits["biz_id"].nunique() == len(result.deposits)
        assert result.loans["biz_id"].nunique() == len(result.loans)

    @staticmethod
    def test_customers_shared_between_sides():
        """同一客户可同时拥有存款与贷款"""
        result = generate_ftp_data()
        deposit_cust = set(result.deposits["cust_id"])
        loan_cust = set(result.loans["cust_id"])
        assert len(deposit_cust & loan_cust) > 0

    @staticmethod
    def test_contract_rate_range():
        result = generate_ftp_data()
        assert result.deposits["contract_rate"].between(0.0, 0.08).all()
        assert result.loans["contract_rate"].between(0.01, 0.15).all()

    @staticmethod
    def test_risk_level_range():
        result = generate_ftp_data()
        assert set(result.deposits["customer_risk_level"].unique()).issubset({1, 2, 3, 4, 5})
        assert set(result.loans["customer_risk_level"].unique()).issubset({1, 2, 3, 4, 5})

    @staticmethod
    def test_risk_level_consistent_with_customers():
        """风险等级为客户级属性：存贷两端的风险应与客户主表一致"""
        result = generate_ftp_data()
        risk_by_cust = result.customers.set_index("cust_id")["customer_risk_level"]
        assert (result.deposits["customer_risk_level"] == result.deposits["cust_id"].map(risk_by_cust)).all()
        assert (result.loans["customer_risk_level"] == result.loans["cust_id"].map(risk_by_cust)).all()

    @staticmethod
    def test_deposit_type_valid():
        result = generate_ftp_data()
        valid = {"活期", "定期3M", "定期6M", "定期1Y", "定期3Y"}
        assert set(result.deposits["deposit_type"].unique()).issubset(valid)

    @staticmethod
    def test_loan_type_valid():
        result = generate_ftp_data()
        valid = {"流贷", "固贷", "项目贷"}
        assert set(result.loans["loan_type"].unique()).issubset(valid)

    @staticmethod
    def test_reproducibility():
        r1 = generate_ftp_data(FtpSimulationConfig(seed=42))
        r2 = generate_ftp_data(FtpSimulationConfig(seed=42))
        assert r1.deposits["principal"].sum() == r2.deposits["principal"].sum()
        assert r1.loans["contract_rate"].sum() == r2.loans["contract_rate"].sum()

    @staticmethod
    def test_principal_positive():
        result = generate_ftp_data()
        assert (result.deposits["principal"] > 0).all()
        assert (result.loans["principal"] > 0).all()

    @staticmethod
    def test_summary():
        result = generate_ftp_data()
        s = result.summary()
        assert s["n_deposits"] == len(result.deposits)
        assert s["n_loans"] == len(result.loans)
        assert "curve_tenors" in s

    @staticmethod
    def test_save_to_csv(tmp_path):
        result = generate_ftp_data(FtpSimulationConfig(n_deposits=20, n_loans=15))
        paths = save_to_csv(result, str(tmp_path))
        for name in ("customers", "deposits", "loans", "curve"):
            assert os.path.exists(paths[name])
        loaded = pd.read_csv(paths["deposits"])
        assert len(loaded) == 20
