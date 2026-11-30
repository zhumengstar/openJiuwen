"""
操作风险监管资本计量模块 (Regulatory Capital)
============================================

依据金监总局《商业银行资本管理办法》框架，实现两种操作风险监管资本计量方法：

  - 基本指标法（BIA）：K = 近三年正毛收入平均值 × α（α = 15%）
  - 新标准法（TSA / SMA）：ORC = BIC × ILM
      · BI = ILDC + SC + FC（业务指标）
      · BIC：按 BI 分档的边际税率（12% / 15% / 18%）
      · ILM = ln(e − 1 + (LC/BIC)^0.8)（内部损失乘数）
      · LC = 15 × 平均年度损失

【新标准法分量（教学简化口径）】
    ILDC = min(|II|, 2.25%·|IĪ|) + min(|FD|, 2.25%·|FD̄|) + 其他营业收入
    SC   = 3%·max(|手续费及佣金净收入|, 1.5%·|手续费̄|)
    FC   = 12%·(|交易账簿净损益| + |银行账簿净损益|)
    其中 II=利息净收入、FD=分红净收入，̄ 表示近三年均值（绝对值）。

⚠️ 重要声明：
  - 仅实现**国内监管框架**，不实现旧 AMA 高级计量法；
  - 公式为**教学简化**（人民币示意分档、LC 用 15 倍），非监管阈值；
  - 结果仅供学习演示，不可直接用于银行生产合规，不含真实金融机构敏感数据。
"""

import logging
import math
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

# 基本指标法系数
BIA_ALPHA = 0.15


@dataclass
class BiaResult:
    """基本指标法（BIA）计量结果"""

    gross_incomes: list[float]
    """近三年毛收入"""
    positive_incomes: list[float]
    """正毛收入年份（负年份不计入）"""
    alpha: float
    """计量系数"""
    capital: float
    """操作风险资本要求"""

    def summary(self) -> dict:
        """返回 BIA 摘要。"""
        return {
            "method": "基本指标法（BIA）",
            "alpha": float(self.alpha),
            "avg_positive_income": float(np.mean(self.positive_incomes)) if self.positive_incomes else 0.0,
            "capital": float(self.capital),
        }


def compute_bia(gross_incomes: list[float], alpha: float = BIA_ALPHA) -> BiaResult:
    """基本指标法计算操作风险资本。

    参数:
        gross_incomes: 近三年毛收入（元），可为负。
        alpha: 计量系数，默认 15%。

    返回:
        BiaResult: 资本要求。

    口径：K = avg(正毛收入年份) × α；若三年均为负，资本为 0。
    """
    positives = [float(g) for g in gross_incomes if g > 0]
    if not positives:
        logger.info("BIA：近三年毛收入均为负，资本要求为 0")
        return BiaResult([float(g) for g in gross_incomes], [], alpha, 0.0)

    avg_positive = float(np.mean(positives))
    capital = avg_positive * alpha
    logger.info("BIA：正毛收入 %s，均值 %.2f，资本 %.2f", positives, avg_positive, capital)
    return BiaResult([float(g) for g in gross_incomes], positives, alpha, capital)


@dataclass
class TsaConfig:
    """新标准法（TSA）计量配置（教学示意参数）"""

    ildc_cap_ratio: float = 0.0225
    """ILDC 中 II/FD 的封顶比例（2.25%）"""
    sc_rate: float = 0.03
    """SC 计费比例（3%）"""
    sc_floor_ratio: float = 0.015
    """SC 下限比例（1.5%）"""
    fc_rate: float = 0.12
    """FC 计费比例（12%）"""
    loss_multiplier: float = 15.0
    """LC = 平均年损失 × 此倍数（教学简化，15 倍）"""
    bic_threshold_1: float = 10e8
    """BIC 分档阈值 1（人民币示意）"""
    bic_threshold_2: float = 300e8
    """BIC 分档阈值 2（人民币示意）"""
    bic_rate_1: float = 0.12
    """BIC 第一档边际税率"""
    bic_rate_2: float = 0.15
    """BIC 第二档边际税率"""
    bic_rate_3: float = 0.18
    """BIC 第三档边际税率"""


@dataclass
class TsaResult:
    """新标准法（TSA）计量结果"""

    ildc: float
    """利息、租赁和分红部分"""
    sc: float
    """服务部分"""
    fc: float
    """金融部分"""
    bi: float
    """业务指标 BI = ILDC + SC + FC"""
    bic: float
    """业务指标组成部分 BIC"""
    bic_bucket: str
    """BIC 分档"""
    lc: float
    """损失组成部分 LC"""
    ilm: float
    """内部损失乘数 ILM"""
    orc: float
    """操作风险资本 ORC = BIC × ILM"""
    interest_margins: list[float]
    """近三年利息净收入 II"""
    dividend_margins: list[float]
    """近三年分红净收入 FD"""
    fee_incomes: list[float]
    """近三年手续费及佣金净收入"""
    other_incomes: list[float]
    """近三年其他营业收入"""

    def summary(self) -> dict:
        """返回 TSA 摘要。"""
        return {
            "method": "新标准法（TSA）",
            "bi": float(self.bi),
            "bic": float(self.bic),
            "bic_bucket": self.bic_bucket,
            "lc": float(self.lc),
            "ilm": float(self.ilm),
            "orc": float(self.orc),
        }


def _three_year_avg_abs(values: list[float]) -> float:
    """近三年绝对值均值（用于 ILDC / SC 的封顶与下限）。"""
    return float(np.mean(np.abs(values)))


def compute_bic(bi: float, config: TsaConfig) -> dict[str, float]:
    """按 BI 分档计算 BIC（边际税率累进）。

    返回:
        {"bic": float, "bucket": str}
    """
    t1, t2 = config.bic_threshold_1, config.bic_threshold_2
    r1, r2, r3 = config.bic_rate_1, config.bic_rate_2, config.bic_rate_3
    if bi <= t1:
        return {"bic": bi * r1, "bucket": "第一档（≤ 阈值1）"}
    if bi <= t2:
        return {"bic": t1 * r1 + (bi - t1) * r2, "bucket": "第二档（阈值1~阈值2）"}
    return {
        "bic": t1 * r1 + (t2 - t1) * r2 + (bi - t2) * r3,
        "bucket": "第三档（> 阈值2）",
    }


def compute_ilm(lc: float, bic: float) -> float:
    """计算内部损失乘数 ILM = ln(e − 1 + (LC/BIC)^0.8)。"""
    if bic <= 0:
        return 1.0
    ratio = lc / bic
    return float(math.log(math.e - 1 + ratio**0.8))


def annual_loss_totals(loss_events: pd.DataFrame) -> list[float]:
    """按发生年度汇总损失金额，返回按年份升序的年度损失列表。"""
    if loss_events is None or loss_events.empty:
        return []
    years = loss_events["occurrence_date"].str[:4].astype(int)
    return loss_events.assign(year=years).groupby("year")["loss_amount"].sum().sort_index().tolist()


def compute_tsa(
    income_statement: pd.DataFrame,
    annual_losses: list[float],
    config: TsaConfig = None,
) -> TsaResult:
    """新标准法计算操作风险资本（ORC = BIC × ILM）。

    参数:
        income_statement: 损益表（含 interest_income / interest_expense /
            dividend_income / dividend_expense / fee_income / other_income /
            trading_pnl / banking_pnl 列，逐年）。
        annual_losses: 年度操作风险损失金额列表（升序）。
        config: 计量配置。

    返回:
        TsaResult: 含 BI/BIC/ILM/ORC 逐步分量。
    """
    config = config or TsaConfig()

    ii = (income_statement["interest_income"] - income_statement["interest_expense"]).tolist()
    fd = (income_statement["dividend_income"] - income_statement["dividend_expense"]).tolist()
    fee = income_statement["fee_income"].tolist()
    other = income_statement["other_income"].tolist()
    trading = income_statement["trading_pnl"].tolist()
    banking = income_statement["banking_pnl"].tolist()

    # 当前年（最近一年）与三年均值
    ii_last, fd_last = ii[-1], fd[-1]
    fee_last, other_last = fee[-1], other[-1]
    ii_avg = _three_year_avg_abs(ii)
    fd_avg = _three_year_avg_abs(fd)
    fee_avg = _three_year_avg_abs(fee)

    # ILDC：II/FD 封顶到自身三年均值的 2.25%，再加其他营业收入（简化 DI 项）
    ildc_ii = min(abs(ii_last), config.ildc_cap_ratio * ii_avg)
    ildc_fd = min(abs(fd_last), config.ildc_cap_ratio * fd_avg)
    ildc_di = max(other_last, 0.0)
    ildc = ildc_ii + ildc_fd + ildc_di

    # SC：手续费及佣金净收入的 3%，下限为自身三年均值的 1.5%
    sc = config.sc_rate * max(abs(fee_last), config.sc_floor_ratio * fee_avg)

    # FC：交易/银行账簿净损益绝对值的 12%
    fc = config.fc_rate * (abs(trading[-1]) + abs(banking[-1]))

    bi = ildc + sc + fc

    bic_info = compute_bic(bi, config)
    bic = bic_info["bic"]

    avg_loss = float(np.mean(annual_losses)) if annual_losses else 0.0
    lc = config.loss_multiplier * avg_loss

    ilm = compute_ilm(lc, bic)
    orc = bic * ilm

    logger.info(
        "TSA 完成：BI=%.2f (ILDC=%.2f, SC=%.2f, FC=%.2f) BIC=%.2f LC=%.2f ILM=%.4f ORC=%.2f",
        bi,
        ildc,
        sc,
        fc,
        bic,
        lc,
        ilm,
        orc,
    )
    return TsaResult(
        ildc=ildc,
        sc=sc,
        fc=fc,
        bi=bi,
        bic=bic,
        bic_bucket=bic_info["bucket"],
        lc=lc,
        ilm=ilm,
        orc=orc,
        interest_margins=ii,
        dividend_margins=fd,
        fee_incomes=fee,
        other_incomes=other,
    )
