"""
银行 FTP 模拟数据集生成器 (FTP Data Generator)
================================================

【核心模块】生成全套模拟银行业务数据，用于演示 FTP 全流程。

⚠️ 重要声明：本模块生成的全部数据为**随机合成数据**，不含任何真实客户信息，
仅用于教学演示，不得用于任何真实银行业务。

生成三类数据：
  1. 负债端（存款业务）：活期 / 定期（3M/6M/1Y/3Y），含合同利率与客户风险等级
  2. 资产端（贷款业务）：流贷 / 固贷 / 项目贷，含抵质押标志与还款方式
  3. FTP 基准收益率曲线：由 curve_builder 提供，作为合同利率的定价锚

关键设计：客户（cust_id）在存款与贷款之间共享，因此同一个客户可同时拥有
多笔存贷业务，为「客户维度聚合盈利分析」提供数据基础。
"""

import logging
import os
from dataclasses import (
    dataclass,
)

import numpy as np
import pandas as pd

from .curve_builder import (
    YieldCurve,
    build_base_curve,
)

logger = logging.getLogger(__name__)


@dataclass
class FtpSimulationConfig:
    """FTP 模拟数据生成配置参数"""

    n_customers: int = 200
    """客户数量：生成独立客户 ID 的总数"""
    n_deposits: int = 300
    """负债端（存款）业务笔数"""
    n_loans: int = 250
    """资产端（贷款）业务笔数"""
    seed: int = 42
    """随机种子，保证可复现"""
    corporate_ratio: float = 0.30
    """对公客户占比（其余为零售客户）"""
    date_start: str = "2023-01-01"
    """业务起息日最早日期"""
    date_end: str = "2025-01-01"
    """业务起息日最晚日期"""
    # 合同利率相对 FTP 的边际（用于生成合理利差，具体见下）
    deposit_margin_bps: float = 120.0
    """存款合同利率相对 FTP 负债价格的下浮基点（银行付给储户低于 FTP 收入）"""
    loan_margin_bps: float = 180.0
    """贷款合同利率相对 FTP 资产价格的上浮基点（银行向借款人收取高于 FTP 成本）"""


@dataclass
class FtpSimulationResult:
    """FTP 模拟数据生成结果"""

    deposits: pd.DataFrame
    """负债端（存款业务）DataFrame"""
    loans: pd.DataFrame
    """资产端（贷款业务）DataFrame"""
    customers: pd.DataFrame
    """客户主数据（cust_id、cust_type）"""
    curve: YieldCurve
    """FTP 基准收益率曲线"""
    config: FtpSimulationConfig = None

    def summary(self) -> dict:
        """输出汇总统计"""
        return {
            "n_customers": int(self.customers["cust_id"].nunique()),
            "n_deposits": len(self.deposits),
            "n_loans": len(self.loans),
            "deposit_principal_sum": round(float(self.deposits["principal"].sum()), 2),
            "loan_principal_sum": round(float(self.loans["principal"].sum()), 2),
            "curve_tenors": self.curve.labels,
        }


def _build_customers(config: FtpSimulationConfig, rng: np.random.Generator) -> pd.DataFrame:
    """生成客户主数据（cust_id、cust_type、customer_risk_level）。

    风险等级为「客户级」属性：一个客户只有唯一等级，存贷两端共享，
    用于 FTP 风险加点（等级越高信用风险越高），也是「客户风险等级变动」情景的冲击对象。
    """
    cust_ids = [f"CUST_{i + 1:06d}" for i in range(config.n_customers)]
    cust_types = rng.choice(
        ["对公客户", "零售客户"],
        size=config.n_customers,
        p=[config.corporate_ratio, 1.0 - config.corporate_ratio],
    )
    risk_levels = rng.integers(1, 6, size=config.n_customers)
    return pd.DataFrame(
        {
            "cust_id": cust_ids,
            "cust_type": cust_types,
            "customer_risk_level": risk_levels,
        }
    )


def _term_years_for_deposit(deposit_type: str) -> float:
    """存款类型 → 期限（年）。"""
    return {
        "活期": 1.0 / 365.0,
        "定期3M": 3.0 / 12.0,
        "定期6M": 6.0 / 12.0,
        "定期1Y": 1.0,
        "定期3Y": 3.0,
    }[deposit_type]


def _term_years_for_loan(loan_type: str, rng: np.random.Generator) -> float:
    """贷款类型 → 期限（年），流贷短、固贷中、项目贷长。"""
    if loan_type == "流贷":
        return float(rng.uniform(0.5, 1.0))
    if loan_type == "固贷":
        return float(rng.uniform(1.0, 5.0))
    return float(rng.uniform(3.0, 10.0))  # 项目贷


def _generate_deposits(
    customers: pd.DataFrame,
    curve: YieldCurve,
    config: FtpSimulationConfig,
    rng: np.random.Generator,
) -> pd.DataFrame:
    """生成负债端（存款）业务。

    合同利率 = 曲线对应期限利率 - 存款边际 + 噪声，
    使得 FTP 负债价格通常高于合同利率（负债利差为正），但噪声可制造少量负利差。
    """
    deposit_types = ["活期", "定期3M", "定期6M", "定期1Y", "定期3Y"]
    type_probs = [0.25, 0.25, 0.20, 0.20, 0.10]

    cust_id = customers["cust_id"].sample(n=config.n_deposits, replace=True, random_state=rng.integers(0, 2**31)).values

    dep_type = rng.choice(deposit_types, size=config.n_deposits, p=type_probs)

    # 本金：零售客户 1~100 万，对公客户 100 万 ~ 1 亿（对数正态，右偏）
    cust_type_map = customers.set_index("cust_id")["cust_type"]
    risk_map = customers.set_index("cust_id")["customer_risk_level"]
    principals = np.empty(config.n_deposits, dtype=float)
    for i, cid in enumerate(cust_id):
        if cust_type_map.loc[cid] == "对公客户":
            principals[i] = float(np.clip(rng.lognormal(np.log(2000.0), 1.2), 100.0, 10000.0)) * 10000.0
        else:
            principals[i] = float(np.clip(rng.lognormal(np.log(30.0), 1.0), 1.0, 100.0)) * 10000.0

    terms = np.array([_term_years_for_deposit(t) for t in dep_type])

    # 合同利率 = 曲线基准利率 - 存款边际 + 噪声（±40bps），贴近真实利差分布
    base_rates = np.array([curve.interpolate(t) for t in terms])
    noise_bps = rng.normal(0.0, 40.0, size=config.n_deposits)
    contract_rates = base_rates - config.deposit_margin_bps / 10000.0 + noise_bps / 10000.0
    contract_rates = np.clip(contract_rates, 0.0001, 0.08)

    # 客户风险等级 1~5，用于 FTP 加点（等级越高风险越高）
    # 从客户主表 join，保证同一客户在存贷两端风险等级一致
    risk_level = risk_map.loc[cust_id].values

    # 起息日与到期日
    start_dates = pd.to_datetime(config.date_start) + pd.to_timedelta(
        rng.uniform(
            0, (pd.to_datetime(config.date_end) - pd.to_datetime(config.date_start)).days, size=config.n_deposits
        ),
        unit="D",
    )
    maturity_dates = start_dates + pd.to_timedelta(terms * 365.0, unit="D")

    return pd.DataFrame(
        {
            "cust_id": cust_id,
            "biz_id": [f"DEP_{i:06d}" for i in range(config.n_deposits)],
            "cust_type": [cust_type_map.loc[c] for c in cust_id],
            "deposit_type": dep_type,
            "principal": principals,
            "biz_start_date": start_dates,
            "biz_maturity_date": maturity_dates,
            "contract_rate": contract_rates,
            "customer_risk_level": risk_level,
        }
    )


def _generate_loans(
    customers: pd.DataFrame,
    curve: YieldCurve,
    config: FtpSimulationConfig,
    rng: np.random.Generator,
) -> pd.DataFrame:
    """生成资产端（贷款）业务。

    合同利率 = 曲线对应期限利率 + 贷款边际 + 噪声，
    使得 FTP 资产价格通常低于合同利率（资产利差为正），但噪声可制造少量负利差。
    还款方式（repayment_type）用于区分「期限匹配法」与「现金流拆分法」。
    """
    loan_types = ["流贷", "固贷", "项目贷"]
    type_probs = [0.45, 0.35, 0.20]

    cust_id = customers["cust_id"].sample(n=config.n_loans, replace=True, random_state=rng.integers(0, 2**31)).values

    loan_type = rng.choice(loan_types, size=config.n_loans, p=type_probs)

    cust_type_map = customers.set_index("cust_id")["cust_type"]
    risk_map = customers.set_index("cust_id")["customer_risk_level"]
    principals = np.empty(config.n_loans, dtype=float)
    for i, cid in enumerate(cust_id):
        if cust_type_map.loc[cid] == "对公客户":
            principals[i] = float(np.clip(rng.lognormal(np.log(3000.0), 1.0), 200.0, 50000.0)) * 10000.0
        else:
            principals[i] = float(np.clip(rng.lognormal(np.log(50.0), 1.0), 5.0, 500.0)) * 10000.0

    terms = np.array([_term_years_for_loan(t, rng) for t in loan_type])

    base_rates = np.array([curve.interpolate(t) for t in terms])
    noise_bps = rng.normal(0.0, 60.0, size=config.n_loans)
    contract_rates = base_rates + config.loan_margin_bps / 10000.0 + noise_bps / 10000.0
    contract_rates = np.clip(contract_rates, 0.01, 0.15)

    # 客户风险等级从主表 join（与存款端一致，供风险点差与「风险等级变动」情景使用）
    risk_level = risk_map.loc[cust_id].values

    # 抵质押标志：项目贷/固贷多为有抵质押，流贷多为信用
    collateral_flag = np.array([bool(rng.random() < (0.8 if t != "流贷" else 0.3)) for t in loan_type])

    # 还款方式：期限 > 1 年的贷款部分为分期还本（供现金流拆分法演示）
    repayment_type = np.where(
        (terms > 1.0) & (rng.random(size=config.n_loans) < 0.5),
        "分期还本",
        "到期还本",
    )

    start_dates = pd.to_datetime(config.date_start) + pd.to_timedelta(
        rng.uniform(0, (pd.to_datetime(config.date_end) - pd.to_datetime(config.date_start)).days, size=config.n_loans),
        unit="D",
    )
    maturity_dates = start_dates + pd.to_timedelta(terms * 365.0, unit="D")

    return pd.DataFrame(
        {
            "cust_id": cust_id,
            "biz_id": [f"LOAN_{i:06d}" for i in range(config.n_loans)],
            "cust_type": [cust_type_map.loc[c] for c in cust_id],
            "loan_type": loan_type,
            "principal": principals,
            "biz_start_date": start_dates,
            "biz_maturity_date": maturity_dates,
            "contract_rate": contract_rates,
            "customer_risk_level": risk_level,
            "collateral_flag": collateral_flag,
            "repayment_type": repayment_type,
        }
    )


def generate_ftp_data(config: FtpSimulationConfig | None = None) -> FtpSimulationResult:
    """生成全套 FTP 模拟业务数据。

    流程：
      1. 构建基准收益率曲线（curve_builder）
      2. 生成客户主数据（cust_id / cust_type）
      3. 生成负债端存款业务（合同利率锚定曲线）
      4. 生成资产端贷款业务（合同利率锚定曲线）

    参数:
        config: 模拟配置，None 则使用默认参数。

    返回:
        FtpSimulationResult: 包含 deposits、loans、customers、curve。
    """
    if config is None:
        config = FtpSimulationConfig()
    rng = np.random.default_rng(config.seed)

    curve = build_base_curve(seed=config.seed)
    customers = _build_customers(config, rng)
    deposits = _generate_deposits(customers, curve, config, rng)
    loans = _generate_loans(customers, curve, config, rng)

    result = FtpSimulationResult(
        deposits=deposits,
        loans=loans,
        customers=customers,
        curve=curve,
        config=config,
    )
    logger.info(
        "模拟 FTP 数据生成完成: 客户 %d, 存款 %d 笔 (%.0f 万), 贷款 %d 笔 (%.0f 万)",
        config.n_customers,
        len(deposits),
        deposits["principal"].sum() / 10000.0,
        len(loans),
        loans["principal"].sum() / 10000.0,
    )
    return result


def save_to_csv(result: FtpSimulationResult, output_dir: str = "output") -> dict:
    """将模拟数据保存为 CSV 文件。

    参数:
        result: 模拟结果。
        output_dir: 输出目录。

    返回:
        {名称: 文件路径} 字典。
    """
    os.makedirs(output_dir, exist_ok=True)
    paths = {}
    for name, df in [
        ("customers", result.customers),
        ("deposits", result.deposits),
        ("loans", result.loans),
        ("curve", result.curve.rate_table()),
    ]:
        path = os.path.join(output_dir, f"{name}.csv")
        df.to_csv(path, index=False, encoding="utf-8-sig")
        paths[name] = path
    logger.info("模拟数据已保存至: %s", output_dir)
    return paths
