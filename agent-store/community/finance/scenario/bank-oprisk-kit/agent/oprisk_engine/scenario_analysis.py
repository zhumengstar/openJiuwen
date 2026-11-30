"""
情景分析模块 (Scenario Analysis)
================================

操作风险计量四大工具之一。对「低频高损」的极端情景进行蒙特卡洛模拟，
估计情景损失分布，计算预期损失（EL）与非预期损失（UL）。

【模块能力】
  - 对每个情景：泊松频率 × 对数正态严重度 的复合损失分布（蒙特卡洛）
  - 计算 EL = E[S]、VaR_q、UL = VaR_q − EL
  - 情景间独立加总，得到组合情景损失

【方法说明】
    总损失 S = Σ_{i=1..N} X_i，N ~ Poisson(λ)，X_i ~ LogNormal(μ, σ)。
    通过 np.repeat + np.bincount 向量化实现复合泊松模拟，性能优于逐次循环。

⚠️ 教学简化：情景间假设相互独立，未考虑相关性调整；结果仅供学习演示。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class ScenarioConfig:
    """情景分析配置"""

    confidence_level: float = 0.999
    """置信水平（用于 VaR 分位数）"""
    n_simulations: int = 100000
    """蒙特卡洛模拟次数"""
    seed: int = 42
    """随机种子"""


@dataclass
class ScenarioResult:
    """单个情景的模拟结果"""

    scenario_id: str
    name: str
    frequency: float
    severity_mu: float
    severity_sigma: float
    expected_loss: float
    """预期损失 EL = E[S]"""
    value_at_risk: float
    """在险价值 VaR_q"""
    unexpected_loss: float
    """非预期损失 UL = VaR − EL"""


@dataclass
class ScenarioAnalysisResult:
    """情景分析汇总结果"""

    scenarios: list[ScenarioResult]
    """逐情景结果"""
    total_expected_loss: float
    """组合预期损失（情景独立加总）"""
    total_var: float
    """组合在险价值（独立加总）"""
    total_unexpected_loss: float
    """组合非预期损失"""

    def summary(self) -> dict:
        """返回情景分析摘要。"""
        return {
            "n_scenarios": len(self.scenarios),
            "total_expected_loss": float(self.total_expected_loss),
            "total_var": float(self.total_var),
            "total_unexpected_loss": float(self.total_unexpected_loss),
        }


def simulate_scenario(
    frequency: float,
    severity_mu: float,
    severity_sigma: float,
    config: ScenarioConfig,
    rng: np.random.Generator,
) -> dict[str, float]:
    """对单个情景执行蒙特卡洛模拟（复合泊松 + 对数正态）。"""
    # 每期事件数 N ~ Poisson(λ)
    n_events = rng.poisson(frequency, size=config.n_simulations)
    total_events = int(n_events.sum())

    if total_events == 0:
        return {"el": 0.0, "var": 0.0, "ul": 0.0}

    # 一次性抽样所有严重度，再用 np.repeat + np.bincount 分摊到各期
    severities = rng.lognormal(severity_mu, severity_sigma, size=total_events)
    indices = np.repeat(np.arange(config.n_simulations), n_events)
    totals = np.bincount(indices, weights=severities, minlength=config.n_simulations)

    el = float(totals.mean())
    var = float(np.quantile(totals, config.confidence_level))
    return {"el": el, "var": var, "ul": var - el}


def run_scenario_analysis(scenarios: pd.DataFrame, config: ScenarioConfig = None) -> ScenarioAnalysisResult:
    """执行情景分析（蒙特卡洛聚合）。

    参数:
        scenarios: 情景定义（含 scenario_id / name / frequency / severity_mu /
            severity_sigma 列）。
        config: 模拟配置。

    返回:
        ScenarioAnalysisResult: 逐情景 EL/VaR/UL 与组合损失。
    """
    config = config or ScenarioConfig()
    rng = np.random.default_rng(config.seed)

    results: list[ScenarioResult] = []
    for _, row in scenarios.iterrows():
        sim = simulate_scenario(
            float(row["frequency"]),
            float(row["severity_mu"]),
            float(row["severity_sigma"]),
            config,
            rng,
        )
        results.append(
            ScenarioResult(
                scenario_id=str(row["scenario_id"]),
                name=str(row["name"]),
                frequency=float(row["frequency"]),
                severity_mu=float(row["severity_mu"]),
                severity_sigma=float(row["severity_sigma"]),
                expected_loss=sim["el"],
                value_at_risk=sim["var"],
                unexpected_loss=sim["ul"],
            )
        )

    total_el = sum(r.expected_loss for r in results)
    total_var = sum(r.value_at_risk for r in results)
    total_ul = sum(r.unexpected_loss for r in results)

    logger.info(
        "情景分析完成：情景 %d 条，组合 EL %.2f / VaR %.2f / UL %.2f",
        len(results),
        total_el,
        total_var,
        total_ul,
    )
    return ScenarioAnalysisResult(
        scenarios=results,
        total_expected_loss=total_el,
        total_var=total_var,
        total_unexpected_loss=total_ul,
    )
