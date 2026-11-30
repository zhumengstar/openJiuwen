"""
利率场景模拟模块 (Rate Scenario Simulation)
============================================

模拟利率上行（升息）/ 下行（降息）对客户盈利的冲击，识别哪些客户在
利率变动后由盈利转为亏损（或反之）。

【为什么要做场景模拟？】
FTP 定价的核心目的之一是把利率风险集中到资金中心。当市场利率变动时，
资金中心的曲线整体平移，重定价后的 FTP 会改变每一笔业务的利差，
进而影响客户层面的净收益与 EVA。通过场景对比，可以定位「对利率最敏感」的客户。

【实现】
  1. 对基准曲线做平行移动（升息 +N bps / 降息 -N bps）
  2. 用新曲线重新执行 FTP 定价 + 客户聚合
  3. 对比基准与场景的客户 EVA，识别盈亏翻转客户
"""

import logging
from dataclasses import (
    dataclass,
    field,
)

import pandas as pd

from .curve_builder import (
    YieldCurve,
    build_scenario_curve,
)
from .customer_profit import (
    CustomerProfitConfig,
    aggregate_customer_profit,
)
from .ftp_calc import (
    FtpParams,
    run_ftp_pricing,
)

logger = logging.getLogger(__name__)


@dataclass
class ScenarioConfig:
    """场景模拟配置"""

    rate_up_bps: float = 50.0
    """升息场景移动基点（正数）"""
    rate_down_bps: float = -50.0
    """降息场景移动基点（负数）"""


@dataclass
class ScenarioData:
    """利率场景模拟输入数据（具名封装，避免函数参数过多）。"""

    deposits: pd.DataFrame
    """原始负债端业务数据（未定价）"""
    loans: pd.DataFrame
    """原始资产端业务数据（未定价）"""
    base_curve: YieldCurve
    """基准收益率曲线"""
    base_profit: pd.DataFrame
    """基准场景下的客户盈利汇总表（含 cust_id / eva）"""


@dataclass
class ScenarioResult:
    """场景模拟结果（对比基准与场景的客户盈利）"""

    scenario: str
    """场景标识: up / down"""
    bps: float
    """移动基点"""
    curve: YieldCurve
    """场景曲线"""
    customer_profit: pd.DataFrame
    """场景下的客户盈利汇总表"""
    transitions: pd.DataFrame
    """盈亏翻转客户明细（相对基准）"""


def simulate_scenario(
    data: ScenarioData,
    bps: float,
    ftp_params: FtpParams | None = None,
    profit_config: CustomerProfitConfig | None = None,
    ftp_method: str = "match_maturity",
) -> ScenarioResult:
    """执行单个利率场景模拟。

    参数:
        data: 场景模拟输入数据（ScenarioData）。
        bps: 移动基点（正升负降）。
        ftp_params / profit_config: 定价与资本成本配置。
        ftp_method: 定价方法。

    返回:
        ScenarioResult。
    """
    ftp_params = ftp_params or FtpParams()
    profit_config = profit_config or CustomerProfitConfig()

    scenario = "up" if bps > 0 else ("down" if bps < 0 else "base")
    curve = build_scenario_curve(data.base_curve, bps, name=scenario)

    dep_ftp, loan_ftp = run_ftp_pricing(data.deposits, data.loans, curve, ftp_params, ftp_method)
    profit = aggregate_customer_profit(dep_ftp, loan_ftp, profit_config).customer_profit

    transitions = _find_transitions(data.base_profit, profit, scenario)

    result = ScenarioResult(
        scenario=scenario,
        bps=bps,
        curve=curve,
        customer_profit=profit,
        transitions=transitions,
    )
    logger.info(
        "场景模拟 [%s %+dbps] 完成: 盈亏翻转客户 %d",
        scenario,
        bps,
        len(transitions),
    )
    return result


def _find_transitions(
    base_profit: pd.DataFrame,
    scenario_profit: pd.DataFrame,
    scenario: str,
) -> pd.DataFrame:
    """对比基准与场景，识别由盈利转亏损（或反向）的客户。

    判定基于 EVA：EVA > 0 视为盈利，EVA <= 0 视为亏损。
    """
    base = base_profit.set_index("cust_id")["eva"]
    scen = scenario_profit.set_index("cust_id")["eva"]

    cust_ids = base.index.union(scen.index)
    rows = []
    for cid in cust_ids:
        b = float(base.get(cid, 0.0))
        s = float(scen.get(cid, 0.0))
        b_profit = b > 0
        s_profit = s > 0
        if b_profit != s_profit:
            direction = "盈利→亏损" if (b_profit and not s_profit) else "亏损→盈利"
            rows.append(
                {
                    "cust_id": cid,
                    "scenario": scenario,
                    "base_eva": round(b, 2),
                    "scenario_eva": round(s, 2),
                    "eva_change": round(s - b, 2),
                    "direction": direction,
                }
            )

    columns = ["cust_id", "scenario", "base_eva", "scenario_eva", "eva_change", "direction"]
    if not rows:
        return pd.DataFrame(columns=columns)
    return pd.DataFrame(rows, columns=columns).sort_values("eva_change").reset_index(drop=True)


def run_rate_scenarios(
    data: ScenarioData,
    ftp_params: FtpParams | None = None,
    profit_config: CustomerProfitConfig | None = None,
    config: ScenarioConfig | None = None,
    ftp_method: str = "match_maturity",
) -> dict:
    """执行升息 / 降息两个场景，返回 {scenario: ScenarioResult}。

    参数:
        同 simulate_scenario，另加 config（ScenarioConfig）。
    """
    config = config or ScenarioConfig()
    results = {}
    for bps in (config.rate_up_bps, config.rate_down_bps):
        results[("up" if bps > 0 else "down")] = simulate_scenario(
            data,
            bps,
            ftp_params,
            profit_config,
            ftp_method,
        )
    return results


# ────────────────────────────────────────────────────────────────────────────
# 批量情景仿真（利率 × 客户风险等级）
# ────────────────────────────────────────────────────────────────────────────
# 相比 run_rate_scenarios（只动利率），批量情景在「利率」维度之外新增
# 「客户风险等级变动」维度，形成 rate×risk 网格，逐格重定价 + 聚合后，
# 汇总「组合级」盈利变化（总 EVA / 总净收益 / ΔEVA / 盈亏翻转户数）。


@dataclass
class BatchScenarioConfig:
    """批量情景仿真配置：利率与风险等级两个维度的取值网格。"""

    rate_bps_list: list = field(default_factory=lambda: [-50, 0, 50])
    """利率平移基点序列（0 = 基准，正升负降）"""
    risk_delta_list: list = field(default_factory=lambda: [-1, 0, 1])
    """客户风险等级变动序列（0 = 不变，正=风险上迁/信用恶化，负=下迁/改善）"""


@dataclass
class BatchScenarioResult:
    """单个批量情景的组合级结果（相对基准的盈利变化）。"""

    name: str
    """情景中文标签，如「升息50bps + 风险上迁1级」"""
    rate_bps: float
    """利率平移基点"""
    risk_delta: int
    """风险等级变动级数"""
    curve: YieldCurve
    """场景收益率曲线"""
    customer_profit: pd.DataFrame
    """场景下的客户盈利汇总表"""
    total_net_income: float
    """组合净收益合计"""
    total_eva: float
    """组合 EVA 合计"""
    net_income_change: float
    """组合净收益变化（相对基准）"""
    eva_change: float
    """组合 EVA 变化（相对基准）"""
    n_high: int
    """高价值客户数"""
    n_loss: int
    """亏损客户数"""
    n_flip_loss: int
    """盈利→亏损 翻转户数"""
    n_flip_profit: int
    """亏损→盈利 翻转户数"""
    top_movers: pd.DataFrame
    """按 |ΔEVA| 排序的敏感客户 Top 10"""


def _scenario_label(rate_bps: float, risk_delta: int) -> str:
    """组合情景的可读中文标签。"""
    if rate_bps > 0:
        rate = f"升息{int(rate_bps)}bps"
    elif rate_bps < 0:
        rate = f"降息{int(abs(rate_bps))}bps"
    else:
        rate = "利率不变"
    if risk_delta > 0:
        risk = f"风险上迁{risk_delta}级"
    elif risk_delta < 0:
        risk = f"风险下迁{abs(risk_delta)}级"
    else:
        risk = "风险不变"
    return f"{rate} + {risk}"


def _shift_risk_level(deposits: pd.DataFrame, loans: pd.DataFrame, delta: int) -> tuple:
    """按 delta 平移客户风险等级，clamp 到 [1, 5]，返回克隆后的存贷数据。

    参数:
        delta: 等级变动量（正=上迁，负=下迁）。
        无 customer_risk_level 列时原样返回（防御性处理）。
    """
    dep = deposits.copy()
    loan = loans.copy()
    for df in (dep, loan):
        if "customer_risk_level" in df.columns:
            df["customer_risk_level"] = (df["customer_risk_level"] + delta).clip(1, 5).astype(int)
    return dep, loan


def run_batch_scenarios(
    data: ScenarioData,
    ftp_params: FtpParams | None = None,
    profit_config: CustomerProfitConfig | None = None,
    config: BatchScenarioConfig | None = None,
    ftp_method: str = "match_maturity",
) -> list:
    """批量情景仿真：遍历 利率×风险 网格，批量测算组合盈利变化。

    每个网格点执行：平移曲线 → 平移风险 → 重新定价 → 客户聚合 →
    相对基准计算组合 ΔEVA / 翻转户数 / 敏感客户。

    参数:
        data: 场景输入（ScenarioData，含 base_profit 基准盈利表）。
        ftp_params / profit_config: 定价与资本成本配置。
        config: BatchScenarioConfig（利率/风险网格）。
        ftp_method: 定价方法。

    返回:
        list[BatchScenarioResult]，覆盖 rate×risk 全网格（含 (0,0) 基准格）。
    """
    ftp_params = ftp_params or FtpParams()
    profit_config = profit_config or CustomerProfitConfig()
    config = config or BatchScenarioConfig()

    # 基准组合指标（用于计算各格子的变化量）
    base = data.base_profit
    base_total_eva = float(base["eva"].sum()) if len(base) else 0.0
    base_total_ni = float(base["net_income"].sum()) if len(base) else 0.0
    base_eva_map = base.set_index("cust_id")["eva"]

    results = []
    for risk_delta in config.risk_delta_list:
        for rate_bps in config.rate_bps_list:
            curve = build_scenario_curve(data.base_curve, rate_bps, name="batch")
            dep, loan = _shift_risk_level(data.deposits, data.loans, risk_delta)
            dep_ftp, loan_ftp = run_ftp_pricing(dep, loan, curve, ftp_params, ftp_method)
            profit = aggregate_customer_profit(dep_ftp, loan_ftp, profit_config).customer_profit

            # 盈亏翻转（相对基准）
            transitions = _find_transitions(data.base_profit, profit, "batch")
            n_flip_loss = int((transitions["direction"] == "盈利→亏损").sum()) if not transitions.empty else 0
            n_flip_profit = int((transitions["direction"] == "亏损→盈利").sum()) if not transitions.empty else 0

            total_eva = float(profit["eva"].sum())
            total_ni = float(profit["net_income"].sum())
            n_high = int(((profit["net_income"] > 0) & (profit["eva"] > 0)).sum())
            n_loss = int((profit["eva"] < 0).sum())

            # 敏感客户：相对基准按 |ΔEVA| 取 Top 10
            movers = profit[["cust_id", "customer_class", "eva", "net_income"]].copy()
            movers["base_eva"] = movers["cust_id"].map(base_eva_map).fillna(0.0)
            movers = movers.rename(columns={"eva": "scenario_eva", "net_income": "scenario_net_income"})
            movers["eva_change"] = movers["scenario_eva"] - movers["base_eva"]
            top_movers = (
                movers.assign(_abs=movers["eva_change"].abs())
                .sort_values("_abs", ascending=False)
                .head(10)
                .drop(columns=["_abs"])
                .reset_index(drop=True)
            )

            results.append(
                BatchScenarioResult(
                    name=_scenario_label(rate_bps, risk_delta),
                    rate_bps=rate_bps,
                    risk_delta=risk_delta,
                    curve=curve,
                    customer_profit=profit,
                    total_net_income=round(total_ni, 2),
                    total_eva=round(total_eva, 2),
                    net_income_change=round(total_ni - base_total_ni, 2),
                    eva_change=round(total_eva - base_total_eva, 2),
                    n_high=n_high,
                    n_loss=n_loss,
                    n_flip_loss=n_flip_loss,
                    n_flip_profit=n_flip_profit,
                    top_movers=top_movers,
                )
            )

    logger.info(
        "批量情景仿真完成: 共 %d 组（利率 %d × 风险 %d）",
        len(results),
        len(config.rate_bps_list),
        len(config.risk_delta_list),
    )
    return results
