"""债务风险评估单元测试共享 fixtures"""

import numpy as np
import pytest
from risk_engine.simulator import DebtSimulatorConfig, generate_debt_data


@pytest.fixture
def sample_debt_data():
    """生成小规模债务风险样本数据用于测试"""
    np.random.seed(42)
    n = 500

    cfg = DebtSimulatorConfig(n_samples=n, risk_ratio=0.2, seed=42)
    result = generate_debt_data(config=cfg)
    return result.data


@pytest.fixture
def feature_cols():
    """债务风险评估标准特征列表"""
    return [
        "debt_amount",
        "lgd",
        "ead",
        "maturity",
        "collateral_coverage",
        "seniority_level",
        "industry_risk",
        "issuer_rating",
        "covenant_strength",
        "interest_coverage",
        "debt_service_coverage",
    ]


@pytest.fixture
def sample_proba():
    """债务风险样本预测概率"""
    np.random.seed(42)
    n = 200
    # 生成有区分度的概率
    y = np.random.randint(0, 2, n)
    proba = np.where(
        y == 1,
        np.random.beta(3, 1.5, n),  # 高风险：偏高概率
        np.random.beta(1.5, 3, n),  # 低风险：偏低概率
    )
    return y, proba
