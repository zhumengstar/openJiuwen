"""
组合评估模块 - 100分量化评分体系
从 Alpha、Beta、风险稳定性三个维度评估组合质量。
"""

import logging
from dataclasses import dataclass, field

logger = logging.getLogger(__name__)


# 评分权重（总分100）
SCORE_WEIGHTS = {
    "alpha": 50,  # Alpha超额收益
    "beta": 30,  # Beta风险适配
    "risk_stability": 20,  # 风险稳定性
}

# 评级区间
RATING_THRESHOLDS = [
    (80, 100, "优质组合", "收益稳健、风险可控，组合构建质量高"),
    (60, 79, "合格组合", "整体风险收益匹配，小幅优化即可进一步提升"),
    (0, 59, "需优化组合", "风险收益不匹配，建议参考调仓建议进行优化"),
]


@dataclass
class PortfolioScore:
    """组合评分结果"""

    total_score: float
    rating: str
    rating_description: str

    # 各维度分数
    alpha_score: float
    beta_score: float
    risk_stability_score: float

    # 明细
    details: dict = field(default_factory=dict)

    def to_dict(self) -> dict:
        return {
            "total_score": self.total_score,
            "rating": self.rating,
            "rating_description": self.rating_description,
            "alpha_score": self.alpha_score,
            "beta_score": self.beta_score,
            "risk_stability_score": self.risk_stability_score,
            "details": self.details,
        }


def evaluate_portfolio(
    alpha_annual: float,
    beta: float,
    idiosyncratic_ratio: float,
    r_squared: float | None = None,
    alpha_significant: bool = False,
) -> PortfolioScore:
    """
    对股票组合进行100分制量化评分

    参数:
        alpha_annual: 年化 Alpha
        beta: Beta 系数
        idiosyncratic_ratio: 非系统性风险占比
        r_squared: R² 拟合优度（可选，用于诊断）
        alpha_significant: Alpha 是否统计显著

    返回:
        PortfolioScore: 评分结果
    """
    details = {}

    # ---------- 维度1: Alpha 超额收益 (50分) ----------
    if alpha_annual > 0.005:  # α > 0.5% 年化
        alpha_score = 50.0
        alpha_level = "正向超额收益"
        details["alpha_level"] = "优秀"
    elif alpha_annual > 0:
        alpha_score = 40.0
        alpha_level = "微弱正向超额"
        details["alpha_level"] = "一般"
    elif alpha_annual > -0.005:  # α ≈ 0
        alpha_score = 20.0
        alpha_level = "无超额收益"
        details["alpha_level"] = "中性"
    else:  # α < 0
        alpha_score = 0.0
        alpha_level = "负向超额收益"
        details["alpha_level"] = "较差"

    # Alpha 显著性调整
    if alpha_significant and alpha_annual > 0:
        details["alpha_note"] = "Alpha统计显著，超额收益能力可信"
    elif alpha_annual > 0 and not alpha_significant:
        alpha_score = max(10, alpha_score - 10)
        details["alpha_note"] = "Alpha不显著，超额收益可能来自随机因素"

    details["alpha_level_detail"] = alpha_level

    # ---------- 维度2: Beta 风险适配 (30分) ----------
    if 0.8 <= beta <= 1.2:
        beta_score = 30.0
        beta_level = "市场敞口合理"
    elif 0.5 <= beta < 0.8:
        beta_score = 15.0
        beta_level = "偏防御，收益弹性不足"
    elif 1.2 < beta <= 1.5:
        beta_score = 15.0
        beta_level = "偏进攻，市场敞口偏高"
    elif 0.3 <= beta < 0.5:
        beta_score = 5.0
        beta_level = "过度防御"
    elif 1.5 < beta <= 2.0:
        beta_score = 5.0
        beta_level = "风险敞口过大"
    else:
        beta_score = 0.0
        beta_level = "极端风险敞口" if beta > 2.0 else "与市场关联极弱"

    details["beta_level"] = beta_level

    # ---------- 维度3: 风险稳定性 (20分) ----------
    if idiosyncratic_ratio < 0.30:
        risk_score = 20.0
        risk_level = "风险来源健康，以市场系统性风险为主"
    elif idiosyncratic_ratio < 0.50:
        risk_score = 10.0
        risk_level = "特质风险适中，存在一定集中度风险"
    else:
        risk_score = 0.0
        risk_level = "⚠ 特质风险过高，持仓过度集中，建议分散化"

    details["risk_level"] = risk_level

    # R² 诊断（不计入评分，仅诊断）
    if r_squared is not None:
        if r_squared < 0.3:
            details["r_squared_note"] = "R²较低，组合走势脱离市场基准，风格偏离严重"
        elif r_squared < 0.5:
            details["r_squared_note"] = "R²偏低，主动管理属性较强，需关注风格一致性"
        else:
            details["r_squared_note"] = "R²正常，组合收益可被市场较好解释"

    # ---------- 汇总 ----------
    total = alpha_score + beta_score + risk_score

    # 评级判定
    rating = "未知"
    rating_desc = ""
    for low, high, name, desc in RATING_THRESHOLDS:
        if low <= total <= high:
            rating = name
            rating_desc = desc
            break

    details["alpha_annual"] = round(alpha_annual, 4)
    details["beta"] = round(beta, 4)
    details["idiosyncratic_ratio"] = round(idiosyncratic_ratio, 4)
    details["r_squared"] = round(r_squared, 4) if r_squared is not None else None
    details["alpha_significant"] = bool(alpha_significant)

    logger.info(f"组合评分: {total}/100 ({rating}) - {rating_desc}")

    return PortfolioScore(
        total_score=total,
        rating=rating,
        rating_description=rating_desc,
        alpha_score=alpha_score,
        beta_score=beta_score,
        risk_stability_score=risk_score,
        details=details,
    )
