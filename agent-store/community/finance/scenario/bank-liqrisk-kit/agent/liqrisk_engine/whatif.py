"""
What-If 仿真模块 (What-If Simulation)
====================================

模拟业务变动对流动性监管指标的即时影响，用于**事前分析**：

  - add_bond：新增债券投资（指定 HQLA 分级/期限，现金或同业融资出资）
  - deposit_outflow：存款流失（零售/对公）
  - interbank_asset_maturity：同业资产到期收回
  - new_loan：新增贷款投放
  - pledge_bond：债券质押（HQLA 减少）

每个动作调整台账副本后重算全套指标，输出前后对比与变化量。

⚠️ 重要声明：仿真为教学示意（资金平衡采用简化假设），结果仅供
学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .ledger_input import LedgerMetricInput, WhatIfInput
from .ratios import MetricsResult, compute_all_metrics

logger = logging.getLogger(__name__)

ACTION_LABELS = {
    "add_bond": "新增债券投资",
    "deposit_outflow": "存款流失",
    "interbank_asset_maturity": "同业资产到期",
    "new_loan": "新增贷款投放",
    "pledge_bond": "债券质押",
}


@dataclass
class WhatIfResult:
    """What-If 仿真结果"""

    action_descriptions: list[str]
    """动作描述列表"""
    before: dict
    """动作前指标 {lcr, nsfr, liquidity_ratio, match_ratio, hqla_adequacy}"""
    after: dict
    """动作后指标"""
    delta: dict
    """变化量（动作后 − 动作前）"""
    metrics_after: MetricsResult = None
    """动作后全指标结果（含告警）"""

    def summary(self) -> dict:
        """返回仿真摘要。"""
        return {
            "actions": self.action_descriptions,
            "before": self.before,
            "after": self.after,
            "delta": self.delta,
        }


def _extract_metrics(metrics: MetricsResult) -> dict:
    """从全指标结果提取扁平指标值。"""
    return {
        "lcr": metrics.lcr.lcr,
        "nsfr": metrics.nsfr.nsfr,
        "liquidity_ratio": metrics.liquidity_ratio.value,
        "match_ratio": metrics.match_ratio.value,
        "hqla_adequacy": metrics.hqla_adequacy.value,
    }


def _consume(df: pd.DataFrame, mask: pd.Series, col: str, amount: float) -> pd.DataFrame:
    """从满足 mask 的行中按序消耗 amount（金额置零的行删除）。"""
    df = df.copy()
    remaining = float(amount)
    for idx in df[mask].index:
        if remaining <= 0:
            break
        take = min(float(df.at[idx, col]), remaining)
        df.at[idx, col] = float(df.at[idx, col]) - take
        remaining -= take
    return df[df[col] > 1e-6].reset_index(drop=True)


def _add_asset_row(df: pd.DataFrame, **fields) -> pd.DataFrame:
    """向资产台账追加一行。"""
    row = {
        "asset_id": f"WA_{len(df):05d}",
        "product_type": fields["product_type"],
        "book_amount": float(fields["amount"]),
        "maturity_date": "",
        "remaining_days": int(fields.get("remaining_days", -1)),
        "is_pledged": bool(fields.get("is_pledged", False)),
        "hqla_level": fields.get("hqla_level", "非HQLA"),
        "currency": fields.get("currency", "CNY"),
        "counterparty": fields.get("counterparty", "对公"),
    }
    return pd.concat([df, pd.DataFrame([row])], ignore_index=True)


def _add_liab_row(df: pd.DataFrame, **fields) -> pd.DataFrame:
    """向负债台账追加一行。"""
    row = {
        "liab_id": f"WL_{len(df):05d}",
        "product_type": fields["product_type"],
        "balance": float(fields["amount"]),
        "maturity_date": "",
        "remaining_days": int(fields.get("remaining_days", -1)),
        "is_stable": False,
        "currency": fields.get("currency", "CNY"),
        "counterparty": fields.get("counterparty", "金融机构"),
    }
    return pd.concat([df, pd.DataFrame([row])], ignore_index=True)


def _fund_with_cash(
    assets: pd.DataFrame, liabilities: pd.DataFrame, amount: float, fund_remaining_days: int
) -> tuple[pd.DataFrame, pd.DataFrame]:
    """现金出资；现金不足部分以新增同业负债补足（教学简化资金平衡）。"""
    cash = assets[assets["product_type"] == "现金"]
    cash_total = float(cash["book_amount"].sum())
    assets = _consume(assets, assets["product_type"] == "现金", "book_amount", amount)
    shortfall = max(amount - cash_total, 0.0)
    if shortfall > 1e-6:
        liabilities = _add_liab_row(
            liabilities,
            product_type="同业负债",
            amount=shortfall,
            remaining_days=fund_remaining_days,
        )
    return assets, liabilities


def apply_actions(
    assets: pd.DataFrame,
    liabilities: pd.DataFrame,
    off_balance: pd.DataFrame,
    actions: list[dict],
) -> tuple[pd.DataFrame, pd.DataFrame, pd.DataFrame, list[str]]:
    """将 What-If 动作序列应用到台账副本，返回调整后台账与动作描述。"""
    assets, liabilities, ob = assets.copy(), liabilities.copy(), off_balance.copy()
    descriptions: list[str] = []

    for action in actions:
        atype = action.get("type")
        amount = float(action.get("amount", 0.0))
        if atype == "add_bond":
            level = action.get("hqla_level", "2A")
            days = int(action.get("remaining_days", 365))
            assets, liabilities = _fund_with_cash(assets, liabilities, amount, days)
            assets = _add_asset_row(
                assets,
                product_type="债券投资",
                amount=amount,
                remaining_days=days,
                hqla_level=level,
                counterparty="金融机构",
            )
            descriptions.append(f"{ACTION_LABELS[atype]} {amount:,.0f} 元（{level}，{days} 天）")

        elif atype == "deposit_outflow":
            dtype = action.get("deposit_type", "retail")
            ptype = "零售存款" if dtype == "retail" else "对公存款"
            mask = liabilities["product_type"] == ptype
            liabilities = _consume(liabilities, mask, "balance", amount)
            assets = _consume(assets, assets["product_type"] == "现金", "book_amount", amount)
            descriptions.append(f"{ACTION_LABELS[atype]} {amount:,.0f} 元（{ptype}）")

        elif atype == "interbank_asset_maturity":
            mask = assets["product_type"] == "同业资产"
            order = assets[mask].sort_values("remaining_days").index
            remaining = amount
            for idx in order:
                if remaining <= 0:
                    break
                take = min(float(assets.at[idx, "book_amount"]), remaining)
                assets.at[idx, "book_amount"] = float(assets.at[idx, "book_amount"]) - take
                remaining -= take
            assets = assets[assets["book_amount"] > 1e-6].reset_index(drop=True)
            assets = _add_asset_row(assets, product_type="现金", amount=amount)
            descriptions.append(f"{ACTION_LABELS[atype]} {amount:,.0f} 元")

        elif atype == "new_loan":
            days = int(action.get("remaining_days", 365))
            counterparty = action.get("counterparty", "对公")
            assets, liabilities = _fund_with_cash(assets, liabilities, amount, days)
            assets = _add_asset_row(
                assets,
                product_type="贷款",
                amount=amount,
                remaining_days=days,
                counterparty=counterparty,
            )
            descriptions.append(f"{ACTION_LABELS[atype]} {amount:,.0f} 元（{counterparty}，{days} 天）")

        elif atype == "pledge_bond":
            mask = (assets["product_type"] == "债券投资") & (~assets["is_pledged"]) & (assets["hqla_level"] != "非HQLA")
            remaining = amount
            for idx in assets[mask].index:
                if remaining <= 0:
                    break
                assets.at[idx, "is_pledged"] = True
                remaining -= float(assets.at[idx, "book_amount"])
            descriptions.append(f"{ACTION_LABELS[atype]} {amount:,.0f} 元")

        else:
            raise ValueError(f"未知 What-If 动作类型: {atype}")

    return assets, liabilities, ob, descriptions


def run_whatif(inp: WhatIfInput) -> WhatIfResult:
    """执行 What-If 仿真：应用动作序列并重算指标，返回前后对比。

    参数:
        assets / liabilities / off_balance: 基期台账。
        fx_rates: 汇率表。
        params: 监管参数集。
        actions: 动作列表，如 [{"type": "deposit_outflow", "amount": 1e8,
            "deposit_type": "retail"}]。

    返回:
        WhatIfResult: 前后指标对比。
    """
    assets = inp.assets
    liabilities = inp.liabilities
    off_balance = inp.off_balance
    fx_rates = inp.fx_rates
    params = inp.params
    actions = inp.actions
    before = compute_all_metrics(LedgerMetricInput(assets, liabilities, off_balance, fx_rates, params, "all"))
    new_assets, new_liabs, new_ob, descriptions = apply_actions(assets, liabilities, off_balance, actions)
    after = compute_all_metrics(LedgerMetricInput(new_assets, new_liabs, new_ob, fx_rates, params, "all"))

    before_flat = _extract_metrics(before)
    after_flat = _extract_metrics(after)
    delta = {k: after_flat[k] - before_flat[k] for k in before_flat}

    logger.info(
        "What-If 仿真完成：%d 个动作，LCR %.2f%% → %.2f%%",
        len(actions),
        before_flat["lcr"] * 100,
        after_flat["lcr"] * 100,
    )
    return WhatIfResult(
        action_descriptions=descriptions,
        before=before_flat,
        after=after_flat,
        delta=delta,
        metrics_after=after,
    )
