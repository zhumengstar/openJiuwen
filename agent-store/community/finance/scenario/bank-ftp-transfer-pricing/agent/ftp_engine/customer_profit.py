"""
客户层转移定价与盈利分析模块 (Customer Profit & EVA)
====================================================

在逐笔 FTP 定价的基础上，聚合到「客户」维度，计算每个客户对银行净息差的
真实贡献，识别高价值客户与消耗资本的亏损客户。

【核心概念】
  1. 客户 FTP 净收益：同一客户所有存贷业务的利差收益额之和。
       净收益 = Σ(负债利差收益额) + Σ(资产利差收益额)
     （负债/资产的利差收益额已在 ftp_calc 中以 spread_amount 给出）

  2. 客户平均利差：资金加权平均利差，衡量该客户整体定价水平。
       平均利差 = Σ(本金 × 利差 × 期限) / Σ(本金 × 期限)

  3. EVA（经济增加值）：在 FTP 净收益基础上扣除资本成本。
       资本占用 = Σ(贷款本金) × 资本占用系数
       资本成本 = 资本占用 × 资本成本率
       EVA     = FTP 净收益 − 资本成本
     存款业务在简化模型中不占用资本（银行资本主要覆盖信用风险资产）。
"""

import logging
from dataclasses import (
    dataclass,
)

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class CustomerProfitConfig:
    """客户盈利 / EVA 配置参数"""

    capital_ratio: float = 0.10
    """资本占用系数：贷款本金 × 系数 = 资本占用（简化资本充足率口径）"""
    capital_cost_rate: float = 0.10
    """资本成本率：ROE 目标，用于计算资本成本"""


@dataclass
class CustomerProfitResult:
    """客户维度盈利分析结果"""

    customer_profit: pd.DataFrame
    """每客户汇总表（cust_id / 净收益 / 平均利差 / EVA / 分类等）"""
    config: CustomerProfitConfig = None

    @property
    def high_value_customers(self) -> pd.DataFrame:
        """高价值客户（EVA > 0 且净收益 > 0）。"""
        df = self.customer_profit
        return df[(df["net_income"] > 0) & (df["eva"] > 0)]

    @property
    def loss_customers(self) -> pd.DataFrame:
        """亏损客户（EVA < 0）。"""
        return self.customer_profit[self.customer_profit["eva"] < 0]

    def summary(self) -> dict:
        df = self.customer_profit
        return {
            "n_customers": len(df),
            "n_high_value": len(self.high_value_customers),
            "n_loss": len(self.loss_customers),
            "total_net_income": round(float(df["net_income"].sum()), 2),
            "total_eva": round(float(df["eva"].sum()), 2),
        }


def _classify_customer(row: pd.Series) -> str:
    """客户价值分类（用于识别高价值/亏损客户）。"""
    if row["eva"] > 0 and row["net_income"] > 0:
        return "高价值客户"
    if row["eva"] < 0:
        return "亏损客户"
    return "一般客户"


def aggregate_customer_profit(
    deposits_ftp: pd.DataFrame,
    loans_ftp: pd.DataFrame,
    config: CustomerProfitConfig | None = None,
) -> CustomerProfitResult:
    """聚合逐笔 FTP 结果到客户维度，计算净收益、平均利差与 EVA。

    参数:
        deposits_ftp: 已定价的负债端 DataFrame（含 spread_amount / principal / margin / term_years）。
        loans_ftp: 已定价的资产端 DataFrame（同上）。
        config: 资本成本配置。

    返回:
        CustomerProfitResult。
    """
    config = config or CustomerProfitConfig()

    def _agg(df, side_label):
        g = df.groupby("cust_id").agg(
            biz_count=("biz_id", "count"),
            principal_sum=("principal", "sum"),
            net_income=("spread_amount", "sum"),
        )
        g = g.rename(
            columns={
                "biz_count": f"{side_label}_biz_count",
                "principal_sum": f"{side_label}_principal",
                "net_income": f"{side_label}_net_income",
            }
        )
        return g

    dep_agg = _agg(deposits_ftp, "deposit") if len(deposits_ftp) else pd.DataFrame()
    loan_agg = _agg(loans_ftp, "loan") if len(loans_ftp) else pd.DataFrame()

    # 以全部客户为并集（有些客户只有存款或只有贷款）
    all_cust = pd.Index(set(deposits_ftp["cust_id"]) | set(loans_ftp["cust_id"]))

    profit = pd.DataFrame(index=all_cust)
    profit.index.name = "cust_id"

    for agg, side in [(dep_agg, "deposit"), (loan_agg, "loan")]:
        if agg.empty:
            continue
        profit[f"{side}_biz_count"] = agg[f"{side}_biz_count"].reindex(all_cust).fillna(0)
        profit[f"{side}_principal"] = agg[f"{side}_principal"].reindex(all_cust).fillna(0.0)
        profit[f"{side}_net_income"] = agg[f"{side}_net_income"].reindex(all_cust).fillna(0.0)

    # 资金加权平均利差分子/分母汇总（用于计算客户平均利差）
    deposit_margin_num = (
        (deposits_ftp["margin"] * deposits_ftp["principal"] * deposits_ftp["term_years"])
        .groupby(deposits_ftp["cust_id"])
        .sum()
        if len(deposits_ftp)
        else pd.Series(dtype=float)
    )
    loan_margin_num = (
        (loans_ftp["margin"] * loans_ftp["principal"] * loans_ftp["term_years"]).groupby(loans_ftp["cust_id"]).sum()
        if len(loans_ftp)
        else pd.Series(dtype=float)
    )
    margin_num = deposit_margin_num.add(loan_margin_num, fill_value=0.0).reindex(all_cust).fillna(0.0)

    deposit_margin_den = (
        (deposits_ftp["principal"] * deposits_ftp["term_years"]).groupby(deposits_ftp["cust_id"]).sum()
        if len(deposits_ftp)
        else pd.Series(dtype=float)
    )
    loan_margin_den = (
        (loans_ftp["principal"] * loans_ftp["term_years"]).groupby(loans_ftp["cust_id"]).sum()
        if len(loans_ftp)
        else pd.Series(dtype=float)
    )
    margin_den = deposit_margin_den.add(loan_margin_den, fill_value=0.0).reindex(all_cust).fillna(0.0)

    profit["net_income"] = profit["deposit_net_income"] + profit["loan_net_income"]
    profit["avg_margin"] = np.where(margin_den > 0, margin_num / margin_den, 0.0)

    # EVA：资本占用 = 贷款本金 × 系数；资本成本 = 资本占用 × 资本成本率
    loan_principal = profit["loan_principal"] if "loan_principal" in profit else 0.0
    profit["capital_occupied"] = loan_principal * config.capital_ratio
    profit["capital_cost"] = profit["capital_occupied"] * config.capital_cost_rate
    profit["eva"] = profit["net_income"] - profit["capital_cost"]

    profit = profit.sort_values("eva", ascending=False).reset_index()
    profit["customer_class"] = profit.apply(_classify_customer, axis=1)

    # 列顺序整理
    cols = [
        "cust_id",
        "customer_class",
        "net_income",
        "eva",
        "avg_margin",
        "deposit_biz_count",
        "deposit_principal",
        "deposit_net_income",
        "loan_biz_count",
        "loan_principal",
        "loan_net_income",
        "capital_occupied",
        "capital_cost",
    ]
    profit = profit[[c for c in cols if c in profit.columns]]

    result = CustomerProfitResult(customer_profit=profit, config=config)
    logger.info(
        "客户盈利聚合完成: 共 %d 客户, 高价值 %d, 亏损 %d",
        len(profit),
        len(result.high_value_customers),
        len(result.loss_customers),
    )
    return result
