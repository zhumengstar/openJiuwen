"""
敞口计量模块 (Exposure Measurement)
==================================

模块 1：分账户、分风险类型计量敞口：

【交易账户】
  净敞口 = Σ 市值(折 CNY) × 多空方向 × delta；衍生品使用 delta 映射底层
  风险因子（不能直接使用名义本金）。按风险类别（利率/汇率/股票/商品）
  与风险因子两级汇总。

【银行账户利率风险 IRRBB】
  - 重定价缺口：按重定价时间桶（1M~>5Y）汇总 资产 − 负债；
  - NII 变动：净利息收益冲击 = Σ 桶缺口 × 利率冲击（教学简化，1 年期）；
  - EVE 变动：经济价值冲击 = Σ 桶缺口 × 折现权重 × 利率冲击。

⚠️ 重要声明：全部结果基于模拟数据，仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .params import ParamSet, repricing_bucket_of

logger = logging.getLogger(__name__)


@dataclass
class ExposureResult:
    """交易账户敞口计量结果"""

    by_category: pd.DataFrame
    """按风险类别的净敞口（利率/汇率/股票/商品，折 CNY）"""
    by_factor: pd.DataFrame
    """按风险因子的净敞口（因子级明细）"""
    long_short: pd.DataFrame
    """多头/空头总额与净额（轧差后）"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回敞口摘要。"""
        cat = self.by_category.set_index("risk_category")["net_exposure"]
        return {
            "interest_rate": float(cat.get("利率", 0.0)),
            "fx": float(cat.get("汇率", 0.0)),
            "equity": float(cat.get("股票", 0.0)),
            "commodity": float(cat.get("商品", 0.0)),
        }


def compute_exposures(
    trading_positions: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
) -> ExposureResult:
    """交易账户净敞口计量（多空轧差 + 衍生品 delta 映射）。"""
    df = trading_positions.copy()
    df["cny_value"] = df["market_value"] * df["currency"].map(lambda c: fx_rates.get(c, 1.0))
    # 净敞口 = 市值 × 方向 × delta（衍生品以 delta 映射）
    df["signed_exposure"] = df["cny_value"] * df["direction"] * df["delta"]

    by_category = (
        df.groupby("risk_category")["signed_exposure"]
        .sum()
        .rename("net_exposure")
        .reset_index()
        .sort_values("net_exposure", ascending=False, key=abs, inplace=False)
    )
    by_factor = df.groupby("factor")["signed_exposure"].sum().rename("net_exposure").reset_index()
    long_short = (
        df.assign(side=df["direction"].map({1: "多头", -1: "空头"}))
        .groupby("side")["cny_value"]
        .sum()
        .reindex(["多头", "空头"], fill_value=0.0)
        .rename("gross")
        .reset_index()
    )
    long_short["net"] = (
        long_short.loc[long_short["side"] == "多头", "gross"].sum()
        - long_short.loc[long_short["side"] == "空头", "gross"].sum()
    )

    logger.info("交易账户敞口计量完成：%d 个风险类别", len(by_category))
    return ExposureResult(
        by_category=by_category,
        by_factor=by_factor,
        long_short=long_short,
        param_version=params.param_version,
    )


@dataclass
class IrrbbResult:
    """银行账户利率风险（IRRBB）计量结果"""

    gap_table: pd.DataFrame
    """重定价缺口表（桶 / 资产 / 负债 / 缺口 / 累计缺口）"""
    nii_impact: float
    """NII 变动（利率冲击下净利息收益变化）"""
    eve_impact: float
    """EVE 变动（利率冲击下经济价值变化）"""
    nii_shock_bp: float
    """NII 冲击幅度（bp）"""
    eve_shock_bp: float
    """EVE 冲击幅度（bp）"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回 IRRBB 摘要。"""
        return {
            "nii_impact": float(self.nii_impact),
            "eve_impact": float(self.eve_impact),
            "nii_shock_bp": float(self.nii_shock_bp),
            "eve_shock_bp": float(self.eve_shock_bp),
            "worst_gap_bucket": (self.gap_table["gap"].abs().idxmax() if not self.gap_table.empty else None),
        }


def compute_irrbb(
    banking_positions: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
) -> IrrbbResult:
    """银行账户利率风险计量：重定价缺口 + NII/EVE 冲击。

    教学简化口径：
      NII 变动 = Σ 桶缺口 × NII 冲击（1 年期视角，不做桶内时间权重）；
      EVE 变动 = Σ 桶缺口 × 折现权重(桶) × EVE 冲击。
    """
    irrbb = params.irrbb
    buckets = params.bucket_names

    df = banking_positions.copy()
    df["cny_value"] = df["balance"] * df["currency"].map(lambda c: fx_rates.get(c, 1.0))
    df["signed"] = df["cny_value"] * df["direction"]
    df["bucket"] = df["repricing_days"].map(lambda d: repricing_bucket_of(int(d), params))

    rows = []
    for b in buckets:
        subset = df[df["bucket"] == b]
        assets = float(subset[subset["direction"] == 1]["cny_value"].sum())
        liabs = float(subset[subset["direction"] == -1]["cny_value"].sum())
        rows.append({"bucket": b, "assets": assets, "liabilities": liabs, "gap": assets - liabs})
    gap_table = pd.DataFrame(rows).set_index("bucket")
    gap_table["cumulative_gap"] = gap_table["gap"].cumsum()

    # NII：桶缺口 × 冲击（简化）
    nii_shock = float(irrbb["nii_shock_bp"]) / 10000.0
    nii_impact = float(gap_table["gap"].sum() * nii_shock)

    # EVE：桶缺口 × 折现权重 × 冲击
    eve_shock = float(irrbb["eve_shock_bp"]) / 10000.0
    weights = irrbb["eve_weights"]
    eve_impact = float(sum(float(gap_table.loc[b, "gap"]) * float(w) for b, w in zip(buckets, weights)) * eve_shock)

    logger.info("IRRBB 计量完成：NII 变动 %.2f / EVE 变动 %.2f（元）", nii_impact, eve_impact)
    return IrrbbResult(
        gap_table=gap_table,
        nii_impact=nii_impact,
        eve_impact=eve_impact,
        nii_shock_bp=float(irrbb["nii_shock_bp"]),
        eve_shock_bp=float(irrbb["eve_shock_bp"]),
        param_version=params.param_version,
    )
