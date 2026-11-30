"""单元测试配置 - 无需网络/数据源"""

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


@pytest.fixture
def sample_benchmark_returns():
    """生成模拟基准收益率序列（252个交易日）"""
    np.random.seed(42)
    dates = pd.date_range(end="2025-01-01", periods=TRADING_DAYS, freq="B")
    daily_vol = 0.20 / np.sqrt(TRADING_DAYS)
    returns = np.random.randn(TRADING_DAYS) * daily_vol + 0.10 / TRADING_DAYS
    return pd.Series(returns, index=dates, name="benchmark")


@pytest.fixture
def sample_portfolio_returns(sample_benchmark_returns):
    """基于CAPM生成模拟组合收益率序列"""
    np.random.seed(123)
    n = len(sample_benchmark_returns)
    beta = 1.1
    alpha_daily = 0.03 / TRADING_DAYS  # 年化3% Alpha
    idio_vol = 0.10 / np.sqrt(TRADING_DAYS)
    noise = np.random.randn(n) * idio_vol
    returns = alpha_daily + beta * sample_benchmark_returns.values + noise
    return pd.Series(returns, index=sample_benchmark_returns.index, name="portfolio")


@pytest.fixture
def sample_stock_returns():
    """生成多只股票的模拟收益率"""
    np.random.seed(456)
    dates = pd.date_range(end="2025-01-01", periods=TRADING_DAYS, freq="B")
    stocks = {}
    benchmark = np.random.randn(TRADING_DAYS) * 0.20 / np.sqrt(TRADING_DAYS)
    for i, (beta, alpha) in enumerate([(0.8, 0.01), (1.0, 0.02), (1.2, 0.03), (0.9, -0.01), (1.3, 0.04)]):
        noise = np.random.randn(TRADING_DAYS) * 0.15 / np.sqrt(TRADING_DAYS)
        stocks[f"STOCK_{i + 1}"] = alpha / TRADING_DAYS + beta * benchmark + noise
    return pd.DataFrame(stocks, index=dates)


@pytest.fixture
def sample_weights():
    """生成样本权重"""
    return pd.Series({"STOCK_1": 0.3, "STOCK_2": 0.25, "STOCK_3": 0.2, "STOCK_4": 0.15, "STOCK_5": 0.1})
