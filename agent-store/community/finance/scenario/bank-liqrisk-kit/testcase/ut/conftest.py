"""流动性风险计量单元测试共享 fixtures"""

import pytest
from liqrisk_engine import (
    LiqriskSimulationConfig,
    generate_liqrisk_data,
    load_params,
)


@pytest.fixture(scope="session")
def params():
    """监管折算系数参数集（引擎内置 config.yaml）"""
    return load_params()


@pytest.fixture(scope="session")
def sim_data():
    """小规模流动性风险模拟数据集（固定种子，可复现）"""
    cfg = LiqriskSimulationConfig(
        n_assets=60,
        n_liabs=48,
        n_ob=18,
        seed=42,
        asset_scale=1.0e10,
    )
    return generate_liqrisk_data(cfg)
