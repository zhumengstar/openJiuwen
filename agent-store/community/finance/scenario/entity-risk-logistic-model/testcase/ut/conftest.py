"""单元测试共享 fixtures"""

import numpy as np
import pandas as pd
import pytest


@pytest.fixture
def sample_entity_data():
    """生成小规模样本数据用于测试"""
    np.random.seed(42)
    n = 500

    data = pd.DataFrame(
        {
            "entity_id": [f"DEMO_CUST_{i + 1:06d}" for i in range(n)],
            "asset_liability_ratio": np.clip(np.random.normal(0.55, 0.2, n), 0.01, 1.5),
            "current_ratio": np.clip(np.random.normal(1.5, 0.8, n), 0.05, 5.0),
            "net_profit_growth": np.clip(np.random.normal(0.08, 0.25, n), -1.0, 1.0),
            "cashflow_coverage": np.clip(np.random.normal(1.2, 0.6, n), 0.0, 5.0),
            "short_term_debt": np.clip(np.random.lognormal(1.5, 0.5, n), 0.1, 30),
            "interest_bearing_debt_ratio": np.clip(np.random.normal(0.4, 0.18, n), 0.0, 1.0),
            "external_guarantee": np.clip(np.random.lognormal(0.3, 0.8, n), 0.0, 15),
            "revenue_volatility": np.clip(np.random.lognormal(-2.0, 0.6, n), 0.01, 1.0),
            "negative_announcements": np.clip(np.random.poisson(2, n), 0, 20).astype(float),
            "equity_pledge_ratio": np.clip(np.random.beta(1.5, 5.0, n), 0.0, 1.0),
            "observation_date": pd.date_range(start="2022-01-01", periods=n, freq="D"),
        }
    )

    # 生成风险标签
    risk_score = np.zeros(n)
    risk_score += (data["asset_liability_ratio"] - 0.55) / 0.2 * 1.5
    risk_score += (data["negative_announcements"] - 2) / 2.5 * 1.8
    risk_score -= (data["current_ratio"] - 1.5) / 0.8 * 1.3
    risk_score -= (data["net_profit_growth"] - 0.08) / 0.25 * 1.5
    risk_score -= (data["cashflow_coverage"] - 1.2) / 0.6 * 1.6

    prob = 1.0 / (1.0 + np.exp(-risk_score / risk_score.std()))
    data["is_risk"] = (np.random.random(n) < prob).astype(int)

    return data


@pytest.fixture
def feature_cols():
    """标准特征列表"""
    return [
        "asset_liability_ratio",
        "current_ratio",
        "net_profit_growth",
        "cashflow_coverage",
        "short_term_debt",
        "interest_bearing_debt_ratio",
        "external_guarantee",
        "revenue_volatility",
        "negative_announcements",
        "equity_pledge_ratio",
    ]


@pytest.fixture
def sample_proba():
    """样本预测概率"""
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
