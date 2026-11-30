"""银行 FTP 单元测试共享 fixtures"""

import pandas as pd
import pytest
from ftp_engine import (
    FtpSimulationConfig,
    build_base_curve,
    generate_ftp_data,
)


@pytest.fixture
def base_curve():
    """基准收益率曲线"""
    return build_base_curve()


@pytest.fixture
def ftp_data():
    """小规模 FTP 模拟数据（含存款 / 贷款 / 曲线）"""
    cfg = FtpSimulationConfig(
        n_customers=60,
        n_deposits=80,
        n_loans=70,
        seed=42,
    )
    return generate_ftp_data(cfg)


@pytest.fixture
def deposit_row():
    """单笔存款业务记录（用于定价函数测试）"""
    return pd.Series(
        {
            "biz_id": "DEP_TEST",
            "cust_id": "CUST_00001",
            "deposit_type": "定期1Y",
            "principal": 1_000_000.0,
            "biz_start_date": pd.Timestamp("2023-01-01"),
            "biz_maturity_date": pd.Timestamp("2024-01-01"),  # 365 天 = 恰好 1 年
            "contract_rate": 0.0100,
            "customer_risk_level": 2,
        }
    )


@pytest.fixture
def amortizing_loan_row():
    """单笔分期还本贷款记录（用于现金流拆分法测试）"""
    return pd.Series(
        {
            "biz_id": "LOAN_TEST",
            "cust_id": "CUST_00001",
            "loan_type": "固贷",
            "principal": 1_000_000.0,
            "biz_start_date": pd.Timestamp("2024-01-01"),
            "biz_maturity_date": pd.Timestamp("2027-01-01"),  # 3 年
            "contract_rate": 0.0500,
            "collateral_flag": True,
            "customer_risk_level": 3,
            "repayment_type": "分期还本",
        }
    )
