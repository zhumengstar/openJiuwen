"""
模拟数据集生成器 (Entity Risk Simulator)
基于因果机制生成主体财务、债务、经营特征数据，并模拟违约标签。
确保生成的数据具有可预测性，模型训练后 AUC 具备区分度。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class SimulatorConfig:
    """模拟器配置参数"""

    n_samples: int = 5000
    risk_ratio: float = 0.15
    seed: int = 42

    # 财务特征分布参数
    asset_liability_mean: float = 0.55
    asset_liability_std: float = 0.20
    current_ratio_mean: float = 1.5
    current_ratio_std: float = 0.8
    net_profit_growth_mean: float = 0.08
    net_profit_growth_std: float = 0.25
    cashflow_coverage_mean: float = 1.2
    cashflow_coverage_std: float = 0.6

    # 债务特征分布参数
    short_term_debt_mean: float = 5.0  # 亿元
    short_term_debt_std: float = 3.0
    interest_bearing_debt_ratio_mean: float = 0.40
    interest_bearing_debt_ratio_std: float = 0.18
    external_guarantee_mean: float = 1.5  # 亿元
    external_guarantee_std: float = 2.0

    # 经营 & 舆情特征
    revenue_volatility_mean: float = 0.15
    revenue_volatility_std: float = 0.10
    negative_announcements_mean: float = 2.0
    negative_announcements_std: float = 2.5
    equity_pledge_ratio_mean: float = 0.15
    equity_pledge_ratio_std: float = 0.15


@dataclass
class SimulationResult:
    """模拟数据生成结果"""

    data: pd.DataFrame  # 完整数据集（含标签）
    feature_names: list  # 特征名列表
    target_name: str = "is_risk"  # 目标变量名
    risk_count: int = 0  # 风险样本数
    normal_count: int = 0  # 正常样本数
    risk_ratio_actual: float = 0.0  # 实际风险比例
    config: SimulatorConfig | None = None

    def summary(self) -> dict:
        """输出汇总统计"""
        return {
            "total_samples": len(self.data),
            "n_features": len(self.feature_names),
            "risk_count": self.risk_count,
            "normal_count": self.normal_count,
            "risk_ratio": round(self.risk_ratio_actual, 4),
            "feature_names": self.feature_names,
        }


def generate_entity_data(
    config: SimulatorConfig | None = None,
) -> SimulationResult:
    """
    生成模拟主体数据集。

    核心逻辑：
    1. 先生成所有特征的独立分布
    2. 通过因果函数将差指标映射为高风险概率
    3. 按概率抽样生成 y=1（风险事件）标签
    4. 保证数据具备可预测性（模型 AUC > 0.7 预期）

    参数:
        config: 模拟器配置，None 则使用默认参数

    返回:
        SimulationResult: 包含完整数据和元信息
    """
    if config is None:
        config = SimulatorConfig()

    if config.seed is not None:
        np.random.seed(config.seed)

    n = config.n_samples
    cfg = config

    # ==================== Step 1: 生成特征 ====================

    # --- 财务类特征 ---
    asset_liability_ratio = np.random.normal(cfg.asset_liability_mean, cfg.asset_liability_std, n)
    # 资产负债率范围 [0, 1.5]，截断
    asset_liability_ratio = np.clip(asset_liability_ratio, 0.01, 1.5)

    current_ratio = np.random.normal(cfg.current_ratio_mean, cfg.current_ratio_std, n)
    current_ratio = np.clip(current_ratio, 0.05, 5.0)

    net_profit_growth = np.random.normal(cfg.net_profit_growth_mean, cfg.net_profit_growth_std, n)
    net_profit_growth = np.clip(net_profit_growth, -1.0, 1.0)

    cashflow_coverage = np.random.normal(cfg.cashflow_coverage_mean, cfg.cashflow_coverage_std, n)
    cashflow_coverage = np.clip(cashflow_coverage, 0.0, 5.0)

    # --- 债务特征 ---
    short_term_debt = np.random.lognormal(
        mean=np.log(cfg.short_term_debt_mean) - 0.5 * (cfg.short_term_debt_std / cfg.short_term_debt_mean) ** 2,
        sigma=cfg.short_term_debt_std / cfg.short_term_debt_mean,
        size=n,
    )
    short_term_debt = np.clip(short_term_debt, 0.1, 30.0)

    interest_bearing_debt_ratio = np.random.normal(
        cfg.interest_bearing_debt_ratio_mean,
        cfg.interest_bearing_debt_ratio_std,
        n,
    )
    interest_bearing_debt_ratio = np.clip(interest_bearing_debt_ratio, 0.0, 1.0)

    external_guarantee = np.random.lognormal(
        mean=np.log(max(cfg.external_guarantee_mean, 0.01)),
        sigma=cfg.external_guarantee_std / max(cfg.external_guarantee_mean, 0.01),
        size=n,
    )
    external_guarantee = np.clip(external_guarantee, 0.0, 15.0)

    # --- 经营 & 舆情特征 ---
    revenue_volatility = np.random.lognormal(
        mean=np.log(cfg.revenue_volatility_mean),
        sigma=0.6,
        size=n,
    )
    revenue_volatility = np.clip(revenue_volatility, 0.01, 1.0)

    negative_announcements = np.random.poisson(lam=cfg.negative_announcements_mean, size=n).astype(float)
    negative_announcements = np.clip(negative_announcements, 0, 20)

    equity_pledge_ratio = np.random.beta(1.5, 5.0, n)
    equity_pledge_ratio = np.clip(equity_pledge_ratio, 0.0, 1.0)

    # 添加随机缺失（模拟真实数据）
    for arr in [
        asset_liability_ratio,
        current_ratio,
        cashflow_coverage,
        revenue_volatility,
        external_guarantee,
        equity_pledge_ratio,
    ]:
        missing_mask = np.random.random(n) < 0.03
        arr[missing_mask] = np.nan

    # ==================== Step 2: 因果机制生成标签 ====================
    # 核心思想：差的财务/债务指标 → 更高的风险概率

    # 标准化各特征用于计算风险得分
    def safe_zscore(x: np.ndarray) -> np.ndarray:
        """安全的z-score标准化（忽略NaN）"""
        x_nan = np.isnan(x)
        mean_val = np.nanmean(x)
        std_val = np.nanstd(x)
        if std_val == 0:
            std_val = 1.0
        result = (x - mean_val) / std_val
        result[x_nan] = 0  # 缺失值按均值处理
        return result

    # 风险因子（越高越危险）
    risk_score = np.zeros(n)

    # 正向因子：值越高越危险
    risk_score += safe_zscore(asset_liability_ratio) * 1.5  # 高杠杆
    risk_score += safe_zscore(short_term_debt) * 1.2  # 高短期债务
    risk_score += safe_zscore(interest_bearing_debt_ratio) * 1.0
    risk_score += safe_zscore(external_guarantee) * 1.3  # 高对外担保
    risk_score += safe_zscore(revenue_volatility) * 1.0  # 高波动
    risk_score += safe_zscore(negative_announcements) * 1.8  # 负面舆情
    risk_score += safe_zscore(equity_pledge_ratio) * 1.4  # 高质押

    # 负向因子：值越低越危险（反转符号）
    risk_score -= safe_zscore(current_ratio) * 1.3  # 低流动性
    risk_score -= safe_zscore(net_profit_growth) * 1.5  # 低/负增长
    risk_score -= safe_zscore(cashflow_coverage) * 1.6  # 低现金流覆盖

    # 通过 sigmoid 转换为概率
    # 调整截距使正样本比例接近 target ratio
    risk_score_std = np.nanstd(risk_score)
    if risk_score_std == 0:
        risk_score_std = 1.0
    risk_score_normalized = risk_score / risk_score_std

    # 计算截距，使得平均预测概率接近 risk_ratio
    target_log_odds = np.log(cfg.risk_ratio / (1 - cfg.risk_ratio))
    intercept = target_log_odds - np.nanmean(risk_score_normalized)

    linear_predictor = risk_score_normalized + intercept
    prob_risk = 1.0 / (1.0 + np.exp(-linear_predictor))
    prob_risk = np.clip(prob_risk, 0.001, 0.999)

    # 按概率抽样生成标签
    random_draws = np.random.random(n)
    y = (random_draws < prob_risk).astype(int)

    # 如果实际样本数量偏差过大，进行微调
    actual_ratio = y.mean()
    if abs(actual_ratio - cfg.risk_ratio) > 0.05:
        logger.info(f"正样本比例 {actual_ratio:.3f} 偏离目标 {cfg.risk_ratio:.3f}，进行微调")
        # 根据概率排序，重新分配标签
        sorted_idx = np.argsort(prob_risk)[::-1]
        n_risk = int(n * cfg.risk_ratio)
        y = np.zeros(n, dtype=int)
        y[sorted_idx[:n_risk]] = 1

    # ==================== Step 3: 组装数据 ====================

    feature_names = [
        "asset_liability_ratio",
        "current_ratio",
        "net_profit_growth",
        "cashflow_coverage",
        "short_term_debt",
        "interest_bearing_debt_ratio",
        "external_guarantee",
        "revenue_volatility",
        "negative_announcements",
        "equity_pledge_ratio",
    ]

    feature_labels = {
        "asset_liability_ratio": "资产负债率",
        "current_ratio": "流动比率",
        "net_profit_growth": "净利润增速",
        "cashflow_coverage": "现金流覆盖率",
        "short_term_debt": "短期债务规模(亿元)",
        "interest_bearing_debt_ratio": "有息负债占比",
        "external_guarantee": "对外担保余额(亿元)",
        "revenue_volatility": "营收波动率",
        "negative_announcements": "负面公告数量",
        "equity_pledge_ratio": "股权质押比例",
    }

    data = pd.DataFrame(
        {
            "entity_id": [f"DEMO_CUST_{i + 1:06d}" for i in range(n)],
            "asset_liability_ratio": asset_liability_ratio,
            "current_ratio": current_ratio,
            "net_profit_growth": net_profit_growth,
            "cashflow_coverage": cashflow_coverage,
            "short_term_debt": short_term_debt,
            "interest_bearing_debt_ratio": interest_bearing_debt_ratio,
            "external_guarantee": external_guarantee,
            "revenue_volatility": revenue_volatility,
            "negative_announcements": negative_announcements,
            "equity_pledge_ratio": equity_pledge_ratio,
            "is_risk": y,
        }
    )

    # 添加时间列（模拟观测日期）
    data["observation_date"] = pd.date_range(start="2022-01-01", periods=n, freq="D")
    # 打乱时间顺序让数据更真实
    data = data.sample(frac=1, random_state=config.seed).reset_index(drop=True)
    data["observation_date"] = pd.date_range(start="2022-01-01", periods=n, freq="D")

    result = SimulationResult(
        data=data,
        feature_names=feature_names,
        target_name="is_risk",
        risk_count=int(y.sum()),
        normal_count=int(n - y.sum()),
        risk_ratio_actual=float(y.mean()),
        config=config,
    )

    logger.info(
        f"模拟数据生成完成: {n}条样本, "
        f"风险主体 {result.risk_count}个 ({result.risk_ratio_actual:.2%}), "
        f"正常主体 {result.normal_count}个, "
        f"特征数 {len(feature_names)}"
    )
    return result


def generate_custom_data(
    n_samples: int = 5000,
    risk_ratio: float = 0.15,
    seed: int = 42,
    feature_config: dict | None = None,
) -> SimulationResult:
    """
    自定义参数的数据生成便捷接口。

    参数:
        n_samples: 样本数量
        risk_ratio: 风险样本比例
        seed: 随机种子
        feature_config: 自定义特征分布参数，可覆盖默认值

    返回:
        SimulationResult
    """
    cfg = SimulatorConfig(
        n_samples=n_samples,
        risk_ratio=risk_ratio,
        seed=seed,
    )
    if feature_config:
        for key, value in feature_config.items():
            if hasattr(cfg, key):
                setattr(cfg, key, value)

    return generate_entity_data(config=cfg)


def save_to_csv(result: SimulationResult, filepath: str) -> None:
    """
    将模拟数据保存为 CSV 文件

    参数:
        result: 模拟结果
        filepath: 输出文件路径
    """
    result.data.to_csv(filepath, index=False, encoding="utf-8-sig")
    logger.info(f"数据已保存至: {filepath}")
