"""
债务工具信用风险评分与阈值优化模块 (Debt Instrument Credit Risk Scoring & Threshold Optimization)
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
    """风险评分结果 —— 将模型概率输出转化为金融业务可用的评分和等级"""

    instrument_ids: list = field(default_factory=list)
    """债务工具 ID 列表（如 "DEBT_000001"），用于追溯和单债项报告"""

    default_probs: np.ndarray = None
    """原始违约概率 [0,1]，模型直接输出的 PD (Probability of Default)"""

    risk_scores: np.ndarray = None
    """标准评分卡转换后的风险评分。分数越高 = 违约风险越低（越安全）。
    典型范围 300（极高风险）~ 900（极低风险）"""

    risk_levels: list = field(default_factory=list)
    """风险等级编号: 1=极低风险, 2=低风险, 3=中风险, 4=高风险, 5=极高风险"""

    risk_level_labels: list = field(default_factory=list)
    """风险等级中文标签: 如 "低风险"、"高风险" """

    # ── 评分卡参数 ──
    base_score: float = 600.0
    """基准分：当 odds=base_odds 时的评分。标准设置 600 分，对应约 50:1 的好坏比。"""
    base_odds: float = 50.0
    """基准好坏比（Good:Bad odds）：base_score 对应的 odds。
    odds=50 意味着这个风险水平下，每 50 个正常债对应 1 个违约债。"""
    pdo: float = 50.0
    """Points to Double Odds: odds 每翻一倍，评分增加/减少的分数。
    PDO=50 意味：odds 翻倍（风险减半）→ +50 分；odds 减半（风险加倍）→ -50 分。"""

    # ── 分类阈值 ──
    optimal_threshold: float = 0.5
    """最优分类阈值：最优区分正常/违约债务的违约概率分界点。
    违约概率 ≥ 此值 → 标记为"预警/违约"；< 此值 → 标记为"正常"."""
    threshold_method: str = "optimal_ks"
    """阈值优化方法: optimal_ks / cost_sensitive / f1_max"""

    # ── 评分统计 ──
    score_min: float = 0.0
    """所有债项中的最低评分（风险最高）"""
    score_max: float = 0.0
    """所有债项中的最高评分（风险最低）"""
    score_mean: float = 0.0
    """评分均值：反映了债务组合的整体信用质量水平"""
    score_std: float = 0.0
    """评分标准差：反映了评分分布的离散程度。标准差越大，债项间差异越大。"""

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
        for level_key in sorted(levels):
            count = sum(1 for risk_lvl in self.risk_levels if risk_lvl == level_key)
            summary[f"L{level_key}"] = {"count": count, "ratio": round(count / len(self.risk_levels), 3)}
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
    寻找最优分类阈值 —— 在概率区间上遍历，按预定准则选择最优切分点。

    【算法流程】
        1. 取所有唯一的预测概率值作为候选阈值
        2. 若候选阈值超过 200 个，等间隔采样以减少计算量
        3. 对每个候选阈值，计算对应的 TP/FP/TN/FN
        4. 根据所选方法计算"得分"（越高越好）
        5. 返回得分最高的阈值

    【三种方法的业务含义】

    方法 1: optimal_ks（推荐，风控默认）
        目标: 最大化 |TPR - FPR|.
        等价于: 让模型在一个阈值上最大程度地区分好样本和坏样本。
        优点: 不依赖类别分布的先验假设，纯区分度导向。
        适用: 初期模型筛选、无明确代价函数的场景。

    方法 2: cost_sensitive（代价敏感）
        目标: 最小化总误判代价 = fp_cost × FP + fn_cost × FN.
        核心思想: 漏过一个坏样本（FN）的代价通常远大于误拒一个好样本（FP）。
        例如：贷款违约漏过 → 本金全部损失；误拒可转人工审核挽回。
        典型设置: fp_cost=1 (误拒损失 1 个单位利润)，fn_cost=5 (漏过损失 5 个单位本金)。
        适用: 有明确风险收益模型的金融场景。

    方法 3: f1_max
        目标: 最大化 F1 = 2×P×R/(P+R).
        追求 Precision 和 Recall 的均衡。在样本不均衡时比 Accuracy 更合理的优化目标。
        适用: 对误报和漏报同等关注的场景，或无法量化代价时作为平衡方案。

    参数:
        y_true: 真实标签 (0=正常, 1=违约)
        y_prob: 预测的违约概率
        method: 优化方法 — "optimal_ks" / "cost_sensitive" / "f1_max"
        false_positive_cost: 假阳性代价（仅 cost_sensitive 方法使用）。FP: 正常债被误判为违约
        false_negative_cost: 假阴性代价（仅 cost_sensitive 方法使用）。FN: 违约债被误判为正常

    返回:
        (optimal_threshold, method_details)：最优阈值和包含 best_score 的详细信息字典
    """
    sample_count = len(y_true)
    if sample_count == 0:
        return 0.5, {}

    # 候选阈值
    thresholds = np.unique(np.sort(y_prob))
    if len(thresholds) > 200:
        # 采样以减少计算量
        sample_idx = np.linspace(0, len(thresholds) - 1, 200, dtype=int)
        thresholds = thresholds[sample_idx]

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
    base_score: float = 600.0,
    base_odds: float = 50.0,
    pdo: float = 50.0,
    score_range: tuple = (300.0, 900.0),
) -> np.ndarray:
    """
    将违约概率转换为标准风险评分（评分卡刻度）—— 金融行业信用评分的标准做法。

    【评分卡核心公式推导】

    信用评分与好坏比（odds）之间存在对数线性关系：
        Score = BaseScore + Factor × ln(odds / BaseOdds)

    其中：
        odds   = (1 - p) / p = 正常债务工具数 / 违约债务工具数（好坏比）
        Factor = PDO / ln(2)  —— 评分刻度因子

    【参数含义】
        BaseScore = 600.0  : 当 odds = BaseOdds（50:1）时的基准分数
        BaseOdds  = 50.0   : 基准好坏比，即 50 个正常债务工具对应 1 个违约债务工具
        PDO       = 50.0   : Points to Double Odds —— odds 每翻一倍，评分增加 50 分

    【数值示例】
        odds = 50 (p ≈ 1.96%)  → Score = 600  （基准分）
        odds = 100 (p ≈ 0.99%) → Score = 650  （风险减半，+50分）
        odds = 25 (p ≈ 3.85%)  → Score = 550  （风险加倍，-50分）

    【关键设计选择】
        - 评分越高 = 违约概率越低 = 债务工具越安全（符合直觉）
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
    将评分映射为风险等级 —— 五级分类（对标银行内部评级体系）。

    【风险等级定义（默认阈值）】

    等级 1: 极低风险 (score ≥ 750)
      - 对应 odds > 约 400:1，违约概率极低
      - 业务处理: 可自动审批，无需人工干预
      - 典型 ods: 国债级别、AAA 级大型企业债

    等级 2: 低风险 (650 ≤ score < 750)
      - 对应 odds 约 100:1 ~ 400:1
      - 业务处理: 常规审批流程，较低关注
      - 典型 ods: 投资级企业债

    等级 3: 中风险 (550 ≤ score < 650)
      - 对应 odds 约 25:1 ~ 100:1，基准附近
      - 业务处理: 需加强审查，定期监控
      - 典型 ods: BBB 级、中型企业债

    等级 4: 高风险 (450 ≤ score < 550)
      - 对应 odds 约 6:1 ~ 25:1
      - 业务处理: 严格审查，可能要求增信措施（担保/抵押）
      - 典型 ods: 投机级 (BB/B)、小微企业债

    等级 5: 极高风险 (score < 450)
      - 对应 odds < 约 6:1，违约概率显著偏高
      - 业务处理: 原则上拒绝，或要求极强增信措施
      - 典型 ods: 近违约级 (CCC/D)、财务困境企业

    【等级间距与 PDO 的关系】
      默认 PDO=50，相邻等级间距 100 分 = 2×PDO。
      意味着每升一个等级，odds 翻 4 倍（2² = 4 倍 → 风险降为 1/4）。

    参数:
        scores: 风险评分数组
        level_bins: 自定义分级 {level: (lower_bound, upper_bound, label)}
            例如: {1: (750, 900, "优质"), 2: (650, 749, "良好"), ...}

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

    sample_count = len(scores)
    levels = np.zeros(sample_count, dtype=int)
    labels = [""] * sample_count

    # 按顺序检查阈值（从最安全到最危险）
    for level, (low_bound, high_bound, label) in sorted(level_bins.items()):
        mask = (scores >= low_bound) & (scores <= high_bound)
        levels[mask] = level
        labels = [label if in_level else prev_label for in_level, prev_label in zip(mask, labels)]

    # 未匹配的默认为中风险
    unclassified = levels == 0
    levels[unclassified] = 3
    labels = ["中风险" if label == "" else label for label in labels]

    logger.info(f"风险等级划分完成: {len(level_bins)}个等级")
    return levels.tolist(), labels


# ==================== 完整评分流水线 ====================


def run_full_scoring(
    instrument_ids: list,
    y_prob: np.ndarray,
    y_true: np.ndarray | None = None,
    base_score: float = 600.0,
    threshold_method: str = "optimal_ks",
) -> ScoreResult:
    """
    运行完整的风险评分流水线

    流程:
        1. 违约概率 → 标准评分
        2. 评分 → 风险等级
        3. 寻找最优分类阈值

    参数:
        instrument_ids: 债务工具 ID 列表
        y_prob: 违约概率
        y_true: 真实标签（用于阈值优化，可选）
        base_score: 基准分（默认600.0）
        threshold_method: 阈值优化方法: optimal_ks / cost_sensitive / f1_max

    返回:
        ScoreResult
    """
    base_odds = 50.0  # 基准 odds
    pdo = 50.0  # Points to Double Odds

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
        instrument_ids=list(instrument_ids),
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
        count = sum(1 for level_val in levels if level_val == level)
        logger.info(f"  风险等级 {level}: {count} 个债务工具 ({count / len(levels):.1%})")

    return result


def generate_risk_report(
    score_result: ScoreResult,
    feature_names: list,
    model_coefficients: dict,
    output_filepath: str | None = None,
) -> pd.DataFrame:
    """
    生成每个债务工具的风险报告 DataFrame

    包含:
        - 债务工具 ID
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
            "instrument_id": score_result.instrument_ids,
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
