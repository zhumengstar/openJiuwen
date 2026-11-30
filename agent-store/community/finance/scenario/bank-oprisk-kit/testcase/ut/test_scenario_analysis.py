"""情景分析（蒙特卡洛）测试"""

import numpy as np
import pandas as pd
from oprisk_engine import ScenarioConfig, run_scenario_analysis, simulate_scenario


class TestScenarioAnalysis:
    """情景分析测试"""

    @staticmethod
    def test_simulate_scenario_non_negative():
        rng = np.random.default_rng(42)
        config = ScenarioConfig(confidence_level=0.999, n_simulations=5000, seed=42)
        result = simulate_scenario(1.0, 12.0, 1.0, config, rng)
        assert result["el"] >= 0
        assert result["var"] >= result["el"] >= 0
        assert result["ul"] == result["var"] - result["el"]

    @staticmethod
    def test_run_scenario_analysis_structure(sim_data):
        result = run_scenario_analysis(
            sim_data.scenarios,
            config=ScenarioConfig(n_simulations=2000, seed=42),
        )
        assert len(result.scenarios) == len(sim_data.scenarios)
        assert result.total_expected_loss >= 0
        assert result.total_var >= result.total_expected_loss
        assert result.total_unexpected_loss == result.total_var - result.total_expected_loss

    @staticmethod
    def test_deterministic_seed():
        a = run_scenario_analysis(sim_data_for_seed(), config=ScenarioConfig(n_simulations=2000, seed=7))
        b = run_scenario_analysis(sim_data_for_seed(), config=ScenarioConfig(n_simulations=2000, seed=7))
        assert a.total_var == b.total_var


def sim_data_for_seed():
    """构造固定情景输入，避免依赖生成器随机性。"""
    return pd.DataFrame(
        [
            {
                "scenario_id": "S1",
                "name": "欺诈情景",
                "biz_line": "零售银行",
                "event_type": "内部欺诈",
                "frequency": 1.0,
                "severity_mu": 12.0,
                "severity_sigma": 1.0,
            },
            {
                "scenario_id": "S2",
                "name": "系统中断",
                "biz_line": "公司金融",
                "event_type": "业务中断和系统故障",
                "frequency": 0.5,
                "severity_mu": 11.0,
                "severity_sigma": 0.8,
            },
        ]
    )
