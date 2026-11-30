"""
压力测试引擎 (Stress Testing)
============================

模块 4：两类压力情景：

  1. 历史压力情景：使用风险因子时序中注入的压力窗口
     （股灾与流动性危机 / 汇率剧烈波动），计算窗口内组合市值变动、
     NII/EVE 变动与资本增幅；
  2. 假设情景：收益率曲线平移/陡峭/扁平化、汇率大幅贬值、股指暴跌、
     商品暴跌及重度混合情景（参数外置 YAML 可调）。

输出：组合市值变动 ΔMV、NII 变动、EVE 变动、市场风险资本增幅、
是否击穿限额。

⚠️ 重要声明：情景参数为教学示意假设；结果仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .call_inputs import StressTestInput
from .exposure import ExposureResult

logger = logging.getLogger(__name__)

SCENARIO_LABELS = {
    "rate_parallel_up": "利率平行上移 200bp",
    "rate_parallel_down": "利率平行下移 200bp",
    "curve_steepener": "曲线陡峭化",
    "curve_flattener": "曲线扁平化",
    "fx_devaluation": "汇率大幅贬值 20%",
    "equity_crash": "股指暴跌 30%",
    "commodity_crash": "商品暴跌 40%",
    "severe_combined": "重度混合情景",
}


@dataclass
class StressTestResult:
    """压力测试汇总结果"""

    scenarios: pd.DataFrame
    """全情景结果表（情景 / 类型 / ΔMV / ΔNII / ΔEVE / 资本增幅 / 击穿限额）"""
    worst_scenario: str
    """市值损失最大的情景"""
    worst_loss: float
    """最大市值损失（正数）"""
    n_breached: int
    """击穿限额的情景数"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回压力测试摘要。"""
        return {
            "n_scenarios": int(len(self.scenarios)),
            "worst_scenario": self.worst_scenario,
            "worst_loss": float(self.worst_loss),
            "n_breached": int(self.n_breached),
        }


def _rate_impact(positions: pd.DataFrame, fx_rates: dict[str, float], short_bp: float, long_bp: float) -> float:
    """利率冲击对市值的影响：ΔMV = −Σ 带符号市值 × 久期 × Δy。"""
    df = positions[positions["risk_category"] == "利率"].copy()
    if df.empty:
        return 0.0
    df["cny"] = df["market_value"] * df["currency"].map(lambda c: fx_rates.get(c, 1.0))
    df["signed"] = df["cny"] * df["direction"] * df["delta"]
    df["dy"] = df["factor"].map(lambda f: long_bp / 10000.0 if f == "RATE_5Y" else short_bp / 10000.0)
    return float(-(df["signed"] * df["duration"] * df["dy"]).sum())


def _category_impact(exposure: ExposureResult, category: str, shock: float) -> float:
    """某风险类别净敞口 × 冲击幅度。"""
    cat = exposure.by_category.set_index("risk_category")["net_exposure"]
    return float(cat.get(category, 0.0)) * shock


def run_stress_test(inp: StressTestInput) -> StressTestResult:
    """执行历史压力情景 + 假设情景压力测试。"""
    trading_positions = inp.trading_positions
    fx_rates = inp.fx_rates
    params = inp.params
    var_result = inp.var_result
    exposure = inp.exposure
    irrbb = inp.irrbb
    factor_returns = inp.factor_returns
    limits = params.limits
    var_limit = float(limits["var_limit"])
    var_today = var_result.var_today
    multiplier = var_result.multiplier

    rows: list[dict] = []

    # ---- 历史压力情景 ----
    if factor_returns is not None:
        windows = params.factor_simulation.get("stress_windows", [])
        pnl = var_result.pnl
        for win in windows:
            lo, hi = int(win["start"]), int(win["end"])
            window_pnl = pnl.iloc[lo: hi + 1]
            delta_mv = float(window_pnl.sum())
            # 利率因子窗口累计变动 → NII/EVE
            rate_bp = 0.0
            rate_factors = [f for f in factor_returns.columns if f.startswith("RATE_")]
            if rate_factors and hi > lo:
                rate_bp = float(factor_returns[rate_factors].iloc[lo: hi + 1].sum().mean() * 10000.0)
            gap_sum = float(irrbb.gap_table["gap"].sum())
            delta_nii = gap_sum * rate_bp / 10000.0
            weights = params.irrbb["eve_weights"]
            eve_weighted_gap = sum(
                float(irrbb.gap_table.loc[b, "gap"]) * float(w) for b, w in zip(params.bucket_names, weights)
            )
            delta_eve = eve_weighted_gap * rate_bp / 10000.0
            # 资本增幅：压力损失超出基期 VaR 部分 × 乘数（教学简化）
            stressed_var = max(var_today, abs(min(delta_mv, 0.0)))
            capital_increase = multiplier * max(stressed_var - var_today, 0.0)
            breached = bool(abs(min(delta_mv, 0.0)) > var_limit)
            rows.append(
                {
                    "scenario": win["name"],
                    "type": "历史情景",
                    "delta_mv": delta_mv,
                    "delta_nii": delta_nii,
                    "delta_eve": delta_eve,
                    "capital_increase": capital_increase,
                    "limit_breached": breached,
                }
            )

    # ---- 假设情景 ----
    for key, sc in params.stress_scenarios.items():
        short_bp = float(sc.get("rate_shock_bp", sc.get("rate_short_bp", 0.0)))
        long_bp = float(sc.get("rate_shock_bp", sc.get("rate_long_bp", 0.0)))
        delta_mv_rate = _rate_impact(trading_positions, fx_rates, short_bp, long_bp)
        delta_mv_fx = _category_impact(exposure, "汇率", float(sc.get("fx_shock", 0.0)))
        delta_mv_eq = _category_impact(exposure, "股票", float(sc.get("equity_shock", 0.0)))
        delta_mv_cmd = _category_impact(exposure, "商品", float(sc.get("commodity_shock", 0.0)))
        delta_mv = delta_mv_rate + delta_mv_fx + delta_mv_eq + delta_mv_cmd

        avg_bp = (short_bp + long_bp) / 2.0
        gap_sum = float(irrbb.gap_table["gap"].sum())
        weights = params.irrbb["eve_weights"]
        eve_weighted_gap = sum(
            float(irrbb.gap_table.loc[b, "gap"]) * float(w) for b, w in zip(params.bucket_names, weights)
        )
        delta_nii = gap_sum * avg_bp / 10000.0
        delta_eve = eve_weighted_gap * avg_bp / 10000.0

        stressed_var = max(var_today, abs(min(delta_mv, 0.0)))
        capital_increase = multiplier * max(stressed_var - var_today, 0.0)
        breached = bool(abs(min(delta_mv, 0.0)) > var_limit)
        rows.append(
            {
                "scenario": SCENARIO_LABELS.get(key, key),
                "type": "假设情景",
                "delta_mv": delta_mv,
                "delta_nii": delta_nii,
                "delta_eve": delta_eve,
                "capital_increase": capital_increase,
                "limit_breached": breached,
            }
        )

    scenarios = pd.DataFrame(rows)
    losses = scenarios["delta_mv"].clip(upper=0.0).abs()
    worst_idx = int(losses.idxmax()) if not scenarios.empty else None
    worst_scenario = str(scenarios.loc[worst_idx, "scenario"]) if worst_idx is not None else "—"
    worst_loss = float(losses.max()) if not scenarios.empty else 0.0

    logger.info("压力测试完成：%d 个情景，最不利 %s（损失 %.2f）", len(scenarios), worst_scenario, worst_loss)
    return StressTestResult(
        scenarios=scenarios,
        worst_scenario=worst_scenario,
        worst_loss=worst_loss,
        n_breached=int(scenarios["limit_breached"].sum()) if not scenarios.empty else 0,
        param_version=params.param_version,
    )
