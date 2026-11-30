"""
操作风险模拟数据生成模块 (Simulated Data Generator)
==================================================

合成操作风险计量所需的全部输入数据，覆盖四大工具与监管资本计量的数据需求：

  - 损失事件（Loss Events）：支撑损失数据收集 LDC
  - 自评估记录（RCSA Records）：支撑风险与控制自评估 RCSA
  - 关键风险指标（KRI Records）：支撑关键风险指标 KRI
  - 情景定义（Scenarios）：支撑情景分析
  - 损益表（Income Statement）：支撑基本指标法 / 新标准法资本计量

【数据合成思路】
  - 损失事件：按「事件类型 × 业务条线」的年度频率权重抽样事件类型，
    严重度服从对数正态分布（不同事件类型量级与尾部厚度不同），模拟「高频低损 / 低频高损」特征；
  - 损益表：各科目围绕 `income_scale` 量级按对数正态/正态生成，3 年逐年波动；
  - 全部数据由固定随机种子 `rng = np.random.default_rng(seed)` 驱动，可复现。

⚠️ 重要声明：本模块输出全部为随机合成模拟数据，不含任何真实金融机构敏感数据，
仅用于教学演示与方法论科普，不可直接用于银行生产合规。
"""

import logging
import os
from dataclasses import dataclass

import numpy as np
import pandas as pd

from .schemas import BusinessLine, EventType

logger = logging.getLogger(__name__)

# 基准年度（模拟损益表与损失事件日期的起始年）
BASE_YEAR = 2021

# 事件类型 → 年度频率 λ（示意，用于决定事件类型分布权重）
# 执行/流程类高频低损，内部欺诈/实物资产低频高损
EVENT_FREQUENCY: dict[EventType, float] = {
    EventType.INTERNAL_FRAUD: 2.0,
    EventType.EXTERNAL_FRAUD: 5.0,
    EventType.EMPLOYMENT_PRACTICES: 20.0,
    EventType.CLIENTS_PRODUCTS: 12.0,
    EventType.DAMAGE_PHYSICAL_ASSETS: 1.0,
    EventType.BUSINESS_DISRUPTION: 15.0,
    EventType.EXECUTION_DELIVERY: 60.0,
}

# 事件类型 → 严重度对数正态参数 (mu, sigma)，金额单位为「元」
# mu 决定损失量级，sigma 决定尾部厚度（sigma 越大越可能出现极端损失）
EVENT_SEVERITY: dict[EventType, tuple] = {
    EventType.INTERNAL_FRAUD: (np.log(5_000_000), 1.5),
    EventType.EXTERNAL_FRAUD: (np.log(2_000_000), 1.2),
    EventType.EMPLOYMENT_PRACTICES: (np.log(50_000), 0.8),
    EventType.CLIENTS_PRODUCTS: (np.log(500_000), 1.0),
    EventType.DAMAGE_PHYSICAL_ASSETS: (np.log(10_000_000), 1.8),
    EventType.BUSINESS_DISRUPTION: (np.log(300_000), 0.9),
    EventType.EXECUTION_DELIVERY: (np.log(100_000), 0.6),
}

# 业务条线 → 业务规模权重（用于损失事件分配与损益量级，示意值）
LINE_WEIGHT: dict[BusinessLine, float] = {
    BusinessLine.CORPORATE_FINANCE: 0.08,
    BusinessLine.TRADING_SALES: 0.10,
    BusinessLine.RETAIL_BANKING: 0.28,
    BusinessLine.COMMERCIAL_BANKING: 0.16,
    BusinessLine.PAYMENT_SETTLEMENT: 0.12,
    BusinessLine.AGENCY_SERVICES: 0.10,
    BusinessLine.ASSET_MANAGEMENT: 0.08,
    BusinessLine.RETAIL_BROKERAGE: 0.08,
}

# 关键风险指标模板（名称 → 危险方向）
KRI_TEMPLATES = [
    ("系统可用率", "lower"),
    ("交易失败率", "higher"),
    ("员工流失率", "higher"),
    ("内部欺诈事件数", "higher"),
    ("投诉处理时长", "higher"),
    ("对账差异笔数", "higher"),
    ("数据备份成功率", "lower"),
    ("审计整改完成率", "lower"),
    ("权限越权访问次数", "higher"),
    ("业务中断时长", "higher"),
]


@dataclass
class OpriskSimulationConfig:
    """操作风险模拟数据生成配置"""

    n_years: int = 3
    """损益表年数（同时也是损失事件时间跨度）"""
    n_events: int = 500
    """损失事件笔数"""
    n_units: int = 12
    """RCSA 评估单元数"""
    n_kris: int = 30
    """关键风险指标条数"""
    n_scenarios: int = 20
    """情景分析情景条数"""
    seed: int = 42
    """随机种子（固定可复现）"""
    income_scale: float = 1.0e9
    """损益表各科目量级（元）"""

    def __post_init__(self):
        if self.n_years < 1:
            raise ValueError(f"n_years 至少为 1，当前为 {self.n_years}")
        if self.n_events < 1:
            raise ValueError(f"n_events 至少为 1，当前为 {self.n_events}")


@dataclass
class OpriskSimulationResult:
    """操作风险模拟数据集（四大工具 + 资本计量所需的全部输入）"""

    loss_events: pd.DataFrame
    """损失事件明细（event_id / biz_line / event_type / loss_amount / recovery_amount / 日期）"""
    rcsa_records: pd.DataFrame
    """RCSA 自评估明细（unit_id / biz_line / risk_category / 固有风险 / 控制有效性）"""
    kri_records: pd.DataFrame
    """KRI 指标明细（kri_id / name / biz_line / value / 阈值 / direction）"""
    scenarios: pd.DataFrame
    """情景分析情景定义（scenario_id / name / 频率 / 严重度参数）"""
    income_statement: pd.DataFrame
    """损益表单年记录（利息/分红/手续费/其他/交易与银行账簿损益）"""
    config: OpriskSimulationConfig
    """生成配置"""

    def summary(self) -> dict:
        """返回数据集摘要（供 CLI / 前端展示）。"""
        return {
            "n_events": int(len(self.loss_events)),
            "total_loss": float(self.loss_events["loss_amount"].sum()),
            "net_loss": float((self.loss_events["loss_amount"] - self.loss_events["recovery_amount"]).sum()),
            "n_units": int(self.rcsa_records["unit_id"].nunique()),
            "n_rcsa_records": int(len(self.rcsa_records)),
            "n_kris": int(len(self.kri_records)),
            "n_scenarios": int(len(self.scenarios)),
            "n_years": int(self.config.n_years),
            "gross_income_total": float(self.income_statement["gross_income"].sum())
            if "gross_income" in self.income_statement.columns
            else 0.0,
        }


def _weights(items: list, lookup: dict) -> list[float]:
    """按 lookup 中的权重，将 items 映射为归一化概率列表。"""
    raw = [lookup[item] for item in items]
    total = sum(raw)
    return [w / total for w in raw]


def _generate_loss_events(rng: np.random.Generator, config: OpriskSimulationConfig) -> pd.DataFrame:
    """生成损失事件明细（LDC 输入）。"""
    event_types = list(EventType)
    biz_lines = list(BusinessLine)
    type_weights = _weights(event_types, EVENT_FREQUENCY)
    line_weights = _weights(biz_lines, LINE_WEIGHT)

    n = config.n_events
    # 抽样事件类型与业务条线（用索引抽样，避免 numpy 将 Enum 成员字符串化）
    type_idx = rng.choice(len(event_types), size=n, p=type_weights)
    line_idx = rng.choice(len(biz_lines), size=n, p=line_weights)
    sampled_types = [event_types[int(i)] for i in type_idx]
    sampled_lines = [biz_lines[int(i)] for i in line_idx]

    # 逐笔抽样严重度（对数正态），不同事件类型参数不同
    loss_amounts = np.zeros(n)
    for i, event_type in enumerate(sampled_types):
        mu, sigma = EVENT_SEVERITY[event_type]
        loss_amounts[i] = rng.lognormal(mu, sigma)
    loss_amounts = np.round(loss_amounts, 2)

    # 追回金额：损失金额的 0~50%
    recovery_amounts = np.round(loss_amounts * rng.uniform(0.0, 0.5, size=n), 2)

    # 发生日期：BASE_YEAR 起 n_years 内随机；发现日期滞后 0~90 天
    start = pd.Timestamp(f"{BASE_YEAR}-01-01")
    occur_days = rng.integers(0, config.n_years * 365, size=n)
    occur_dates = start + pd.to_timedelta(occur_days, unit="D")
    discover_dates = occur_dates + pd.to_timedelta(rng.integers(0, 90, size=n), unit="D")

    return pd.DataFrame(
        {
            "event_id": [f"EVT_{i:05d}" for i in range(n)],
            "biz_line": [line.value for line in sampled_lines],
            "event_type": [et.value for et in sampled_types],
            "loss_amount": loss_amounts,
            "recovery_amount": recovery_amounts,
            "occurrence_date": occur_dates.strftime("%Y-%m-%d"),
            "discovery_date": discover_dates.strftime("%Y-%m-%d"),
            "description": [f"{et.value}（模拟事件 {i:05d}）" for i, et in enumerate(sampled_types)],
        }
    )


def _generate_rcsa(rng: np.random.Generator, config: OpriskSimulationConfig) -> pd.DataFrame:
    """生成 RCSA 自评估明细（评估单元 × 风险类别）。"""
    biz_lines = list(BusinessLine)
    risk_categories = list(EventType)
    rows = []
    for unit_idx in range(config.n_units):
        unit_id = f"UNIT_{unit_idx + 1:03d}"
        biz_line = biz_lines[unit_idx % len(biz_lines)]
        for category in risk_categories:
            rows.append(
                {
                    "unit_id": unit_id,
                    "biz_line": biz_line.value,
                    "risk_category": category.value,
                    # 固有风险 1~5；控制有效性 1~5（5=最强）
                    "inherent_risk": int(rng.integers(1, 6)),
                    "control_effectiveness": int(rng.integers(1, 6)),
                }
            )
    return pd.DataFrame(rows)


def _generate_kri(rng: np.random.Generator, config: OpriskSimulationConfig) -> pd.DataFrame:
    """生成关键风险指标明细（KRI 输入）。"""
    biz_lines = list(BusinessLine)
    rows = []
    for i in range(config.n_kris):
        name, direction = KRI_TEMPLATES[i % len(KRI_TEMPLATES)]
        biz_line = biz_lines[i % len(biz_lines)]
        if direction == "lower":
            # 低向指标（如系统可用率）：当前值偏高为优，阈值低于当前值
            base = rng.uniform(80.0, 100.0)
            value = base * rng.uniform(0.80, 1.02)
            warning = base * 0.85
            critical = base * 0.80
        else:
            # 高向指标（如交易失败率）：当前值偏低为优，阈值高于当前值
            base = rng.uniform(1.0, 100.0)
            value = base * rng.uniform(0.6, 1.4)
            warning = base * 1.15
            critical = base * 1.35
        rows.append(
            {
                "kri_id": f"KRI_{i + 1:03d}",
                "name": name,
                "biz_line": biz_line.value,
                "value": round(value, 4),
                "threshold_warning": round(warning, 4),
                "threshold_critical": round(critical, 4),
                "direction": direction,
            }
        )
    return pd.DataFrame(rows)


def _generate_scenarios(rng: np.random.Generator, config: OpriskSimulationConfig) -> pd.DataFrame:
    """生成情景分析情景定义。"""
    biz_lines = list(BusinessLine)
    event_types = list(EventType)
    rows = []
    for i in range(config.n_scenarios):
        event_type = event_types[i % len(event_types)]
        rows.append(
            {
                "scenario_id": f"SCN_{i + 1:03d}",
                "name": f"{event_type.value}极端情景",
                "biz_line": biz_lines[i % len(biz_lines)].value,
                "event_type": event_type.value,
                "frequency": round(float(rng.uniform(0.1, 5.0)), 4),
                "severity_mu": round(float(rng.uniform(np.log(100_000), np.log(50_000_000))), 6),
                "severity_sigma": round(float(rng.uniform(0.5, 2.0)), 6),
            }
        )
    return pd.DataFrame(rows)


def _generate_income_statement(rng: np.random.Generator, config: OpriskSimulationConfig) -> pd.DataFrame:
    """生成损益表单年记录（基本指标法 / 新标准法输入）。"""
    scale = config.income_scale
    rows = []
    for year in range(BASE_YEAR, BASE_YEAR + config.n_years):
        interest_income = scale * rng.lognormal(0.0, 0.10)
        interest_expense = interest_income * rng.uniform(0.55, 0.70)
        dividend_income = scale * 0.02 * rng.lognormal(0.0, 0.20)
        dividend_expense = dividend_income * rng.uniform(0.30, 0.60)
        fee_income = scale * 0.15 * rng.lognormal(0.0, 0.15)
        other_income = scale * 0.08 * rng.lognormal(0.0, 0.20)
        # 交易/银行账簿净损益可为正负（新标准法 FC 取绝对值）
        trading_pnl = scale * 0.05 * rng.normal(0.0, 1.0)
        banking_pnl = scale * 0.03 * rng.normal(0.0, 1.0)
        rows.append(
            {
                "year": year,
                "interest_income": round(interest_income, 2),
                "interest_expense": round(interest_expense, 2),
                "dividend_income": round(dividend_income, 2),
                "dividend_expense": round(dividend_expense, 2),
                "fee_income": round(fee_income, 2),
                "other_income": round(other_income, 2),
                "trading_pnl": round(trading_pnl, 2),
                "banking_pnl": round(banking_pnl, 2),
            }
        )
    return pd.DataFrame(rows)


def generate_oprisk_data(config: OpriskSimulationConfig = None) -> OpriskSimulationResult:
    """生成全套操作风险模拟数据集。

    参数:
        config: 生成配置，缺省使用 OpriskSimulationConfig()。

    返回:
        OpriskSimulationResult: 含损失事件 / RCSA / KRI / 情景 / 损益表五个 DataFrame。
    """
    config = config or OpriskSimulationConfig()
    rng = np.random.default_rng(config.seed)

    loss_events = _generate_loss_events(rng, config)
    rcsa_records = _generate_rcsa(rng, config)
    kri_records = _generate_kri(rng, config)
    scenarios = _generate_scenarios(rng, config)
    income_statement = _generate_income_statement(rng, config)

    # 附加毛收入列（基本指标法直接使用）
    income_statement["gross_income"] = (
        income_statement["interest_income"]
        - income_statement["interest_expense"]
        + income_statement["dividend_income"]
        - income_statement["dividend_expense"]
        + income_statement["fee_income"]
        + income_statement["other_income"]
    )

    logger.info(
        "模拟数据生成完成：损失事件 %d 笔 / RCSA %d 条 / KRI %d 条 / 情景 %d 条 / 损益表 %d 年",
        len(loss_events),
        len(rcsa_records),
        len(kri_records),
        len(scenarios),
        len(income_statement),
    )
    return OpriskSimulationResult(
        loss_events=loss_events,
        rcsa_records=rcsa_records,
        kri_records=kri_records,
        scenarios=scenarios,
        income_statement=income_statement,
        config=config,
    )


def save_to_csv(result: OpriskSimulationResult, output_dir: str) -> dict:
    """将模拟数据集导出为 CSV，返回各文件路径。"""
    os.makedirs(output_dir, exist_ok=True)
    paths = {
        "loss_events": os.path.join(output_dir, "loss_events.csv"),
        "rcsa_records": os.path.join(output_dir, "rcsa_records.csv"),
        "kri_records": os.path.join(output_dir, "kri_records.csv"),
        "scenarios": os.path.join(output_dir, "scenarios.csv"),
        "income_statement": os.path.join(output_dir, "income_statement.csv"),
    }
    result.loss_events.to_csv(paths["loss_events"], index=False, encoding="utf-8-sig")
    result.rcsa_records.to_csv(paths["rcsa_records"], index=False, encoding="utf-8-sig")
    result.kri_records.to_csv(paths["kri_records"], index=False, encoding="utf-8-sig")
    result.scenarios.to_csv(paths["scenarios"], index=False, encoding="utf-8-sig")
    result.income_statement.to_csv(paths["income_statement"], index=False, encoding="utf-8-sig")
    return paths
