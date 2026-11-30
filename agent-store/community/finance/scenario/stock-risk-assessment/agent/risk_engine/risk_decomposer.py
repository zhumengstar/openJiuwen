"""
风险拆解模块
将组合总风险分解为系统性风险（市场驱动）与非系统性风险（个股特质）。
总风险 = 系统性风险 + 非系统性风险
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

TRADING_DAYS_PER_YEAR = 252


@dataclass
class RiskDecomposition:
    """风险拆解结果"""

    # 波动率（年化标准差）
    total_volatility: float  # 总风险（组合收益年化波动率）
    systematic_volatility: float  # 系统性风险（β × σ_m）
    idiosyncratic_volatility: float  # 非系统性风险（特质风险）

    # 方差
    total_variance: float  # 总方差（年化）
    systematic_variance: float  # 系统性方差
    idiosyncratic_variance: float  # 非系统性方差

    # 比例
    systematic_ratio: float  # 系统性风险占比
    idiosyncratic_ratio: float  # 非系统性风险占比

    # 市场
    market_volatility: float  # 市场基准年化波动率
    beta: float  # 使用的Beta值

    def to_dict(self) -> dict:
        """转为字典"""
        return {
            "total_volatility": round(self.total_volatility, 4),
            "systematic_volatility": round(self.systematic_volatility, 4),
            "idiosyncratic_volatility": round(self.idiosyncratic_volatility, 4),
            "total_variance": round(self.total_variance, 6),
            "systematic_variance": round(self.systematic_variance, 6),
            "idiosyncratic_variance": round(self.idiosyncratic_variance, 6),
            "systematic_ratio": round(self.systematic_ratio, 4),
            "idiosyncratic_ratio": round(self.idiosyncratic_ratio, 4),
            "market_volatility": round(self.market_volatility, 4),
            "beta": round(self.beta, 4),
        }


def decompose_risk(
    portfolio_returns: pd.Series,
    benchmark_returns: pd.Series,
    beta: float,
    residual_std: float | None = None,
) -> RiskDecomposition:
    """
    风险拆解：将组合总风险分解为系统性与非系统性风险

    核心公式:
        σ²_p = β² × σ²_m + σ²_ε
        总风险 = 系统性风险 + 非系统性风险
        非系统性风险占比 = σ²_ε / σ²_p

    参数:
        portfolio_returns: 组合日收益率序列
        benchmark_returns: 基准日收益率序列
        beta: CAPM回归得到的Beta系数
        residual_std: 残差标准差（日度），若不提供则从数据中计算

    返回:
        RiskDecomposition: 风险拆解结果
    """
    # 对齐数据
    data = pd.DataFrame(
        {
            "rp": portfolio_returns,
            "rm": benchmark_returns,
        }
    ).dropna()

    if len(data) < 10:
        raise ValueError(f"有效数据不足（{len(data)}），需要至少10个观测值")

    n = len(data)

    # 年化市场波动率
    market_vol_daily = data["rm"].std()
    market_vol_annual = market_vol_daily * np.sqrt(TRADING_DAYS_PER_YEAR)

    # 系统性风险 = |β| × σ_m
    systematic_vol_annual = abs(beta) * market_vol_annual
    systematic_var_annual = (beta**2) * (market_vol_daily**2) * TRADING_DAYS_PER_YEAR

    # 组合总风险
    portfolio_vol_daily = data["rp"].std()
    portfolio_vol_annual = portfolio_vol_daily * np.sqrt(TRADING_DAYS_PER_YEAR)
    total_var_annual = (portfolio_vol_daily**2) * TRADING_DAYS_PER_YEAR

    # 非系统性风险
    if residual_std is not None:
        # 使用CAPM回归残差标准差
        idiosyncratic_vol_annual = residual_std * np.sqrt(TRADING_DAYS_PER_YEAR)
        idiosyncratic_var_annual = (residual_std**2) * TRADING_DAYS_PER_YEAR
    else:
        # 从总方差与系统性方差的差推算
        idiosyncratic_var_annual = max(0, total_var_annual - systematic_var_annual)
        idiosyncratic_vol_annual = np.sqrt(idiosyncratic_var_annual)

    # 比例计算（确保总和为1）
    if total_var_annual > 0:
        # 当系统性方差超过总方差时（样本中CAPM不完全成立），
        # 将非系统性方差置为0，系统性比例截断为1
        raw_sys_ratio = systematic_var_annual / total_var_annual
        if raw_sys_ratio > 1.0:
            systematic_ratio = 1.0
            idiosyncratic_ratio = 0.0
            idiosyncratic_var_annual = 0.0
            idiosyncratic_vol_annual = 0.0
        else:
            systematic_ratio = raw_sys_ratio
            idiosyncratic_ratio = idiosyncratic_var_annual / total_var_annual
    else:
        systematic_ratio = 0.0
        idiosyncratic_ratio = 0.0

    result = RiskDecomposition(
        total_volatility=portfolio_vol_annual,
        systematic_volatility=systematic_vol_annual,
        idiosyncratic_volatility=idiosyncratic_vol_annual,
        total_variance=total_var_annual,
        systematic_variance=systematic_var_annual,
        idiosyncratic_variance=idiosyncratic_var_annual,
        systematic_ratio=systematic_ratio,
        idiosyncratic_ratio=idiosyncratic_ratio,
        market_volatility=market_vol_annual,
        beta=beta,
    )

    logger.info(
        f"风险拆解完成: 总风险={portfolio_vol_annual:.4f}, "
        f"系统风险={systematic_vol_annual:.4f}({systematic_ratio:.1%}), "
        f"非系统风险={idiosyncratic_vol_annual:.4f}({idiosyncratic_ratio:.1%})"
    )
    return result


def interpret_risk_decomposition(risk: RiskDecomposition) -> dict:
    """
    解读风险拆解结果

    返回:
        dict: 风险解读
    """
    interpretations = []

    # 系统性风险解读
    if risk.systematic_ratio > 0.8:
        interpretations.append("组合风险主要由市场驱动，风格偏向被动指数跟踪")
    elif risk.systematic_ratio > 0.5:
        interpretations.append("市场风险与个股特质风险较为均衡")
    else:
        interpretations.append("组合风险主要由个股特质驱动，主动管理属性强")

    # 总风险水平解读
    if risk.total_volatility > 0.40:
        interpretations.append("总风险水平高（年化波动>40%），适合高风险偏好投资者")
    elif risk.total_volatility > 0.25:
        interpretations.append("总风险水平中高（年化波动25%-40%）")
    elif risk.total_volatility > 0.15:
        interpretations.append("总风险水平适中（年化波动15%-25%），符合大多数组合特征")
    else:
        interpretations.append("总风险水平低（年化波动<15%），偏稳健保守风格")

    # 特质风险警告
    if risk.idiosyncratic_ratio > 0.5:
        interpretations.append("⚠ 特质风险占比>50%，组合分散度可能不足，建议增加持仓标的或降低单股权重")

    return {
        "summary": "；".join(interpretations),
        "total_risk_level": (
            "高"
            if risk.total_volatility > 0.40
            else "中高"
            if risk.total_volatility > 0.25
            else "适中"
            if risk.total_volatility > 0.15
            else "低"
        ),
        "risk_driver": (
            "市场驱动" if risk.systematic_ratio > 0.7 else "均衡" if risk.systematic_ratio > 0.4 else "特质驱动"
        ),
    }
