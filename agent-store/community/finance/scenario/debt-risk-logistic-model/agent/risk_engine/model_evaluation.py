"""
模型评估模块 (Model Evaluation)
债务风险模型核心评估指标：AUC、KS、PSI、混淆矩阵、Precision/Recall/F1
"""

import logging
import math
from dataclasses import dataclass

import numpy as np
from sklearn.metrics import (
    accuracy_score,
    confusion_matrix,
    f1_score,
    precision_score,
    recall_score,
    roc_auc_score,
    roc_curve,
)

logger = logging.getLogger(__name__)


@dataclass
class RocCurveResult:
    """ROC 曲线计算结果 —— 用于绘制 ROC 曲线和计算 AUC"""

    auc: float
    """ROC 曲线下面积 (0.5~1.0)，衡量模型区分违约/正常债务的综合能力"""
    fpr: list
    """假阳性率序列: FPR = FP/(FP+TN)，x 轴。越低越好"""
    tpr: list
    """真阳性率序列: TPR = TP/(TP+FN)，y 轴。越高越好"""
    thresholds: list
    """与 fpr/tpr 对应的分类阈值序列"""


@dataclass
class EvaluationResult:
    """债务风险模型评估完整结果 —— 涵盖区分度、稳定性、准确度的全面诊断"""

    # ── 核心风控指标（区分度）──
    auc: float = 0.0
    """ROC 曲线下面积: 综合衡量模型区分违约/正常债务的能力。>0.7 可用，>0.8 良好。"""
    ks: float = 0.0
    """KS 统计量: 好/坏样本累积分布曲线的最大垂直距离。
    风控最直观的区分度指标。>0.3 及格，>0.4 良好，>0.5 优秀。"""
    ks_threshold: float = 0.5
    """KS 最大值对应的分类概率阈值。业务中常用的最优切分点。"""

    # ── 分类指标（在特定阈值下的表现）──
    precision: float = 0.0
    """精确率: 预测为违约的样本中真正违约的比例。Precision = TP/(TP+FP)。
    高精确率 = 误杀率低，适合对误拒敏感的授信场景。"""
    recall: float = 0.0
    """召回率: 真正违约的样本中被正确识别出来的比例。Recall = TP/(TP+FN)。
    高召回率 = 漏过率低，适合对漏过敏感的催收/风控预警场景。"""
    f1: float = 0.0
    """F1 分数: Precision 和 Recall 的调和平均数。
    F1 = 2×P×R/(P+R)，综合平衡误拒和漏过。样本不均衡时比准确率更可靠。"""
    accuracy: float = 0.0
    """准确率: 正确预测的样本比例 = (TP+TN)/Total。
    注意: 违约率 15% 时，全猜"正常"也有 85% 准确率，因此需谨慎解读。"""

    # ── 混淆矩阵 ──
    confusion_matrix: dict = None
    """混淆矩阵字典: {"tn": TN, "fp": FP, "fn": FN, "tp": TP}"""
    tn: int = 0
    """True Negative: 正常样本被正确预测为正常的数量"""
    fp: int = 0
    """False Positive: 正常样本被错误预测为违约的数量（误拒/误报）"""
    fn: int = 0
    """False Negative: 违约样本被错误预测为正常的数量（漏过/漏报——代价最大）"""
    tp: int = 0
    """True Positive: 违约样本被正确预测为违约的数量"""

    # ── ROC 曲线数据 ──
    fpr: list = None
    """假阳性率序列 (x 轴)"""
    tpr: list = None
    """真阳性率序列 (y 轴)"""
    thresholds_roc: list = None
    """ROC 阈值序列"""

    # ── KS 曲线数据 ──
    ks_curve_data: dict = None
    """KS 曲线完整数据: {"thresholds": [...], "tpr": [...], "fpr": [...], "diff": [...]}。
    用于绘制 KS 曲线图（两条累积分布 + 差异线）"""

    # ── 稳定性指标 ──
    psi: float = 0.0
    """群体稳定性指数 (Population Stability Index): 衡量测试集 vs 训练集的分数分布偏移。
    PSI < 0.1 稳定；0.1-0.25 需关注；>0.25 严重偏移需重建模型。"""
    psi_interpretation: str = ""
    """PSI 值的业务解读文本，如"稳定 — 群体分布无显著变化"."""

    # ── Gini ──
    gini: float = 0.0
    """Gini 系数 = 2×AUC - 1。风控行业备用指标。>0.4 良好。"""

    def __post_init__(self):
        if self.confusion_matrix is None:
            self.confusion_matrix = {}
        if self.fpr is None:
            self.fpr = []
        if self.tpr is None:
            self.tpr = []
        if self.thresholds_roc is None:
            self.thresholds_roc = []
        if self.ks_curve_data is None:
            self.ks_curve_data = {}

    def to_dict(self) -> dict:
        return {
            "auc": round(self.auc, 4),
            "ks": round(self.ks, 4),
            "ks_threshold": round(self.ks_threshold, 4),
            "gini": round(self.gini, 4),
            "precision": round(self.precision, 4),
            "recall": round(self.recall, 4),
            "f1": round(self.f1, 4),
            "accuracy": round(self.accuracy, 4),
            "confusion_matrix": {
                "tn": self.tn,
                "fp": self.fp,
                "fn": self.fn,
                "tp": self.tp,
            },
            "psi": round(self.psi, 4),
            "psi_interpretation": self.psi_interpretation,
        }


# ==================== KS & Gini ====================


def calculate_ks(
    y_true: np.ndarray,
    y_prob: np.ndarray,
) -> tuple[float, float, dict]:
    """
    计算 KS (Kolmogorov-Smirnov) 统计量 —— 债务风控模型中最重要的区分度指标。

    【算法原理】
    1. 将样本按预测违约概率从高到低排序
    2. 分别计算 Bad（y=1）和 Good（y=0）的累积分布曲线
       - TPR（真阳性率）= 累计坏样本占比，即"坏样本的捕获率"
       - FPR（假阳性率）= 累计好样本占比，即"好样本的误判率"
    3. KS = max |TPR - FPR|，即两条曲线之间的最大垂直距离
    4. KS 最大值对应的概率即为最优分类阈值

    【业务解读】
    KS 值越大，说明模型对"坏样本"和"好样本"的区分能力越强。
    例如 KS = 0.40 表示模型能给 40% 的坏样本打出高于所有好样本的风险评分。

    【行业标准】
    KS > 0.5 : 优秀，区分能力极强
    KS > 0.4 : 良好，银行信用评分卡常用基准线
    KS > 0.3 : 一般，模型有一定区分度
    KS > 0.2 : 较弱，建议优化特征
    KS < 0.2 : 差，接近随机猜测
    """
    # 按概率降序排列（高风险样本在前）
    sorted_idx = np.argsort(y_prob)[::-1]
    y_sorted = y_true[sorted_idx]
    prob_sorted = y_prob[sorted_idx]

    n_total = len(y_true)
    n_bad = int(y_true.sum())  # 真实违约样本数
    n_good = n_total - n_bad  # 真实正常样本数

    if n_bad == 0 or n_good == 0:
        logger.warning("单类别数据，KS 无法计算")
        return 0.0, 0.5, {"thresholds": [], "tpr": [], "fpr": [], "diff": []}

    # 累积分布：随着阈值降低（遍历更多样本），累计捕获的坏/好样本比例
    cum_bad = np.cumsum(y_sorted) / n_bad  # TPR 曲线
    cum_good = np.cumsum(1 - y_sorted) / n_good  # FPR 曲线

    # KS = 两条累积曲线之差的最大值
    diff = np.abs(cum_bad - cum_good)
    ks_idx = np.argmax(diff)
    ks_value = diff[ks_idx]
    ks_threshold = prob_sorted[ks_idx]  # KS 最大处对应的分类阈值

    ks_curve = {
        "thresholds": prob_sorted.tolist(),
        "tpr": cum_bad.tolist(),
        "fpr": cum_good.tolist(),
        "diff": diff.tolist(),
    }

    logger.info("KS=%.4f, 最优阈值=%.4f", ks_value, ks_threshold)
    return ks_value, ks_threshold, ks_curve


def calculate_gini(auc: float) -> float:
    """Gini = 2 × AUC - 1"""
    return 2.0 * auc - 1.0


# ==================== 分类评估 ====================


def evaluate_classification(
    y_true: np.ndarray,
    y_pred: np.ndarray,
    y_prob: np.ndarray | None = None,
) -> dict:
    """
    计算分类评估指标：混淆矩阵、Precision、Recall、F1、Accuracy。

    【指标详解与金融风控业务解读】

    Precision (精确率/查准率):
      预测为"违约"的样本中，有多少是真正违约的。
      Precision = TP / (TP + FP)。
      业务含义: 模型的"误报率"有多低。高 Precision → 少错杀好人。
      适用场景: 贷款审批（误拒意味着损失客户和收益）。

    Recall (召回率/查全率):
      真正违约的样本中，有多少被模型正确识别。
      Recall = TP / (TP + FN)。
      业务含义: 模型的"漏过率"有多低。高 Recall → 少放过坏人。
      适用场景: 贷后催收/监控（漏过意味着损失本金）。

    F1 分数:
      Precision 和 Recall 的调和平均数。
      F1 = 2 × Precision × Recall / (Precision + Recall)。
      综合平衡错杀与漏过，样本不均衡时比 Accuracy 更可靠。

    Accuracy (准确率):
      所有预测正确的样本 / 总样本。
      在违约率 15% 的场景下，即使全猜"正常"也有 85% 准确率。
      因此 Accuracy 在债务风控中参考价值有限，需要结合 Precision/Recall/F1 综合判断。

    参数:
        y_true: 真实标签 (0=正常, 1=违约)
        y_pred: 预测类别 (0/1)
        y_prob: 预测概率（可选，用于额外计算 AUC）

    返回:
        dict: 含各指标的字典
    """
    cm = confusion_matrix(y_true, y_pred)
    if cm.shape == (2, 2):
        tn, fp, fn, tp = cm.ravel()
    else:
        # 处理单类别预测
        tn = fp = fn = tp = 0
        if cm.shape == (1, 1):
            if y_true[0] == 0:
                tn = cm[0, 0]
            else:
                tp = cm[0, 0]

    result = {
        "confusion_matrix": {"tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)},
        "tn": int(tn),
        "fp": int(fp),
        "fn": int(fn),
        "tp": int(tp),
        "precision": round(precision_score(y_true, y_pred, zero_division=0), 4),
        "recall": round(recall_score(y_true, y_pred, zero_division=0), 4),
        "f1": round(f1_score(y_true, y_pred, zero_division=0), 4),
        "accuracy": round(accuracy_score(y_true, y_pred), 4),
    }

    if y_prob is not None:
        try:
            result["auc"] = round(roc_auc_score(y_true, y_prob), 4)
        except ValueError:
            result["auc"] = 0.0

    return result


# ==================== AUC & ROC ====================


def calculate_auc_roc(
    y_true: np.ndarray,
    y_prob: np.ndarray,
) -> RocCurveResult:
    """
    计算 AUC 和 ROC 曲线数据。

    【ROC 曲线说明】
    ROC 曲线以 FPR（假阳性率）为 x 轴、TPR（真阳性率）为 y 轴。
    曲线越靠近左上角 → 区分能力越强。
    对角线（y=x）→ 随机猜测水平（AUC=0.5）。

    【AUC 解读标准（金融风控行业惯例）】
        AUC = 1.0  : 完美区分（理论极限，实际不存在）
        AUC > 0.9  : 优秀 — 模型区分能力极强
        AUC > 0.8  : 良好 — 模型有较好的区分能力，信用评分卡常见水平
        AUC > 0.7  : 一般可用 — 模型有一定区分能力，建议优化
        AUC > 0.6  : 较弱 — 模型区分能力有限，特征工程不足
        AUC = 0.5  : 随机猜测 — 模型不起作用
        AUC < 0.5  : 模型反了 — 检查是否标签取反

    【AUC 的概率解释】
    AUC 等价于：随机取一个违约样本和一个正常样本，模型给违约样本打更高分的概率。
    例如 AUC=0.80 表示随机一对样本中有 80% 的概率模型能正确排序。

    参数:
        y_true: 真实标签 (0=正常, 1=违约)
        y_prob: 预测违约概率 [0, 1]

    返回:
        RocCurveResult(auc, fpr, tpr, thresholds)
    """
    try:
        auc_val = float(roc_auc_score(y_true, y_prob))
        if math.isnan(auc_val):
            auc_val = 0.0
    except (ValueError, TypeError):
        auc_val = 0.0

    try:
        fpr, tpr, thresholds = roc_curve(y_true, y_prob)
    except ValueError:
        fpr, tpr, thresholds = (
            np.array([0.0, 1.0]),
            np.array([0.0, 1.0]),
            np.array([0.0, 1.0]),
        )

    logger.info("AUC=%.4f", auc_val)
    return RocCurveResult(
        auc=auc_val,
        fpr=fpr.tolist(),
        tpr=tpr.tolist(),
        thresholds=thresholds.tolist(),
    )


# ==================== PSI ====================


def calculate_psi(
    expected_probs: np.ndarray,
    actual_probs: np.ndarray,
    bins: int = 10,
) -> tuple[float, str]:
    """
    计算群体稳定性指数 (Population Stability Index)

    PSI = Σ[(Actual% - Expected%) × ln(Actual% / Expected%)]
    PSI < 0.1: 稳定
    0.1 ≤ PSI < 0.25: 轻微变化
    PSI ≥ 0.25: 显著变化

    参数:
        expected_probs: 基准分布的概率（通常为训练集预测概率）
        actual_probs: 实际分布的概率（验证/测试集预测概率）
        bins: 分箱数

    返回:
        (psi_value, interpretation)
    """
    bin_edges = np.linspace(0.0, 1.0, bins + 1)
    psi = 0.0

    expected_hist, _ = np.histogram(expected_probs, bins=bin_edges)
    actual_hist, _ = np.histogram(actual_probs, bins=bin_edges)

    # 转换为比例
    expected_pct = expected_hist / max(expected_hist.sum(), 1)
    actual_pct = actual_hist / max(actual_hist.sum(), 1)

    # 拉普拉斯平滑
    expected_pct = np.where(expected_pct == 0, 0.001, expected_pct)
    actual_pct = np.where(actual_pct == 0, 0.001, actual_pct)

    for i in range(bins):
        psi += (actual_pct[i] - expected_pct[i]) * np.log(actual_pct[i] / expected_pct[i])

    psi = float(psi)

    if psi < 0.1:
        interpretation = "稳定 — 群体分布无显著变化"
    elif psi < 0.25:
        interpretation = "轻微变化 — 建议关注群体稳定性"
    else:
        interpretation = "显著变化 — 模型可能需重新校准或训练"

    logger.info("PSI=%.4f (%s)", psi, interpretation)
    return psi, interpretation


# ==================== 完整评估流水线 ====================


def run_full_evaluation(
    y_true: np.ndarray,
    y_prob: np.ndarray,
    y_pred: np.ndarray | None = None,
    threshold: float = 0.5,
    train_probs: np.ndarray | None = None,
) -> EvaluationResult:
    """
    运行完整的债务风险模型评估流水线

    参数:
        y_true: 测试集真实标签
        y_prob: 测试集预测概率
        y_pred: 预测类别（若 None 则按 threshold 推导）
        threshold: 分类阈值
        train_probs: 训练集预测概率（用于 PSI 计算）

    返回:
        EvaluationResult
    """
    if y_pred is None:
        y_pred = (y_prob >= threshold).astype(int)

    # AUC & ROC
    roc_result = calculate_auc_roc(y_true, y_prob)
    auc = roc_result.auc
    fpr = roc_result.fpr
    tpr = roc_result.tpr
    thresholds_roc = roc_result.thresholds

    # KS
    ks, ks_threshold, ks_curve = calculate_ks(y_true, y_prob)

    # Gini
    gini = calculate_gini(auc)

    # 分类指标
    cls_metrics = evaluate_classification(y_true, y_pred, y_prob)

    # PSI
    if train_probs is not None and len(train_probs) > 0:
        psi, psi_interp = calculate_psi(train_probs, y_prob)
    else:
        psi = 0.0
        psi_interp = "未计算（缺少训练集概率）"

    result = EvaluationResult(
        auc=auc,
        ks=ks,
        ks_threshold=ks_threshold,
        precision=cls_metrics["precision"],
        recall=cls_metrics["recall"],
        f1=cls_metrics["f1"],
        accuracy=cls_metrics["accuracy"],
        confusion_matrix=cls_metrics["confusion_matrix"],
        tn=cls_metrics["tn"],
        fp=cls_metrics["fp"],
        fn=cls_metrics["fn"],
        tp=cls_metrics["tp"],
        fpr=fpr,
        tpr=tpr,
        thresholds_roc=thresholds_roc,
        ks_curve_data=ks_curve,
        psi=psi,
        psi_interpretation=psi_interp,
        gini=gini,
    )

    logger.info(
        "模型评估完成: AUC=%.4f, KS=%.4f, F1=%.4f, PSI=%.4f",
        auc,
        ks,
        cls_metrics["f1"],
        psi,
    )
    return result


def interpret_auc(auc: float) -> str:
    """解读 AUC 值"""
    if auc >= 0.9:
        return "优秀 — 模型区分能力极强"
    elif auc >= 0.8:
        return "良好 — 模型有较好的区分能力"
    elif auc >= 0.7:
        return "一般 — 模型有一定区分能力，建议优化"
    elif auc >= 0.6:
        return "较弱 — 模型区分能力有限"
    else:
        return "差 — 模型几乎无区分能力，需重新构造特征"


def interpret_ks(ks: float) -> str:
    """解读 KS 值"""
    if ks >= 0.5:
        return "优秀 — 模型区分坏样本与好样本能力极强"
    elif ks >= 0.4:
        return "良好 — 模型有较好的坏样本识别能力"
    elif ks >= 0.3:
        return "一般 — 模型有一定区分度，建议优化"
    elif ks >= 0.2:
        return "较弱 — 区分能力不足，建议改进特征工程"
    else:
        return "差 — 随机猜测水平"
