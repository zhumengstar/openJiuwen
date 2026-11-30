"""
风险评分与阈值优化模块 (Risk Scoring & Threshold Optimization)
将违约概率转换为标准风险评分，并通过最优 KS 或代价函数寻找分类阈值。
划分风险等级：极低风险 / 低风险 / 中风险 / 高风险 / 极高风险
"""

import logging
from dataclasses import dataclass, field

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class ScoreResult:
    """风险评分结果"""

    entity_ids: list = field(default_factory=list)  # 主体 ID
    default_probs: np.ndarray = None  # 违约概率
    risk_scores: np.ndarray = None  # 风险评分（标准评分卡）
    risk_levels: list = field(default_factory=list)  # 风险等级标签
    risk_level_labels: list = field(default_factory=list)  # 风险等级中文标签

    # 评分卡参数
    base_score: float = 600.0
    base_odds: float = 50.0
    pdo: float = 50.0

    # 阈值
    optimal_threshold: float = 0.5
    threshold_method: str = "optimal_ks"

    # 统计
    score_min: float = 0.0
    score_max: float = 0.0
    score_mean: float = 0.0
    score_std: float = 0.0

    def __post_init__(self):
        if self.default_probs is not None:
            self.score_min = float(np.min(self.risk_scores)) if self.risk_scores is not None else 0.0
            self.score_max = float(np.max(self.risk_scores)) if self.risk_scores is not None else 0.0
            self.score_mean = float(np.mean(self.risk_scores)) if self.risk_scores is not None else 0.0
            self.score_std = float(np.std(self.risk_scores)) if self.risk_scores is not None else 0.0

    def to_dict(self) -> dict:
        return {
            "base_score": self.base_score,
            "base_odds": self.base_odds,
            "pdo": self.pdo,
            "optimal_threshold": round(self.optimal_threshold, 4),
            "threshold_method": self.threshold_method,
            "score_range": [round(self.score_min, 1), round(self.score_max, 1)],
            "score_mean": round(self.score_mean, 1),
            "score_std": round(self.score_std, 1),
            "risk_level_summary": self._level_summary(),
        }

    def _level_summary(self) -> dict:
        """各风险等级样本统计"""
        if not self.risk_levels:
            return {}
        levels = set(self.risk_levels)
        summary = {}
        for lvl in sorted(levels):
            count = sum(1 for rl in self.risk_levels if rl == lvl)
            summary[f"L{lvl}"] = {"count": count, "ratio": round(count / len(self.risk_levels), 3)}
        return summary

    def get_classification(self, threshold: float | None = None) -> np.ndarray:
        """基于阈值的二分类标签"""
        if threshold is None:
            threshold = self.optimal_threshold
        return (self.default_probs >= threshold).astype(int)


# ==================== 阈值优化 ====================


def find_optimal_threshold(
    y_true: np.ndarray,
    y_prob: np.ndarray,
    method: str = "optimal_ks",
    false_positive_cost: float = 1.0,
    false_negative_cost: float = 5.0,
) -> tuple[float, dict]:
    """
    寻找最优分类阈值

    三种方法:
        1. optimal_ks: 最大化 KS 差异
        2. cost_sensitive: 最小化总代价 (fp_cost × FP + fn_cost × FN)
        3. f1_max: 最大化 F1 分数

    参数:
        y_true: 真实标签
        y_prob: 预测概率
        method: 优化方法
        false_positive_cost: 假阳性（误拒）代价
        false_negative_cost: 假阴性（漏过）代价

    返回:
        (optimal_threshold, method_details)
    """
    n = len(y_true)
    if n == 0:
        return 0.5, {}

    # 候选阈值
    thresholds = np.unique(np.sort(y_prob))
    if len(thresholds) > 200:
        # 采样以减少计算量
        idx = np.linspace(0, len(thresholds) - 1, 200, dtype=int)
        thresholds = thresholds[idx]

    best_threshold = 0.5
    best_score = -np.inf
    details = {"method": method, "evaluated": []}

    for thresh in thresholds:
        y_pred = (y_prob >= thresh).astype(int)
        tp = int(((y_pred == 1) & (y_true == 1)).sum())
        fp = int(((y_pred == 1) & (y_true == 0)).sum())
        tn = int(((y_pred == 0) & (y_true == 0)).sum())
        fn = int(((y_pred == 0) & (y_true == 1)).sum())

        if method == "optimal_ks":
            n_bad = max(tp + fn, 1)
            n_good = max(fp + tn, 1)
            tpr = tp / n_bad
            fpr = fp / n_good
            score = abs(tpr - fpr)
        elif method == "cost_sensitive":
            total_cost = false_positive_cost * fp + false_negative_cost * fn
            score = -total_cost  # 越大越好
        elif method == "f1_max":
            precision = tp / max(tp + fp, 1)
            recall = tp / max(tp + fn, 1)
            score = 2 * precision * recall / max(precision + recall, 1e-8)
        else:
            raise ValueError(f"不支持的阈值优化方法: {method}")

        if score > best_score:
            best_score = score
            best_threshold = thresh

    details["best_score"] = round(best_score, 4)
    logger.info(f"阈值优化 [{method}]: 最优阈值={best_threshold:.4f}, 得分={best_score:.4f}")
    return best_threshold, details


# ==================== 标准评分卡转换 ====================


def probability_to_score(
    probs: np.ndarray,
    base_score: float = 600,
    base_odds: float = 50,
    pdo: float = 50,
    score_range: tuple = (300, 900),
) -> np.ndarray:
    """
    将违约概率转换为标准风险评分（评分卡刻度）—— 金融行业信用评分的标准做法。

    【评分卡核心公式推导】

    信用评分与好坏比（odds）之间存在对数线性关系：
        Score = BaseScore + Factor × ln(odds / BaseOdds)

    其中：
        odds   = (1 - p) / p = 正常主体数 / 违约主体数（好坏比）
        Factor = PDO / ln(2)  —— 评分刻度因子

    【参数含义】
        BaseScore = 600  : 当 odds = BaseOdds（50:1）时的基准分数
        BaseOdds  = 50   : 基准好坏比，即 50 个正常主体对应 1 个违约主体
        PDO       = 50   : Points to Double Odds —— odds 每翻一倍，评分增加 50 分

    【数值示例】
        odds = 50 (p ≈ 1.96%)  → Score = 600  （基准分）
        odds = 100 (p ≈ 0.99%) → Score = 650  （风险减半，+50分）
        odds = 25 (p ≈ 3.85%)  → Score = 550  （风险加倍，-50分）

    【关键设计选择】
        - 评分越高 = 违约概率越低 = 主体越安全（符合直觉）
        - PDO 控制评分的区分度：PDO 越大，评分跨度越大
        - 最终截断到 [score_min, score_max] 避免极端值
    """
    # 评分刻度因子：odds 翻一倍时分数变化量
    factor = pdo / np.log(2)

    # 防止 p=0 或 p=1 导致 odds 无穷大 / 零
    eps = 1e-10
    safe_probs = np.clip(probs, eps, 1 - eps)

    # 计算好坏比 (Good:Bad odds) 并转换为评分
    # 公式：Score = base_score + factor × ln(odds / base_odds)
    odds = (1 - safe_probs) / safe_probs
    scores = base_score + factor * np.log(odds / base_odds)

    # 截断到指定范围
    score_min, score_max = score_range
    scores = np.clip(scores, score_min, score_max)

    logger.info(
        f"评分转换完成: base={base_score}, odds={base_odds}, PDO={pdo}, 范围=[{scores.min():.0f}, {scores.max():.0f}]"
    )
    return scores


def score_to_risk_level(
    scores: np.ndarray,
    level_bins: dict | None = None,
) -> tuple[list, list]:
    """
    将评分映射为风险等级

    风险等级:
        1: 极低风险 (score ≥ 750)
        2: 低风险 (650 ≤ score < 750)
        3: 中风险 (550 ≤ score < 650)
        4: 高风险 (450 ≤ score < 550)
        5: 极高风险 (score < 450)

    参数:
        scores: 风险评分数组
        level_bins: 自定义分级 {level: (lower, upper)}

    返回:
        (risk_levels: [int], risk_labels: [str])
    """
    if level_bins is None:
        level_bins = {
            1: (750, 900, "极低风险"),
            2: (650, 749, "低风险"),
            3: (550, 649, "中风险"),
            4: (450, 549, "高风险"),
            5: (300, 449, "极高风险"),
        }

    n = len(scores)
    levels = np.zeros(n, dtype=int)
    labels = [""] * n

    # 按顺序检查阈值（从最安全到最危险）
    for level, (lo, hi, label) in sorted(level_bins.items()):
        mask = (scores >= lo) & (scores <= hi)
        levels[mask] = level
        labels = [label if m else lbl for m, lbl in zip(mask, labels)]

    # 未匹配的默认为中风险
    unclassified = levels == 0
    levels[unclassified] = 3
    labels = ["中风险" if level == "" else level for level in labels]

    logger.info(f"风险等级划分完成: {len(level_bins)}个等级")
    return levels.tolist(), labels


# ==================== 完整评分流水线 ====================


def run_full_scoring(
    entity_ids: list,
    y_prob: np.ndarray,
    y_true: np.ndarray | None = None,
    base_score: float = 600,
    threshold_method: str = "optimal_ks",
) -> ScoreResult:
    """
    运行完整的风险评分流水线

    流程:
        1. 违约概率 → 标准评分
        2. 评分 → 风险等级
        3. 寻找最优分类阈值

    参数:
        entity_ids: 主体 ID 列表
        y_prob: 违约概率
        y_true: 真实标签（用于阈值优化，可选）
        base_score: 基准分（默认600）
        threshold_method: 阈值优化方法: optimal_ks / cost_sensitive / f1_max

    返回:
        ScoreResult
    """
    base_odds = 50  # 基准 odds
    pdo = 50  # Points to Double Odds

    # Step 1: 概率 → 评分
    scores = probability_to_score(y_prob, base_score, base_odds, pdo)

    # Step 2: 评分 → 风险等级
    levels, labels = score_to_risk_level(scores)

    # Step 3: 阈值优化
    if y_true is not None and len(y_true) > 0:
        optimal_thresh, threshold_details = find_optimal_threshold(
            y_true,
            y_prob,
            method=threshold_method,
        )
    else:
        optimal_thresh = 0.5
        threshold_details = {"method": "default"}

    result = ScoreResult(
        entity_ids=list(entity_ids),
        default_probs=y_prob,
        risk_scores=scores,
        risk_levels=levels,
        risk_level_labels=labels,
        base_score=base_score,
        base_odds=base_odds,
        pdo=pdo,
        optimal_threshold=optimal_thresh,
        threshold_method=threshold_method,
    )

    # 打印风险等级分布
    for level in sorted(set(levels)):
        count = sum(1 for lvl in levels if lvl == level)
        logger.info(f"  风险等级 {level}: {count} 个主体 ({count / len(levels):.1%})")

    return result


def generate_risk_report(
    score_result: ScoreResult,
    feature_names: list,
    model_coefficients: dict,
    output_filepath: str | None = None,
) -> pd.DataFrame:
    """
    生成每个主体的风险报告 DataFrame

    包含:
        - 主体 ID
        - 违约概率
        - 风险评分
        - 风险等级
        - 特征贡献度（log-odds 贡献 = 特征值 × 系数）

    参数:
        score_result: 评分结果
        feature_names: 特征列表
        model_coefficients: {feature: coefficient}
        output_filepath: 输出 CSV 路径（可选）

    返回:
        DataFrame: 风险报告
    """
    report = pd.DataFrame(
        {
            "entity_id": score_result.entity_ids,
            "default_probability": score_result.default_probs,
            "risk_score": score_result.risk_scores,
            "risk_level": score_result.risk_levels,
            "risk_label": score_result.risk_level_labels,
        }
    )

    # 添加 odds 列
    eps = 1e-10
    safe_p = report["default_probability"].clip(eps, 1 - eps)
    report["odds"] = (1 - safe_p) / safe_p

    # 排序：高风险在前
    report = report.sort_values("default_probability", ascending=False).reset_index(drop=True)

    if output_filepath:
        report.to_csv(output_filepath, index=False, encoding="utf-8-sig")
        logger.info(f"风险报告已导出: {output_filepath}")

    return report
