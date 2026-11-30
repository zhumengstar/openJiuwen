"""
现金流分桶计算器 (Cash Flow Bucketing)
=====================================

模块 1：将资产 / 负债 / 表外业务映射到时间桶（隔夜 / 1d-7d / 7d-30d /
30d-90d / 90d-1Y / >1Y），计算多时间维度的现金流入、现金流出、流动性缺口
与累计缺口，支持**分币种**（CNY / USD / EUR / HKD）与**本外币合并**口径。

【处理规则】
  确定到期业务：按剩余到期日切分到对应时间桶；
  无确定到期业务（行为模型）：
    - 活期存款：沉淀率区分零售/对公，核心（沉淀）部分计入 >1Y 桶，
      其余视为隔夜可支取（不可全部算作隔夜流出）；
    - 无到期贷款：周转率部分视为隔夜回流，其余计入 >1Y（持续业务关系）；
    - 现金：隔夜可用；央行存款：计入 >1Y（法定准备黏性假设）；
    - 表外项目：名义金额 × 支取率计入到期桶（无到期计入 1d-7d）。

⚠️ 重要声明：行为模型参数为教学示意假设，真实银行需基于自身历史数据校准；
本模块结果仅供学习、研究、演示，不可直接用于银行生产合规。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .params import ParamSet, bucket_of

logger = logging.getLogger(__name__)


@dataclass
class CashflowResult:
    """现金流分桶计算结果"""

    overall: pd.DataFrame
    """本外币合并缺口表（行=时间桶，列=流入/流出/缺口/累计缺口，CNY）"""
    domestic: pd.DataFrame
    """本币（CNY）缺口表"""
    foreign: pd.DataFrame
    """外币（折 CNY）缺口表"""
    by_currency: dict[str, pd.DataFrame]
    """分币种缺口表（折 CNY）"""
    asset_profile: pd.DataFrame
    """资产到期分布（行=时间桶，列=资产产品类型，折 CNY）"""
    liab_profile: pd.DataFrame
    """负债到期分布（行=时间桶，列=负债产品类型，折 CNY）"""
    param_version: str = ""
    """参数版本（审计复现用）"""

    def summary(self) -> dict:
        """返回缺口摘要。"""
        ov = self.overall
        first_negative = ov[ov["cumulative_gap"] < 0]
        return {
            "total_inflow": float(ov["inflow"].sum()),
            "total_outflow": float(ov["outflow"].sum()),
            "total_gap": float(ov["gap"].sum()),
            "min_cumulative_gap": float(ov["cumulative_gap"].min()),
            "first_negative_bucket": (str(first_negative.index[0]) if not first_negative.empty else None),
            "buckets": list(ov.index),
        }


def _empty_gap_frame(bucket_names: list[str]) -> pd.DataFrame:
    """构造全零缺口表。"""
    return pd.DataFrame(
        0.0,
        index=bucket_names,
        columns=["inflow", "outflow", "gap", "cumulative_gap"],
    )


def compute_cashflows(
    assets: pd.DataFrame,
    liabilities: pd.DataFrame,
    off_balance: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
) -> CashflowResult:
    """现金流分桶计算（多币种 + 本外币合并）。

    参数:
        assets / liabilities / off_balance: 台账 DataFrame。
        fx_rates: 汇率表 {币种: 对 CNY 汇率}。
        params: 监管/行为参数集。

    返回:
        CashflowResult: 分币种与合并口径的缺口表。
    """
    buckets = params.bucket_names
    behavior = params.behavior
    core_rates = behavior.get("core_deposit_rate", {})
    loan_turnover = float(behavior.get("loan_no_maturity_turnover", 0.5))
    drawdown = float(behavior.get("revolving_drawdown_rate", 0.10))

    currencies = sorted(
        set(assets["currency"].tolist() + liabilities["currency"].tolist() + off_balance["currency"].tolist())
    )

    # 分币种缺口表（折 CNY）
    frames: dict[str, pd.DataFrame] = {ccy: _empty_gap_frame(buckets) for ccy in currencies}

    # 资产 → 现金流入
    asset_rows = []
    for _, r in assets.iterrows():
        fx = fx_rates.get(r["currency"], 1.0)
        amount = float(r["book_amount"]) * fx
        days = int(r["remaining_days"])
        ptype = r["product_type"]
        if ptype == "现金":
            splits = [(buckets[0], amount)]
        elif ptype == "央行存款":
            splits = [(buckets[-1], amount)]
        elif days < 0 and ptype == "贷款":
            splits = [(buckets[0], amount * loan_turnover), (buckets[-1], amount * (1 - loan_turnover))]
        elif days < 0:
            splits = [(buckets[-1], amount)]
        else:
            splits = [(bucket_of(days, params), amount)]
        for bucket, amt in splits:
            frames[r["currency"]].loc[bucket, "inflow"] += amt
            asset_rows.append({"bucket": bucket, "type": ptype, "amount": amt})

    # 负债 → 现金流出（权益无流出）
    liab_rows = []
    for _, r in liabilities.iterrows():
        if r["product_type"] == "权益":
            continue
        fx = fx_rates.get(r["currency"], 1.0)
        amount = float(r["balance"]) * fx
        days = int(r["remaining_days"])
        ptype = r["product_type"]
        if days < 0:
            # 活期存款沉淀行为模型：区分零售/对公
            party = "retail" if ptype == "零售存款" else "corporate"
            core = float(core_rates.get(party, 0.5))
            splits = [(buckets[0], amount * (1 - core)), (buckets[-1], amount * core)]
        else:
            splits = [(bucket_of(days, params), amount)]
        for bucket, amt in splits:
            frames[r["currency"]].loc[bucket, "outflow"] += amt
            liab_rows.append({"bucket": bucket, "type": ptype, "amount": amt})

    # 表外 → 潜在现金流出（名义金额 × 支取率）
    for _, r in off_balance.iterrows():
        fx = fx_rates.get(r["currency"], 1.0)
        amount = float(r["amount"]) * fx * drawdown
        days = int(r["remaining_days"])
        bucket = bucket_of(days, params) if days >= 0 else (buckets[1] if len(buckets) > 1 else buckets[0])
        frames[r["currency"]].loc[bucket, "outflow"] += amount

    # 缺口与累计缺口
    for df in frames.values():
        df["gap"] = df["inflow"] - df["outflow"]
        df["cumulative_gap"] = df["gap"].cumsum()

    # 本外币口径
    overall = sum(frames.values()) if frames else _empty_gap_frame(buckets)
    domestic = frames.get("CNY", _empty_gap_frame(buckets))
    foreign = sum((df for ccy, df in frames.items() if ccy != "CNY"), start=_empty_gap_frame(buckets))

    # 到期分布明细（供堆叠图）
    asset_profile = (
        pd.DataFrame(asset_rows)
        .pivot_table(index="bucket", columns="type", values="amount", aggfunc="sum", fill_value=0.0)
        .reindex(buckets, fill_value=0.0)
        if asset_rows
        else pd.DataFrame(index=buckets)
    )
    liab_profile = (
        pd.DataFrame(liab_rows)
        .pivot_table(index="bucket", columns="type", values="amount", aggfunc="sum", fill_value=0.0)
        .reindex(buckets, fill_value=0.0)
        if liab_rows
        else pd.DataFrame(index=buckets)
    )

    logger.info(
        "现金流分桶完成：%d 币种，合并流入 %.2f / 流出 %.2f（元，折 CNY）",
        len(currencies),
        overall["inflow"].sum(),
        overall["outflow"].sum(),
    )
    return CashflowResult(
        overall=overall,
        domestic=domestic,
        foreign=foreign,
        by_currency=frames,
        asset_profile=asset_profile,
        liab_profile=liab_profile,
        param_version=params.param_version,
    )
