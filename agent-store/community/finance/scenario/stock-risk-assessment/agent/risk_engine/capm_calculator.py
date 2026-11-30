"""
CAPM 核心计算模块
基于 OLS 回归估计组合 Alpha 和 Beta，支持 Newey-West HAC 稳健标准误。
公式: R_p - R_f = α + β(R_m - R_f) + ε
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

TRADING_DAYS_PER_YEAR = 252


@dataclass
class CAPMResult:
    """CAPM 回归结果封装"""

    # 核心参数
    alpha: float  # 年化 Alpha（詹森阿尔法）
    beta: float  # Beta 系数
    alpha_daily: float  # 日度 Alpha
    beta_daily: float = None  # 与 beta 相同，此处为API统一

    # 统计检验
    alpha_t_stat: float = None  # Alpha t统计量
    alpha_p_value: float = None  # Alpha p值
    beta_t_stat: float = None  # Beta t统计量
    beta_p_value: float = None  # Beta p值

    # 拟合优度
    r_squared: float = None  # R²
    adj_r_squared: float = None  # 调整R²
    f_statistic: float = None  # F统计量
    f_p_value: float = None  # F检验p值

    # 残差分析
    residual_mean: float = None  # 残差均值
    residual_std: float = None  # 残差标准差（日度）
    residual_std_annual: float = None  # 残差标准差（年化）
    dw_statistic: float = None  # Durbin-Watson 统计量（自相关检测）

    # 回归方法
    regression_method: str = "OLS"  # OLS / HAC
    n_observations: int = 0  # 观测数

    # 诊断
    alpha_significant: bool = False  # Alpha是否统计显著
    beta_significant: bool = False  # Beta是否统计显著

    def __post_init__(self):
        """派生字段初始化"""
        if self.beta_daily is None:
            self.beta_daily = self.beta

    def to_dict(self) -> dict:
        """转为字典，方便JSON序列化"""
        return {
            "alpha": round(self.alpha, 6),
            "alpha_daily": round(self.alpha_daily, 8),
            "beta": round(self.beta, 4),
            "alpha_t_stat": round(self.alpha_t_stat, 4) if self.alpha_t_stat is not None else None,
            "alpha_p_value": round(self.alpha_p_value, 6) if self.alpha_p_value is not None else None,
            "beta_t_stat": round(self.beta_t_stat, 4) if self.beta_t_stat is not None else None,
            "beta_p_value": round(self.beta_p_value, 6) if self.beta_p_value is not None else None,
            "r_squared": round(self.r_squared, 4) if self.r_squared is not None else None,
            "adj_r_squared": round(self.adj_r_squared, 4) if self.adj_r_squared is not None else None,
            "residual_std_annual": round(self.residual_std_annual, 4) if self.residual_std_annual is not None else None,
            "dw_statistic": round(self.dw_statistic, 4) if self.dw_statistic is not None else None,
            "regression_method": self.regression_method,
            "n_observations": self.n_observations,
            "alpha_significant": bool(self.alpha_significant),
            "beta_significant": bool(self.beta_significant),
        }


def run_capm_regression(
    portfolio_returns: pd.Series,
    benchmark_returns: pd.Series,
    risk_free_rate: pd.Series = None,
    use_robust: bool = True,
    significance_level: float = 0.05,
) -> CAPMResult:
    """
    CAPM 核心回归: R_p - R_f = α + β(R_m - R_f) + ε

    参数:
        portfolio_returns: 组合日收益率序列
        benchmark_returns: 基准日收益率序列
        risk_free_rate: 无风险利率序列（日度，年化值），若为None则假设rf=0
        use_robust: 是否使用 Newey-West HAC 稳健标准误
        significance_level: 显著性水平

    返回:
        CAPMResult: 完整回归结果
    """
    try:
        import statsmodels.api as sm
    except ImportError as e:
        raise ImportError("需要安装 statsmodels: pip install statsmodels") from e

    # 对齐数据
    data = pd.DataFrame(
        {
            "rp": portfolio_returns,
            "rm": benchmark_returns,
        }
    )
    if risk_free_rate is not None:
        data["rf"] = risk_free_rate
        # 日度化无风险利率
        data["rf_daily"] = data["rf"] / TRADING_DAYS_PER_YEAR
    else:
        data["rf_daily"] = 0.0

    data = data.dropna()
    if len(data) < 20:
        raise ValueError(f"有效数据点不足（{len(data)}），需要至少20个观测值")

    # 超额收益
    data["y"] = data["rp"] - data["rf_daily"]  # R_p - R_f
    data["x"] = data["rm"] - data["rf_daily"]  # R_m - R_f

    n = len(data)

    # 添加常数项（Alpha）
    exog = sm.add_constant(data["x"])
    endog = data["y"]

    # OLS 回归
    if use_robust:
        # Newey-West HAC 稳健标准误
        try:
            model = sm.OLS(endog, exog).fit(
                cov_type="HAC",
                cov_kwds={"maxlags": 2},
            )
            method_name = "HAC(maxlags=2)"
        except Exception:
            # HAC 失败时回退到普通OLS
            logger.warning("HAC回归失败，回退到普通OLS")
            model = sm.OLS(endog, exog).fit()
            method_name = "OLS(fallback)"
    else:
        model = sm.OLS(endog, exog).fit()
        method_name = "OLS"

    # 提取参数
    alpha_daily = model.params["const"]
    beta = model.params["x"]

    # 年化Alpha
    alpha_annual = alpha_daily * TRADING_DAYS_PER_YEAR

    # 统计检验
    alpha_t = model.tvalues.get("const", np.nan)
    alpha_p = model.pvalues.get("const", np.nan)
    beta_t = model.tvalues.get("x", np.nan)
    beta_p = model.pvalues.get("x", np.nan)

    # 拟合优度
    r2 = model.rsquared
    adj_r2 = model.rsquared_adj
    f_stat = model.fvalue
    f_pval = model.f_pvalue

    # 残差分析
    residuals = model.resid
    resid_std_daily = residuals.std()
    resid_std_annual = resid_std_daily * np.sqrt(TRADING_DAYS_PER_YEAR)

    # Durbin-Watson 统计量
    dw = _compute_dw_statistic(residuals)

    # 显著性判定
    alpha_sig = bool(alpha_p < significance_level) if not np.isnan(alpha_p) else False
    beta_sig = bool(beta_p < significance_level) if not np.isnan(beta_p) else False

    result = CAPMResult(
        alpha=alpha_annual,
        alpha_daily=alpha_daily,
        beta=beta,
        beta_daily=beta,
        alpha_t_stat=alpha_t,
        alpha_p_value=alpha_p,
        beta_t_stat=beta_t,
        beta_p_value=beta_p,
        r_squared=r2,
        adj_r_squared=adj_r2,
        f_statistic=f_stat,
        f_p_value=f_pval,
        residual_mean=residuals.mean(),
        residual_std=resid_std_daily,
        residual_std_annual=resid_std_annual,
        dw_statistic=dw,
        regression_method=method_name,
        n_observations=n,
        alpha_significant=alpha_sig,
        beta_significant=beta_sig,
    )

    logger.info(f"CAPM回归完成 [{method_name}]: α(年化)={alpha_annual:.4f}, β={beta:.4f}, R²={r2:.4f}, n={n}")
    return result


def _compute_dw_statistic(residuals: np.ndarray) -> float:
    """计算 Durbin-Watson 自相关统计量"""
    if len(residuals) < 2:
        return np.nan
    diff = np.diff(residuals)
    numerator = np.sum(diff**2)
    denominator = np.sum(residuals**2)
    if denominator == 0:
        return np.nan
    return numerator / denominator


def compute_beta_confidence_interval(
    capm_result: CAPMResult,
    confidence_level: float = 0.95,
) -> dict:
    """
    计算 Beta 的置信区间（基于t分布近似）

    参数:
        capm_result: CAPM回归结果
        confidence_level: 置信水平

    返回:
        dict: {"lower": ..., "upper": ..., "confidence_level": ...}
    """
    from scipy import stats

    se_beta = capm_result.beta / capm_result.beta_t_stat if capm_result.beta_t_stat != 0 else np.nan
    if np.isnan(se_beta):
        return {"lower": None, "upper": None, "confidence_level": confidence_level}

    df = capm_result.n_observations - 2  # 自由度
    t_crit = stats.t.ppf(1 - (1 - confidence_level) / 2, df)

    lower = capm_result.beta - t_crit * se_beta
    upper = capm_result.beta + t_crit * se_beta

    return {
        "lower": round(lower, 4),
        "upper": round(upper, 4),
        "confidence_level": confidence_level,
    }


def interpret_beta(beta: float) -> dict:
    """
    解读 Beta 值的含义

    返回:
        dict: {"level": str, "description": str}
    """
    if beta < 0:
        return {"level": "反向", "description": "组合与市场走势反向，可能持有反向ETF或做空策略"}
    elif beta < 0.3:
        return {"level": "极低风险", "description": "组合波动极小，与市场关联度低，防御性极强"}
    elif beta < 0.7:
        return {"level": "低风险", "description": "组合防御性强，波动显著小于市场"}
    elif beta < 0.9:
        return {"level": "中低风险", "description": "组合偏防御，波动略小于市场"}
    elif beta <= 1.1:
        return {"level": "市场同步", "description": "组合波动与市场基本同步，风险适中"}
    elif beta <= 1.5:
        return {"level": "中高风险", "description": "组合进攻性强，波动显著大于市场"}
    else:
        return {"level": "高风险", "description": "组合风险敞口较大，高度放大市场波动"}


def interpret_alpha(alpha_annual: float) -> dict:
    """
    解读 Alpha 值的含义

    返回:
        dict: {"level": str, "description": str}
    """
    if alpha_annual > 0.10:
        return {"level": "优秀", "description": f"年化超额收益 {alpha_annual:.1%}，选股/择时能力突出"}
    elif alpha_annual > 0.03:
        return {"level": "良好", "description": f"年化超额收益 {alpha_annual:.1%}，存在正向选股能力"}
    elif alpha_annual > 0:
        return {"level": "一般", "description": f"年化超额收益 {alpha_annual:.1%}，超额收益有限"}
    elif alpha_annual > -0.03:
        return {"level": "较弱", "description": f"年化超额收益 {alpha_annual:.1%}，跑输被动指数"}
    else:
        return {"level": "差", "description": f"年化超额收益 {alpha_annual:.1%}，持仓性价比显著低于被动指数"}
