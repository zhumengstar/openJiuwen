"""
风险价值 VaR 与压力风险价值 sVaR 计算模块
=========================================

模块 2：市场风险核心计量，支持三类主流方法：

  1. 参数法（方差-协方差）：风险因子正态假设，协方差矩阵计算组合方差；
     置信水平 99%、持有期 10 天（监管标准），1d→10d 采用 √10 平方根缩放
     （平方根缩放仅适用于参数法）；
  2. 历史模拟法：全部头寸按历史风险因子收益重定价得到损益分布，取分位数；
     10 天持有期**直接使用 10 日滚动累计损益**（不做平方根缩放）；
  3. 蒙特卡洛模拟：多元正态采样大量情景，组合损益分布取分位数。

【sVaR】自动选取对组合造成**显著损失**的历史压力区间
（滚动窗口累计损失最大者），在区间样本上运行历史模拟得到压力下 VaR。

【监管资本（内部模型法，教学简化）】
    资本 = m × max(VaR均值, VaR当日) + m × max(sVaR均值, sVaR当日)
    均值为近 60 个交易日均值，m 为资本乘数（示意 3.0）。

⚠️ 重要声明：VaR 模型存在模型风险；本模块全部基于模拟数据，
仅供学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

from .call_inputs import VarMonteCarloInput
from .params import ParamSet

logger = logging.getLogger(__name__)

Z_99 = 2.3263  # 标准正态 99% 分位数


# ---------------------------------------------------------------------------
# 组合映射
# ---------------------------------------------------------------------------
def portfolio_weights(trading_positions: pd.DataFrame, fx_rates: dict[str, float]) -> pd.Series:
    """交易账户头寸 → 风险因子敞口权重（折 CNY，含方向与 delta）。"""
    df = trading_positions.copy()
    df["cny_value"] = df["market_value"] * df["currency"].map(lambda c: fx_rates.get(c, 1.0))
    df["signed"] = df["cny_value"] * df["direction"] * df["delta"]
    return df.groupby("factor")["signed"].sum()


def portfolio_pnl(factor_returns: pd.DataFrame, weights: pd.Series) -> pd.Series:
    """线性重定价：日损益 = Σ 因子敞口 × 因子日收益。"""
    factors = [f for f in weights.index if f in factor_returns.columns]
    return factor_returns[factors].dot(weights[factors])


# ---------------------------------------------------------------------------
# 三种 VaR 方法
# ---------------------------------------------------------------------------
def var_parametric(
    factor_returns: pd.DataFrame, weights: pd.Series, confidence: float, history_window: int
) -> dict[str, float]:
    """参数法（方差-协方差）VaR：返回 1d / 10d（√10 缩放）。"""
    from scipy.stats import norm

    recent = factor_returns.iloc[-history_window:]
    cov = recent.cov().loc[weights.index, weights.index]
    sigma = float(np.sqrt(weights @ cov @ weights))
    z = float(norm.ppf(confidence))
    var_1d = z * sigma
    return {"var_1d": var_1d, "var_10d": var_1d * np.sqrt(10)}


def var_historical(pnl: pd.Series, confidence: float, holding_days: int) -> dict[str, float]:
    """历史模拟法 VaR：1d 用日损益分位数；10d 直接用 10 日滚动累计损益。"""
    q = 1 - confidence
    var_1d = float(-pnl.quantile(q))
    pnl_h = pnl.rolling(holding_days).sum().dropna()
    var_h = float(-pnl_h.quantile(q)) if len(pnl_h) else var_1d * np.sqrt(holding_days)
    return {"var_1d": var_1d, "var_10d": var_h}


def var_montecarlo(inp: VarMonteCarloInput) -> dict[str, float]:
    """蒙特卡洛模拟 VaR：多元正态采样 → 组合损益分布 → 分位数。"""
    factor_returns = inp.factor_returns
    weights = inp.weights
    confidence = inp.confidence
    history_window = inp.history_window
    n_simulations = inp.n_simulations
    seed = inp.seed
    recent = factor_returns.iloc[-history_window:]
    mean = recent.mean().loc[weights.index]
    cov = recent.cov().loc[weights.index, weights.index]
    rng = np.random.default_rng(seed)
    samples = rng.multivariate_normal(mean.to_numpy(), cov.to_numpy(), size=n_simulations)
    sim_pnl = samples @ weights.to_numpy()
    q = 1 - confidence
    var_1d = float(-np.quantile(sim_pnl, q))
    return {"var_1d": var_1d, "var_10d": var_1d * np.sqrt(10)}


# ---------------------------------------------------------------------------
# sVaR 与监管资本
# ---------------------------------------------------------------------------
def select_stress_window(pnl: pd.Series, window: int) -> tuple[int, int]:
    """自动选取对组合损失最大的历史压力区间（滚动累计损失最大窗口）。"""
    rolling_loss = pnl.rolling(window).sum()
    if not rolling_loss.notna().any():
        end_pos = len(pnl) - 1
    else:
        end_pos = int(np.nanargmin(rolling_loss.to_numpy()))
    start_pos = max(end_pos - window + 1, 0)
    return start_pos, end_pos


def compute_var(
    trading_positions: pd.DataFrame,
    factor_returns: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
) -> "VarResult":
    """计算三方法 VaR、sVaR、损益分布与内部模型法监管资本。"""
    var_cfg = params.var
    capital_cfg = params.capital
    confidence = float(var_cfg["confidence"])
    holding = int(var_cfg["holding_days"])
    window = int(var_cfg["history_window"])
    n_sims = int(var_cfg["mc_n_simulations"])
    seed = int(var_cfg["mc_seed"])
    svar_window = int(var_cfg["svaR_window"])
    multiplier = float(capital_cfg["multiplier"])
    avg_window = int(capital_cfg["avg_window"])

    weights = portfolio_weights(trading_positions, fx_rates)
    pnl = portfolio_pnl(factor_returns, weights)

    parametric = var_parametric(factor_returns, weights, confidence, window)
    historical = var_historical(pnl, confidence, holding)
    montecarlo = var_montecarlo(VarMonteCarloInput(factor_returns, weights, confidence, window, n_sims, seed))

    # 监管口径采用历史模拟法结果（内部模型法常见选择）
    var_today = historical["var_10d"]

    # VaR 时序（10 日滚动历史模拟，用于均值与回测基准）
    q = 1 - confidence
    pnl_10d = pnl.rolling(holding).sum()
    var_series = -(pnl_10d.rolling(window).quantile(q))
    var_avg = float(var_series.dropna().iloc[-avg_window:].mean())

    # sVaR：自动选压力窗口 → 区间内历史模拟
    start, end = select_stress_window(pnl, svar_window)
    stress_pnl = pnl.iloc[start: end + 1]
    svar_today = float(-stress_pnl.quantile(q)) * np.sqrt(holding)
    # sVaR 均值：各滚动压力窗口 VaR 的近期均值（教学简化：按 60 天窗口滚动取均值）
    stress_var_series = -(pnl.rolling(svar_window).quantile(q)) * np.sqrt(holding)
    svar_avg = float(stress_var_series.dropna().iloc[-avg_window:].mean())

    capital = multiplier * max(var_avg, var_today) + multiplier * max(svar_avg, svar_today)

    logger.info(
        "VaR 计量完成：历史模拟 10d-VaR=%.2f / sVaR=%.2f / 资本=%.2f（元）",
        var_today,
        svar_today,
        capital,
    )
    return VarResult(
        weights=weights,
        pnl=pnl,
        parametric=parametric,
        historical=historical,
        montecarlo=montecarlo,
        confidence=confidence,
        holding_days=holding,
        var_series=var_series,
        var_today=var_today,
        var_avg=var_avg,
        stress_window=(start, end),
        stress_pnl=stress_pnl,
        svar_today=svar_today,
        svar_avg=svar_avg,
        capital=capital,
        multiplier=multiplier,
        avg_window=avg_window,
        param_version=params.param_version,
    )


@dataclass
class VarResult:
    """VaR / sVaR / 监管资本计量结果"""

    weights: pd.Series
    """风险因子敞口权重（折 CNY）"""
    pnl: pd.Series
    """组合日损益时序"""
    parametric: dict[str, float]
    """参数法 {var_1d, var_10d}"""
    historical: dict[str, float]
    """历史模拟法 {var_1d, var_10d}"""
    montecarlo: dict[str, float]
    """蒙特卡洛法 {var_1d, var_10d}"""
    confidence: float
    holding_days: int
    var_series: pd.Series
    """10d-VaR 时序（滚动历史模拟）"""
    var_today: float
    """当日 10d-VaR（监管口径=历史模拟）"""
    var_avg: float
    """近 60 日 10d-VaR 均值"""
    stress_window: tuple[int, int]
    """sVaR 压力区间位置 [start, end]"""
    stress_pnl: pd.Series
    """压力区间内日损益"""
    svar_today: float
    """当日 sVaR"""
    svar_avg: float
    """sVaR 近期均值"""
    capital: float
    """市场风险资本（内部模型法）"""
    multiplier: float
    avg_window: int
    param_version: str = ""

    def summary(self) -> dict:
        """返回 VaR 摘要。"""
        return {
            "confidence": float(self.confidence),
            "holding_days": int(self.holding_days),
            "parametric_var_10d": float(self.parametric["var_10d"]),
            "historical_var_10d": float(self.historical["var_10d"]),
            "montecarlo_var_10d": float(self.montecarlo["var_10d"]),
            "var_today": float(self.var_today),
            "var_avg": float(self.var_avg),
            "svar_today": float(self.svar_today),
            "svar_avg": float(self.svar_avg),
            "stress_window": list(self.stress_window),
            "capital": float(self.capital),
            "multiplier": float(self.multiplier),
        }
