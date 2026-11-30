"""市场风险计量引擎单元测试共享 fixtures"""

import copy
import os
import sys

import pytest

# 允许在任意工作目录下运行（追加到 sys.path 尾部，不做前插）
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
AGENT_DIR = os.path.join(ROOT, "agent")
if AGENT_DIR not in sys.path:
    sys.path.append(AGENT_DIR)

from mktrisk_engine import (  # noqa: E402
    MktriskSimulationConfig,
    generate_mktrisk_data,
    load_params,
)


@pytest.fixture(scope="session")
def params():
    """默认监管/模型参数集（引擎内置 config.yaml）"""
    return load_params()


@pytest.fixture(scope="session")
def params_small():
    """小窗口参数副本：缩短协方差/均值窗口与 MC 次数，供手工小台账测试提速。"""
    p = copy.deepcopy(load_params())
    p.var.update(history_window=20, mc_n_simulations=2000, mc_seed=7, svaR_window=10)
    p.capital["avg_window"] = 5
    return p


@pytest.fixture(scope="session")
def sim_data():
    """小规模市场风险模拟数据集（固定种子，可复现）"""
    cfg = MktriskSimulationConfig(n_trading=25, n_banking=20, seed=42)
    return generate_mktrisk_data(cfg)
