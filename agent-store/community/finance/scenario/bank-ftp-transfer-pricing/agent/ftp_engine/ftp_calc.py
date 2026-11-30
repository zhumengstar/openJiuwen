"""
FTP 核心定价引擎 (FTP Pricing Engine)
======================================

计算每一笔存贷业务的内部资金转移价格（FTP 价格），实现两种主流定价方法：

  1. 期限匹配法（match_maturity，最常用）
     按业务原始期限取收益率曲线上的对应点作为基准利率，再叠加业务点差
     （流动性溢价、客户风险点差、抵质押调整、产品类型点差）。

  2. 现金流拆分法（cashflow）
     对分期还本付息业务，将本金拆分为逐期现金流，每一期按各自到期时间
     匹配曲线基准利率后加权平均，再叠加同样的业务点差。

【FTP 定价公式】

  负债端（存款）:
      FTP_负债 = curve(期限) + 产品点差 + 风险点差 + 流动性溢价(负债)
      业务部门把存款资金「卖」给资金中心，FTP_负债 即资金中心买入价。
      负债利差 = FTP_负债 − 合同存款利率

  资产端（贷款）:
      FTP_资产 = curve(期限) + 产品点差 + 风险点差 + 抵质押调整 + 流动性溢价(资产)
      业务部门向资金中心「买」资金，FTP_资产 即资金中心卖出价（资金成本）。
      资产利差 = 合同贷款利率 − FTP_资产

本模块只做定价，不涉及真实银行的期权调整等生产级复杂项（见 doc/algorithm_spec.md）。
"""

import logging
from dataclasses import (
    dataclass,
    field,
)

import pandas as pd

from .curve_builder import YieldCurve

logger = logging.getLogger(__name__)

# 客户风险等级中文标签（1=低风险 ... 5=高风险）
RISK_LEVEL_LABELS = {1: "低风险", 2: "较低风险", 3: "中风险", 4: "较高风险", 5: "高风险"}


@dataclass
class FtpParams:
    """FTP 定价点差参数（可整体覆盖，见 config.yaml 的 ftp 段）"""

    liquidity_premium_liability: float = 0.0015
    """负债端流动性溢价：存款为资金中心带来稳定资金，买入价相对曲线略调"""
    liquidity_premium_asset: float = 0.0010
    """资产端流动性溢价：长期资产占用资金，卖出价相对曲线略调"""
    risk_spread_by_level: dict = field(
        default_factory=lambda: {
            1: 0.0000,
            2: 0.0008,
            3: 0.0015,
            4: 0.0025,
            5: 0.0040,
        }
    )
    """客户风险等级加点（1~5 级，等级越高风险点差越大）"""
    collateral_discount: float = 0.0010
    """有抵质押 → FTP 减点（风险低）"""
    no_collateral_penalty: float = 0.0015
    """无抵质押 → FTP 加点（风险高）"""
    deposit_type_spread: dict = field(
        default_factory=lambda: {
            "活期": -0.0010,
            "定期3M": 0.0005,
            "定期6M": 0.0010,
            "定期1Y": 0.0015,
            "定期3Y": 0.0020,
        }
    )
    """存款产品类型点差（定期越长期限，稳定资金溢价越高）"""
    loan_type_spread: dict = field(
        default_factory=lambda: {
            "流贷": 0.0010,
            "固贷": 0.0015,
            "项目贷": 0.0025,
        }
    )
    """贷款产品类型点差"""

    def risk_spread(self, level: int) -> float:
        return float(self.risk_spread_by_level.get(int(level), 0.0015))


@dataclass
class FtpResult:
    """单笔业务的 FTP 定价结果"""

    biz_id: str
    """业务编号"""
    side: str
    """"liability"（负债/存款）或 "asset"（资产/贷款）"""
    method: str
    """定价方法: match_maturity / cashflow"""
    term_years: float
    """业务期限（年）"""
    curve_rate: float
    """期限匹配的曲线基准利率（小数）"""
    spread: float
    """叠加的业务点差合计（小数，可正可负）"""
    ftp_rate: float
    """最终 FTP 价格（小数）"""
    contract_rate: float
    """合同利率（存款利率 / 贷款利率，小数）"""
    principal: float
    """本金（元）"""
    spread_amount: float = 0.0
    """利差收益额（元）= 本金 × 利差 × 期限（简化年化）"""

    @property
    def margin(self) -> float:
        """利差（小数）：负债 = FTP − 合同；资产 = 合同 − FTP。"""
        if self.side == "liability":
            return self.ftp_rate - self.contract_rate
        return self.contract_rate - self.ftp_rate


def _term_years(start_date, maturity_date) -> float:
    """起息日/到期日 → 期限（年）。"""
    delta = (pd.Timestamp(maturity_date) - pd.Timestamp(start_date)).days
    return max(delta, 1) / 365.0


def _build_cashflow_schedule(term_years: float, principal: float) -> list[tuple]:
    """构建分期还本现金流表 [(时间(年), 本金)]。

    采用「等额本金」简化：本金按年等分，各期现金流分别落在 1、2、...、n 年。
    到期还本业务退化为单笔现金流（时间 = 完整期限）。
    """
    n_periods = int(round(term_years))
    n_periods = max(1, min(n_periods, 10))
    if n_periods == 1:
        return [(term_years, float(principal))]
    per_period = float(principal) / n_periods
    return [(float(i), per_period) for i in range(1, n_periods + 1)]


def _weighted_curve_rate(schedule: list[tuple], curve: YieldCurve) -> float:
    """现金流拆分法：逐期现金流按各自期限取曲线利率，再按本金加权平均。"""
    total = sum(amount for _, amount in schedule)
    if total <= 0:
        return curve.interpolate(schedule[0][0])
    weighted = sum(curve.interpolate(t) * amount for t, amount in schedule)
    return float(weighted / total)


def _liability_spread(deposit_type: str, risk_level: int, params: FtpParams) -> float:
    """负债端业务点差 = 产品点差 + 风险点差 + 流动性溢价。"""
    return (
        params.deposit_type_spread.get(deposit_type, 0.0)
        + params.risk_spread(risk_level)
        + params.liquidity_premium_liability
    )


def _asset_spread(loan_type: str, risk_level: int, collateral_flag: bool, params: FtpParams) -> float:
    """资产端业务点差 = 产品点差 + 风险点差 + 抵质押调整 + 流动性溢价。"""
    collateral_adj = -params.collateral_discount if collateral_flag else params.no_collateral_penalty
    return (
        params.loan_type_spread.get(loan_type, 0.0)
        + params.risk_spread(risk_level)
        + collateral_adj
        + params.liquidity_premium_asset
    )


def price_liability(
    row: pd.Series,
    curve: YieldCurve,
    params: FtpParams | None = None,
    method: str = "match_maturity",
) -> FtpResult:
    """计算一笔存款（负债端）的 FTP 价格。

    参数:
        row: 存款业务记录（含 deposit_type/principal/起止日/contract_rate/customer_risk_level）。
        curve: 收益率曲线。
        params: 点差参数。
        method: 定价方法（负债通常期限匹配；现金流法对存款等同期限匹配）。

    返回:
        FtpResult。
    """
    params = params or FtpParams()
    term = _term_years(row["biz_start_date"], row["biz_maturity_date"])
    spread = _liability_spread(row["deposit_type"], int(row["customer_risk_level"]), params)

    # 现金流拆分法对一次性到期的存款退化为期限匹配（取完整期限的曲线利率）
    if method == "cashflow":
        schedule = _build_cashflow_schedule(term, float(row["principal"]))
        curve_rate = _weighted_curve_rate(schedule, curve)
    else:
        curve_rate = curve.interpolate(term)

    ftp_rate = curve_rate + spread
    result = FtpResult(
        biz_id=row["biz_id"],
        side="liability",
        method=method,
        term_years=term,
        curve_rate=curve_rate,
        spread=spread,
        ftp_rate=ftp_rate,
        contract_rate=float(row["contract_rate"]),
        principal=float(row["principal"]),
    )
    result.spread_amount = result.principal * result.margin * term
    return result


def price_asset(
    row: pd.Series,
    curve: YieldCurve,
    params: FtpParams | None = None,
    method: str = "match_maturity",
) -> FtpResult:
    """计算一笔贷款（资产端）的 FTP 价格。

    参数:
        row: 贷款业务记录（含 loan_type/principal/起止日/contract_rate/collateral_flag/
             customer_risk_level/repayment_type）。
        curve: 收益率曲线。
        params: 点差参数。
        method: 定价方法。

    返回:
        FtpResult。
    """
    params = params or FtpParams()
    term = _term_years(row["biz_start_date"], row["biz_maturity_date"])
    risk_level = int(row.get("customer_risk_level", 3))
    spread = _asset_spread(row["loan_type"], risk_level, bool(row["collateral_flag"]), params)

    # 现金流拆分法：分期还本时逐期匹配；到期还本退化为期限匹配
    if method == "cashflow" and row.get("repayment_type") == "分期还本":
        schedule = _build_cashflow_schedule(term, float(row["principal"]))
        curve_rate = _weighted_curve_rate(schedule, curve)
    else:
        curve_rate = curve.interpolate(term)

    ftp_rate = curve_rate + spread
    result = FtpResult(
        biz_id=row["biz_id"],
        side="asset",
        method=method,
        term_years=term,
        curve_rate=curve_rate,
        spread=spread,
        ftp_rate=ftp_rate,
        contract_rate=float(row["contract_rate"]),
        principal=float(row["principal"]),
    )
    result.spread_amount = result.principal * result.margin * term
    return result


def run_ftp_pricing(
    deposits: pd.DataFrame,
    loans: pd.DataFrame,
    curve: YieldCurve,
    params: FtpParams | None = None,
    method: str = "match_maturity",
) -> tuple:
    """对全部存贷业务执行 FTP 定价，返回带 FTP 字段的 DataFrame。

    参数:
        deposits: 负债端 DataFrame。
        loans: 资产端 DataFrame。
        curve: 收益率曲线。
        params: 点差参数。
        method: 定价方法（match_maturity / cashflow）。

    返回:
        (deposits_with_ftp, loans_with_ftp)，均新增：
          term_years / curve_rate / spread / ftp_rate / margin / spread_amount。
    """
    params = params or FtpParams()

    def _apply(df, pricer):
        rows = [pricer(row, curve, params, method) for _, row in df.iterrows()]
        out = df.copy()
        out["term_years"] = [r.term_years for r in rows]
        out["curve_rate"] = [r.curve_rate for r in rows]
        out["spread"] = [r.spread for r in rows]
        out["ftp_rate"] = [r.ftp_rate for r in rows]
        out["margin"] = [r.margin for r in rows]
        out["spread_amount"] = [r.spread_amount for r in rows]
        return out

    dep_ftp = _apply(deposits, price_liability)
    loan_ftp = _apply(loans, price_asset)
    logger.info(
        "FTP 定价完成 [%s]: 存款 %d 笔, 贷款 %d 笔",
        method,
        len(dep_ftp),
        len(loan_ftp),
    )
    return dep_ftp, loan_ftp
