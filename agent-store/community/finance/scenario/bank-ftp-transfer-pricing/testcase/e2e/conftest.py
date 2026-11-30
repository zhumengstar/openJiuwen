"""银行 FTP 端到端测试共享 fixtures"""

import pytest
from ftp_engine import (
    FtpSimulationConfig,
    generate_ftp_data,
)


@pytest.fixture
def full_pipeline_data():
    """FTP 完整流水线使用的小规模数据集"""
    return generate_ftp_data(FtpSimulationConfig(n_customers=60, n_deposits=80, n_loans=70, seed=99))
