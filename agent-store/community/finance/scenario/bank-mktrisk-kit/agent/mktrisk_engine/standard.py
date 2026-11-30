"""
标准法资本计量模块 (Standardized Approach Capital)
=================================================

模块 3：按监管标准法分别计量四类市场风险资本后汇总：

  - 利率风险：三区域期限加权（区域权重 × 净头寸），区域内垂直抵消
    （匹配部分保留 10%），区域间水平抵消（相邻 40% / 跨区 70%）；
  - 汇率风险：各币种净敞口轧差后总净敞口 × 8%；
  - 股票风险：特定风险 4% × 总头寸 + 一般风险 8% × 净头寸；
  - 商品风险：总额 15% + 净额 3%。

⚠️ 重要声明：系数与抵消规则为教学示意口径（见 config.yaml），
非监管正式阈值；结果仅供学习、研究、演示，不可直接用于银行生产
合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .params import ParamSet

logger = logging.getLogger(__name__)

# 利率因子 → 期限区域（与 config zone 划分一致：≤1Y / 1~4Y / >4Y）
_FACTOR_ZONE = {
    "RATE_3M": 0,
    "RATE_1Y": 1,
    "RATE_5Y": 2,
}


@dataclass
class StandardCapitalResult:
    """标准法资本计量结果"""

    interest_rate: float
    """利率风险资本"""
    fx: float
    """汇率风险资本"""
    equity: float
    """股票风险资本"""
    commodity: float
    """商品风险资本"""
    total: float
    """市场风险最低资本要求（标准法合计）"""
    detail: pd.DataFrame
    """分风险类别明细（含中间量）"""
    ir_breakdown: dict
    """利率风险区域明细"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回标准法资本摘要。"""
        return {
            "interest_rate": float(self.interest_rate),
            "fx": float(self.fx),
            "equity": float(self.equity),
            "commodity": float(self.commodity),
            "total": float(self.total),
        }


def _signed_cny(df: pd.DataFrame, fx_rates: dict[str, float]) -> pd.Series:
    """头寸带符号市值（折 CNY，含方向与 delta）。"""
    return df["market_value"] * df["currency"].map(lambda c: fx_rates.get(c, 1.0)) * df["direction"] * df["delta"]


def _cap_ir(df: pd.DataFrame, sm: dict) -> tuple:
    """利率风险资本：三区域加权 + 垂直/水平抵消。"""
    cfg = sm["interest_rate"]
    weights = cfg["zone_weights"]
    vertical = float(cfg["vertical_offset"])
    h_adj = float(cfg["horizontal_offset_adjacent"])
    h_non = float(cfg["horizontal_offset_non_adjacent"])

    zone_long = [0.0, 0.0, 0.0]
    zone_short = [0.0, 0.0, 0.0]
    for _, row in df.iterrows():
        zone = _FACTOR_ZONE.get(row["factor"], 2)
        exp = float(row["signed_cny"])
        if exp >= 0:
            zone_long[zone] += exp
        else:
            zone_short[zone] += -exp

    zone_charges = []
    zone_resid = []
    breakdown = []
    for z in range(3):
        matched = min(zone_long[z], zone_short[z])
        residual = zone_long[z] - zone_short[z]
        charge = abs(residual) * weights[z] + matched * weights[z] * vertical
        zone_charges.append(charge)
        zone_resid.append(residual * weights[z])
        breakdown.append(
            {
                "zone": f"区域{z + 1}",
                "long": zone_long[z],
                "short": zone_short[z],
                "matched": matched,
                "residual": residual,
                "weight": weights[z],
                "charge": charge,
            }
        )

    # 水平抵消：相邻区域 40%、区域1-3 跨区 70%（对分散化收益的简化）
    diversification = (
        h_adj * min(zone_charges[0], zone_charges[1])
        + h_adj * min(zone_charges[1], zone_charges[2])
        + h_non * min(zone_charges[0], zone_charges[2])
    )
    capital = max(sum(zone_charges) - diversification, 0.0)
    return capital, {"zones": breakdown, "diversification": diversification, "zone_charges": zone_charges}


def compute_standard_capital(
    trading_positions: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
) -> StandardCapitalResult:
    """标准法市场风险资本计量（四类风险分别计算后汇总）。"""
    sm = params.standard_method
    df = trading_positions.copy()
    df["signed_cny"] = _signed_cny(df, fx_rates)
    df["abs_cny"] = df["signed_cny"].abs()

    # 利率风险
    rate_df = df[df["risk_category"] == "利率"]
    capital_ir, ir_breakdown = _cap_ir(rate_df, sm) if not rate_df.empty else (0.0, {"zones": []})

    # 汇率风险：分币种净敞口轧差 → 总净敞口 × 8%
    fx_df = df[df["risk_category"] == "汇率"]
    if not fx_df.empty:
        ccy_map = {"FX_USD": "USD", "FX_EUR": "EUR"}
        net_by_ccy = (
            fx_df.assign(ccy=fx_df["factor"].map(lambda f: ccy_map.get(f, "OTHER"))).groupby("ccy")["signed_cny"].sum()
        )
        net_overall = float(net_by_ccy.abs().sum())
    else:
        net_overall = 0.0
    capital_fx = net_overall * float(sm["fx"]["rate"])

    # 股票风险：特定 + 一般
    eq_df = df[df["risk_category"] == "股票"]
    capital_eq = 0.0
    if not eq_df.empty:
        capital_eq = float(eq_df["abs_cny"].sum()) * float(sm["equity"]["specific_rate"]) + abs(
            float(eq_df["signed_cny"].sum())
        ) * float(sm["equity"]["general_rate"])

    # 商品风险：总额 + 净额
    cmd_df = df[df["risk_category"] == "商品"]
    capital_cmd = 0.0
    if not cmd_df.empty:
        capital_cmd = float(cmd_df["abs_cny"].sum()) * float(sm["commodity"]["gross_rate"]) + abs(
            float(cmd_df["signed_cny"].sum())
        ) * float(sm["commodity"]["net_rate"])

    detail = pd.DataFrame(
        [
            {"risk_category": "利率", "capital": capital_ir, "note": "三区域加权+垂直/水平抵消"},
            {
                "risk_category": "汇率",
                "capital": capital_fx,
                "note": f"总净敞口 {net_overall:,.0f} × {sm['fx']['rate']:.0%}",
            },
            {"risk_category": "股票", "capital": capital_eq, "note": "特定 4% × 总额 + 一般 8% × 净额"},
            {"risk_category": "商品", "capital": capital_cmd, "note": "15% × 总额 + 3% × 净额"},
        ]
    )
    total = capital_ir + capital_fx + capital_eq + capital_cmd

    logger.info(
        "标准法资本计量完成：合计 %.2f（利率 %.2f / 汇率 %.2f / 股票 %.2f / 商品 %.2f）",
        total,
        capital_ir,
        capital_fx,
        capital_eq,
        capital_cmd,
    )
    return StandardCapitalResult(
        interest_rate=capital_ir,
        fx=capital_fx,
        equity=capital_eq,
        commodity=capital_cmd,
        total=total,
        detail=detail,
        ir_breakdown=ir_breakdown,
        param_version=params.param_version,
    )
