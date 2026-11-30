"""
压力测试引擎 (Stress Testing)
============================

支持三类压力情景组合（对标监管要求）：
  1. 机构特有压力：存款挤兑、大额授信集中支取、批发融资渠道关闭；
  2. 市场系统性压力：HQLA 资产大幅折价、市场流动性枯竭、流入延迟；
  3. 混合情景：上述两类叠加。

每类情景分轻度 / 中度 / 重度三档（参数见 config.yaml）。

输出：压力后 LCR 及其变化、各压力档现金流耗尽时间（生存周期，天）。

【压力叠加方式（教学简化）】
  - 压力后 HQLA = 基期 HQLA × (1 − 折价率)；
  - 额外流出 = 零售存款×流失率 + 对公存款×流失率 + 同业负债×断裂率 + 表外×支取率，
    集中于隔夜桶兑现（保守假设）；
  - 压力后流入 = 基期流入 × (1 − 流入减少率)；
  - 生存周期：以压力后 HQLA 为初始缓冲（不含现金，避免与现金流重复），
    逐桶累计净现金流，首次转负的桶上限天数即生存周期。

⚠️ 重要声明：情景参数为教学示意假设；结果仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass, field

import pandas as pd

from .cashflow import CashflowResult
from .fx import fx_weighted_sum
from .lcr import compute_lcr
from .ledger_input import LedgerMetricInput, StressTestInput
from .params import ParamSet, bucket_upper_days

logger = logging.getLogger(__name__)

# 压力情景类型标签
SCENARIO_TYPE_LABELS = {
    "idiosyncratic": "机构特有压力",
    "market": "市场系统性压力",
    "combined": "混合情景",
}
SEVERITY_LABELS = {"mild": "轻度", "moderate": "中度", "severe": "重度"}


@dataclass
class StressScenarioResult:
    """单情景压力测试结果"""

    severity: str
    """压力等级（mild/moderate/severe）"""
    scenario_type: str
    """情景类型（idiosyncratic/market/combined）"""
    params: dict
    """情景参数"""
    baseline_lcr: float
    """基期 LCR"""
    stressed_hqla: float
    """压力后 HQLA"""
    stressed_outflow: float
    """压力后现金流出"""
    stressed_inflow: float
    """压力后现金流入（封顶前）"""
    stressed_ncof: float
    """压力后净现金流出"""
    stressed_lcr: float
    """压力后 LCR"""
    lcr_change: float
    """LCR 变化（压力后 − 基期）"""
    survival_days: float | None
    """现金流耗尽时间/生存周期（天）；None=全桶存活"""

    def summary(self) -> dict:
        """返回单情景摘要。"""
        return {
            "severity": self.severity,
            "scenario_type": self.scenario_type,
            "baseline_lcr": float(self.baseline_lcr),
            "stressed_lcr": float(self.stressed_lcr),
            "lcr_change": float(self.lcr_change),
            "survival_days": self.survival_days,
        }


@dataclass
class StressTestResult:
    """压力测试汇总结果"""

    baseline_lcr: float
    """基期 LCR"""
    baseline_survival_days: float | None
    """基期生存周期"""
    scenarios: pd.DataFrame
    """全情景结果表（轻度/中度/重度 × 三类情景）"""
    details: list[StressScenarioResult] = field(default_factory=list)
    """单情景明细"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回压力测试摘要。"""
        worst = None
        for d in self.details:
            if worst is None or d.stressed_lcr < worst.stressed_lcr:
                worst = d
        return {
            "baseline_lcr": float(self.baseline_lcr),
            "baseline_survival_days": self.baseline_survival_days,
            "n_scenarios": len(self.details),
            "worst_scenario": (
                f"{SEVERITY_LABELS.get(worst.severity, worst.severity)}-"
                f"{SCENARIO_TYPE_LABELS.get(worst.scenario_type, worst.scenario_type)}"
            )
            if worst
            else None,
            "worst_stressed_lcr": float(worst.stressed_lcr) if worst else None,
            "worst_survival_days": worst.survival_days if worst else None,
        }


def _survival_days(
    cashflow: CashflowResult,
    buffer: float,
    extra_outflow: float,
    inflow_reduction: float,
    params: ParamSet,
) -> float | None:
    """逐桶累计现金流测算生存周期。

    参数:
        cashflow: 基期现金流分桶结果（合并口径）。
        buffer: 初始可用流动性缓冲（压力后 HQLA，不含现金）。
        extra_outflow: 压力额外流出（集中于隔夜桶，保守）。
        inflow_reduction: 30 天内流入减少比例。

    返回:
        生存周期天数；None 表示全部时间桶内未耗尽。
    """
    df = cashflow.overall
    cum = buffer
    for bucket in df.index:
        inflow = float(df.loc[bucket, "inflow"])
        outflow = float(df.loc[bucket, "outflow"])
        if bucket == df.index[0]:
            outflow += extra_outflow
        upper = bucket_upper_days(bucket, params)
        if upper is not None and upper <= 30:
            inflow *= 1 - inflow_reduction
        cum += inflow - outflow
        if cum < 0:
            return float(upper) if upper is not None else None
    return None


def run_stress_test(inp: StressTestInput) -> StressTestResult:
    """执行多情景压力测试。

    参数:
        assets / liabilities / off_balance: 台账。
        fx_rates: 汇率表。
        params: 参数集（含压力情景参数）。
        cashflow: 基期现金流分桶结果（缺省自动计算）。
        lcr_result: 基期 LCR 结果（缺省自动计算）。

    返回:
        StressTestResult: 全情景压力结果 + 生存周期。
    """
    assets = inp.assets
    liabilities = inp.liabilities
    off_balance = inp.off_balance
    fx_rates = inp.fx_rates
    params = inp.params
    cashflow = inp.cashflow
    lcr_result = inp.lcr_result
    from .cashflow import compute_cashflows

    lcr_result = lcr_result or compute_lcr(LedgerMetricInput(assets, liabilities, off_balance, fx_rates, params, "all"))
    if cashflow is None:
        cashflow = compute_cashflows(assets, liabilities, off_balance, fx_rates, params)

    # 基期：现金（元，折 CNY）与 HQLA
    cash_rows = assets[assets["product_type"] == "现金"]
    cash_cny = fx_weighted_sum(cash_rows["book_amount"], cash_rows["currency"], fx_rates, "all")
    baseline_buffer = max(lcr_result.hqla - cash_cny, 0.0)
    baseline_survival = _survival_days(cashflow, baseline_buffer, 0.0, 0.0, params)

    # 压力情景遍历
    details: list[StressScenarioResult] = []
    rows: list[dict] = []
    for severity, scenarios in params.stress_scenarios.items():
        for stype, sp in scenarios.items():
            # 额外流出：存款挤兑 / 批发断裂 / 表外支取
            retail = liabilities[liabilities["product_type"] == "零售存款"]
            corp = liabilities[liabilities["product_type"] == "对公存款"]
            ib = liabilities[liabilities["product_type"] == "同业负债"]

            def _cny(df, col):
                return fx_weighted_sum(df[col], df["currency"], fx_rates, "all")

            extra = (
                _cny(retail, "balance") * sp.retail_outflow_rate
                + _cny(corp, "balance") * sp.corporate_outflow_rate
                + _cny(ib, "balance") * sp.wholesale_cutoff_rate
                + _cny(off_balance, "amount") * sp.drawdown_rate
            )
            stressed_hqla = lcr_result.hqla * (1 - sp.hqla_discount)
            stressed_outflow = lcr_result.outflow + extra
            stressed_inflow = lcr_result.inflow * (1 - sp.inflow_reduction)
            capped = min(stressed_inflow, 0.75 * stressed_outflow)
            ncof = stressed_outflow - capped
            stressed_lcr = stressed_hqla / ncof if ncof > 0 else float("inf")

            buffer = max(stressed_hqla - cash_cny, 0.0)
            survival = _survival_days(cashflow, buffer, extra, sp.inflow_reduction, params)

            detail = StressScenarioResult(
                severity=severity,
                scenario_type=stype,
                params={
                    "retail_outflow_rate": sp.retail_outflow_rate,
                    "corporate_outflow_rate": sp.corporate_outflow_rate,
                    "wholesale_cutoff_rate": sp.wholesale_cutoff_rate,
                    "drawdown_rate": sp.drawdown_rate,
                    "hqla_discount": sp.hqla_discount,
                    "inflow_reduction": sp.inflow_reduction,
                },
                baseline_lcr=lcr_result.lcr,
                stressed_hqla=stressed_hqla,
                stressed_outflow=stressed_outflow,
                stressed_inflow=stressed_inflow,
                stressed_ncof=ncof,
                stressed_lcr=stressed_lcr,
                lcr_change=stressed_lcr - lcr_result.lcr,
                survival_days=survival,
            )
            details.append(detail)
            rows.append(
                {
                    "severity": SEVERITY_LABELS.get(severity, severity),
                    "scenario_type": SCENARIO_TYPE_LABELS.get(stype, stype),
                    "baseline_lcr": lcr_result.lcr,
                    "stressed_hqla": stressed_hqla,
                    "stressed_outflow": stressed_outflow,
                    "stressed_ncof": ncof,
                    "stressed_lcr": stressed_lcr,
                    "lcr_change": detail.lcr_change,
                    "survival_days": survival,
                    "breached": stressed_lcr < lcr_result.threshold,
                }
            )

    scenarios_df = pd.DataFrame(rows)
    logger.info("压力测试完成：%d 个情景（基期 LCR %.2f%%）", len(details), lcr_result.lcr * 100)
    return StressTestResult(
        baseline_lcr=lcr_result.lcr,
        baseline_survival_days=baseline_survival,
        scenarios=scenarios_df,
        details=details,
        param_version=params.param_version,
    )
