"""债务风险评估端到端测试共享 fixtures"""

import pytest


@pytest.fixture
def full_pipeline_data():
    """债务风险完整流水线使用的数据集"""
    from risk_engine.simulator import generate_custom_debt_data

    return generate_custom_debt_data(n_samples=500, risk_ratio=0.15, seed=99)
