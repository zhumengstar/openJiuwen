"""
滚动窗口测算模块
支持 60/120 日滚动窗口 CAPM 估计，输出 α、β、R² 时序曲线。
用于识别组合风险敞口的动态变化，避免单点数据失真。
"""

import logging

import pandas as pd

from .capm_calculator import run_capm_regression

logger = logging.getLogger(__name__)

TRADING_DAYS_PER_YEAR = 252


def rolling_capm(
    portfolio_returns: pd.Series,
    benchmark_returns: pd.Series,
    window: int = 60,
    risk_free_rate: pd.Series = None,
    use_robust: bool = True,
) -> pd.DataFrame:
    """
    滚动窗口 CAPM 估计，输出 α、β、R² 时序

    参数:
        portfolio_returns: 组合日收益率序列
        benchmark_returns: 基准日收益率序列
        window: 滚动窗口大小（交易日），默认60
        risk_free_rate: 无风险利率序列
        use_robust: 是否使用 Newey-West HAC

    返回:
        DataFrame: 包含以下列的滚动指标
            - alpha: 年化 Alpha
            - beta: Beta 系数
            - r_squared: R²
            - alpha_t_stat: Alpha t统计量
            - beta_t_stat: Beta t统计量
            - residual_std_annual: 年化残差标准差
            - systematic_ratio: 系统性风险占比
            索引为窗口结束日期
    """
    min_periods = int(window * 0.8)

    if len(portfolio_returns) < min_periods:
        raise ValueError(f"数据不足: 需要至少 {min_periods} 个交易日，当前仅 {len(portfolio_returns)} 个")

    # 对齐数据
    data = pd.DataFrame(
        {
            "rp": portfolio_returns,
            "rm": benchmark_returns,
        }
    )
    if risk_free_rate is not None:
        data["rf"] = risk_free_rate

    data = data.dropna()
    n = len(data)

    results = []
    dates = []

    for end_idx in range(min_periods, n + 1):
        start_idx = max(0, end_idx - window)
        window_data = data.iloc[start_idx:end_idx]

        if len(window_data) < min_periods:
            continue

        try:
            rf_series = window_data["rf"] if "rf" in window_data.columns else None
            capm = run_capm_regression(
                portfolio_returns=window_data["rp"],
                benchmark_returns=window_data["rm"],
                risk_free_rate=rf_series,
                use_robust=use_robust,
            )

            # 计算系统性风险占比
            market_var = window_data["rm"].var() * TRADING_DAYS_PER_YEAR
            total_var = window_data["rp"].var() * TRADING_DAYS_PER_YEAR
            sys_ratio = (capm.beta**2) * market_var / total_var if total_var > 0 else 0

            results.append(
                {
                    "alpha": capm.alpha,
                    "beta": capm.beta,
                    "r_squared": capm.r_squared,
                    "alpha_t_stat": capm.alpha_t_stat,
                    "beta_t_stat": capm.beta_t_stat,
                    "residual_std_annual": capm.residual_std_annual,
                    "systematic_ratio": min(sys_ratio, 1.0),  # 截断到 [0, 1]
                }
            )
            dates.append(window_data.index[-1])

        except Exception as e:
            logger.warning(f"滚动窗口 {window_data.index[-1].date()} 计算失败: {e}")
            continue

    if not results:
        raise RuntimeError("所有滚动窗口计算均失败")

    df = pd.DataFrame(results, index=dates)
    df.index.name = "window_end_date"

    logger.info(
        f"滚动窗口测算完成: window={window}天, "
        f"共{len(df)}个窗口, "
        f"β均值={df['beta'].mean():.4f}, "
        f"β标准差={df['beta'].std():.4f}"
    )
    return df


def detect_beta_regime_change(
    rolling_df: pd.DataFrame,
    threshold: float = 0.3,
) -> list[dict]:
    """
    检测 Beta 显著变化的区间（风格切换）

    参数:
        rolling_df: rolling_capm 输出
        threshold: Beta 变化阈值，超过此值视为风格切换

    返回:
        list[dict]: 每次风格切换的详情
    """
    if len(rolling_df) < 2:
        return []

    betas = rolling_df["beta"].values
    changes = []
    prev_beta = betas[0]

    for i in range(1, len(betas)):
        delta = abs(betas[i] - prev_beta)
        if delta > threshold:
            changes.append(
                {
                    "date": str(rolling_df.index[i].date()),
                    "beta_before": round(prev_beta, 4),
                    "beta_after": round(betas[i], 4),
                    "change": round(betas[i] - prev_beta, 4),
                    "interpretation": ("风险偏好上升" if betas[i] > prev_beta else "风险偏好下降"),
                }
            )
        prev_beta = betas[i]

    return changes


def summarize_rolling_results(rolling_df: pd.DataFrame) -> dict:
    """
    汇总滚动窗口结果的关键统计量

    返回:
        dict: 汇总统计
    """
    if rolling_df.empty:
        return {}

    return {
        "beta_mean": round(rolling_df["beta"].mean(), 4),
        "beta_std": round(rolling_df["beta"].std(), 4),
        "beta_min": round(rolling_df["beta"].min(), 4),
        "beta_max": round(rolling_df["beta"].max(), 4),
        "beta_latest": round(rolling_df["beta"].iloc[-1], 4),
        "beta_trend": ("上升" if rolling_df["beta"].iloc[-1] > rolling_df["beta"].iloc[0] else "下降"),
        "alpha_mean": round(rolling_df["alpha"].mean(), 4),
        "alpha_latest": round(rolling_df["alpha"].iloc[-1], 4),
        "r_squared_mean": round(rolling_df["r_squared"].mean(), 4),
        "r_squared_latest": round(rolling_df["r_squared"].iloc[-1], 4),
        "beta_stability": (
            "稳定" if rolling_df["beta"].std() < 0.15 else "较稳定" if rolling_df["beta"].std() < 0.3 else "不稳定"
        ),
    }
