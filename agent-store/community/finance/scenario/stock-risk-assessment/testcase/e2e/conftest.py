"""端到端测试配置"""

import sys
from pathlib import Path

import numpy as np
import pandas as pd
import pytest

# 将 agent/risk_engine 加入路径
_agent_path = Path(__file__).parent.parent.parent / "agent"
if str(_agent_path) not in sys.path:
    sys.path.append(str(_agent_path))

# 将 dryrun/backend 加入路径
_backend_path = Path(__file__).parent.parent.parent / "dryrun" / "backend"
if str(_backend_path) not in sys.path:
    sys.path.append(str(_backend_path))

TRADING_DAYS = 252


@pytest.fixture(scope="module")
def full_pipeline_data():
    """生成完整流水线使用的模拟数据"""
    np.random.seed(42)
    n_days = TRADING_DAYS
    n_stocks = 5

    dates = pd.date_range(end="2025-01-01", periods=n_days, freq="B")

    # 基准收益率
    bench_vol = 0.20 / np.sqrt(252)
    benchmark = pd.Series(
        np.random.randn(n_days) * bench_vol + 0.10 / 252,
        index=dates,
        name="benchmark",
    )

    # 个股收益率（含不同Beta/Alpha）
    true_betas = [0.8, 1.0, 1.2, 0.95, 1.3]
    true_alphas = [0.02, 0.03, 0.05, -0.01, 0.04]  # 年化

    stocks = {}
    for i, (beta, alpha) in enumerate(zip(true_betas, true_alphas)):
        idio_vol = np.random.uniform(0.10, 0.20) / np.sqrt(252)
        noise = np.random.randn(n_days) * idio_vol
        stocks[f"STOCK_{i + 1}"] = alpha / 252 + beta * benchmark.values + noise

    stock_returns = pd.DataFrame(stocks, index=dates)

    # 权重
    weights = pd.Series([0.3, 0.25, 0.2, 0.15, 0.1], index=stock_returns.columns)

    return {
        "stock_returns": stock_returns,
        "benchmark_returns": benchmark,
        "weights": weights,
        "true_betas": true_betas,
        "true_alphas": true_alphas,
    }


@pytest.fixture
def app_client():
    """Flask测试客户端"""
    from app import app

    app.config["TESTING"] = True
    with app.test_client() as client:
        yield client
