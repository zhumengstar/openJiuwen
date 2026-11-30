"""操作风险计量单元测试共享 fixtures"""

import pytest
from oprisk_engine import (
    OpriskSimulationConfig,
    generate_oprisk_data,
)


@pytest.fixture
def sim_data():
    """小规模操作风险模拟数据集（可复现）"""
    cfg = OpriskSimulationConfig(
        n_events=200,
        n_units=6,
        n_kris=20,
        n_scenarios=6,
        n_years=3,
        seed=42,
    )
    return generate_oprisk_data(cfg)


@pytest.fixture
def loss_event_row():
    """单笔损失事件记录（用于 schema 校验测试）"""
    return {
        "event_id": "EVT_TEST",
        "biz_line": "零售银行",
        "event_type": "内部欺诈",
        "loss_amount": 1_000_000.0,
        "recovery_amount": 100_000.0,
        "occurrence_date": "2023-01-01",
        "discovery_date": "2023-01-15",
        "description": "测试事件",
    }
