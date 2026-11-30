"""
What-If 仿真模块 (What-If Simulation)
====================================

模拟头寸变动对市场风险指标的即时影响，用于**事前分析**：

  - add_position：新增头寸（指定风险类别 / 市值 / 方向 / 因子）
  - reduce_position：调减头寸（按 position_id 或按风险类别金额）

动作应用于头寸**副本**，重算敞口、VaR（历史模拟）、监管资本与限额状态，
输出前后对比与变化量。

⚠️ 重要声明：仿真为教学示意，结果仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .exposure import compute_exposures
from .limits import LimitsResult, monitor_limits
from .params import ParamSet
from .var import VarResult, compute_var

logger = logging.getLogger(__name__)

# 风险类别 → 默认风险因子
_CATEGORY_DEFAULT_FACTOR = {
    "利率": "RATE_5Y",
    "汇率": "FX_USD",
    "股票": "EQ_INDEX",
    "商品": "CMD_GOLD",
}

ACTION_LABELS = {
    "add_position": "新增头寸",
    "reduce_position": "调减头寸",
}


@dataclass
class WhatIfResult:
    """What-If 仿真结果"""

    action_descriptions: list[str]
    """动作描述列表"""
    before: dict
    """动作前指标 {var_10d, svaR, capital_im, exposure_*}"""
    after: dict
    """动作后指标"""
    delta: dict
    """变化量（动作后 − 动作前）"""
    limits_before: LimitsResult = None
    limits_after: LimitsResult = None

    def summary(self) -> dict:
        """返回仿真摘要。"""
        return {
            "actions": self.action_descriptions,
            "before": self.before,
            "after": self.after,
            "delta": self.delta,
        }


def _flat_metrics(var_result: VarResult, exposure) -> dict:
    """提取扁平指标值。"""
    exp = exposure.summary()
    return {
        "var_10d": var_result.var_today,
        "svaR": var_result.svar_today,
        "capital_im": var_result.capital,
        "exposure_interest_rate": exp["interest_rate"],
        "exposure_fx": exp["fx"],
        "exposure_equity": exp["equity"],
        "exposure_commodity": exp["commodity"],
    }


def apply_actions(
    trading_positions: pd.DataFrame,
    actions: list[dict],
) -> tuple[pd.DataFrame, list[str]]:
    """将 What-If 动作序列应用到头寸副本，返回调整后台账与动作描述。"""
    df = trading_positions.copy()
    descriptions: list[str] = []

    for action in actions:
        atype = action.get("type")
        amount = float(action.get("amount", 0.0))
        if amount <= 0:
            raise ValueError("What-If 动作 amount 必须为正数")

        if atype == "add_position":
            category = action.get("risk_category", "利率")
            if category not in _CATEGORY_DEFAULT_FACTOR:
                raise ValueError(f"未知风险类别: {category}")
            factor = action.get("factor", _CATEGORY_DEFAULT_FACTOR[category])
            direction = int(action.get("direction", 1))
            delta = float(action.get("delta", 1.0))
            duration = float(action.get("duration", 0.0))
            product = {"利率": "债券", "汇率": "外汇敞口", "股票": "股票", "商品": "商品"}[category]
            row = {
                "position_id": f"WA_{len(df):05d}",
                "account_type": "交易",
                "product_type": product,
                "risk_category": category,
                "currency": "CNY",
                "notional": amount,
                "market_value": amount,
                "duration": duration,
                "convexity": 0.0,
                "maturity_date": "",
                "remaining_days": int(action.get("remaining_days", 1825)),
                "factor": factor,
                "direction": direction,
                "delta": delta,
            }
            df = pd.concat([df, pd.DataFrame([row])], ignore_index=True)
            side = "多头" if direction > 0 else "空头"
            descriptions.append(f"{ACTION_LABELS[atype]} {category} {amount:,.0f} 元（{side}，因子 {factor}）")

        elif atype == "reduce_position":
            position_id = action.get("position_id")
            category = action.get("risk_category")
            if position_id:
                mask = df["position_id"] == position_id
                target = df.loc[mask, "market_value"].sum()
                if target <= 0:
                    raise ValueError(f"头寸不存在或市值非正: {position_id}")
                ratio = min(amount / target, 1.0)
                df.loc[mask, "market_value"] = df.loc[mask, "market_value"] * (1 - ratio)
                df.loc[mask, "notional"] = df.loc[mask, "notional"] * (1 - ratio)
                descriptions.append(f"{ACTION_LABELS[atype]} {position_id} {amount:,.0f} 元（比例 {ratio:.0%}）")
            elif category:
                mask = df["risk_category"] == category
                target = df.loc[mask, "market_value"].sum()
                if target <= 0:
                    raise ValueError(f"该风险类别无头寸: {category}")
                ratio = min(amount / target, 1.0)
                df.loc[mask, "market_value"] = df.loc[mask, "market_value"] * (1 - ratio)
                df.loc[mask, "notional"] = df.loc[mask, "notional"] * (1 - ratio)
                descriptions.append(f"{ACTION_LABELS[atype]} {category} {amount:,.0f} 元（比例 {ratio:.0%}）")
            else:
                raise ValueError("reduce_position 需提供 position_id 或 risk_category")
        else:
            raise ValueError(f"未知 What-If 动作类型: {atype}")

    df = df[df["market_value"] > 1e-6].reset_index(drop=True)
    return df, descriptions


def run_whatif(
    trading_positions: pd.DataFrame,
    factor_returns: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
    actions: list[dict],
) -> WhatIfResult:
    """执行 What-If 仿真：应用动作序列并重算指标，返回前后对比。"""
    before_exp = compute_exposures(trading_positions, fx_rates, params)
    before_var = compute_var(trading_positions, factor_returns, fx_rates, params)
    before_limits = monitor_limits(before_var, before_exp, params)

    new_positions, descriptions = apply_actions(trading_positions, actions)
    after_exp = compute_exposures(new_positions, fx_rates, params)
    after_var = compute_var(new_positions, factor_returns, fx_rates, params)
    after_limits = monitor_limits(after_var, after_exp, params)

    before_flat = _flat_metrics(before_var, before_exp)
    after_flat = _flat_metrics(after_var, after_exp)
    delta = {k: after_flat[k] - before_flat[k] for k in before_flat}

    logger.info(
        "What-If 仿真完成：%d 个动作，VaR %.2f → %.2f", len(actions), before_flat["var_10d"], after_flat["var_10d"]
    )
    return WhatIfResult(
        action_descriptions=descriptions,
        before=before_flat,
        after=after_flat,
        delta=delta,
        limits_before=before_limits,
        limits_after=after_limits,
    )
