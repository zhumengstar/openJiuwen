"""
模型评估模块 (Model Evaluation)
金融风控核心评估指标：AUC、KS、PSI、混淆矩阵、Precision/Recall/F1
"""

import logging
import math
from dataclasses import dataclass

import numpy as np
from sklearn.metrics import roc_auc_score, roc_curve

logger = logging.getLogger(__name__)


@dataclass
class EvaluationResult:
    """模型评估完整结果"""

    # 核心风控指标
    auc: float = 0.0  # ROC AUC
    ks: float = 0.0  # KS 统计量
    ks_threshold: float = 0.5  # KS 最大值对应的阈值

    # 分类指标
    precision: float = 0.0
    recall: float = 0.0
    f1: float = 0.0
    accuracy: float = 0.0

    # 混淆矩阵
    confusion_matrix: dict = None  # {"tn": ..., "fp": ..., "fn": ..., "tp": ...}
    tn: int = 0
    fp: int = 0
    fn: int = 0
    tp: int = 0

    # ROC 曲线数据
    fpr: list = None
    tpr: list = None
    thresholds_roc: list = None

    # KS 曲线数据
    ks_curve_data: dict = None  # {"thresholds": [...], "tpr": [...], "fpr": [...], "diff": [...]}

    # PSI
    psi: float = 0.0
    psi_interpretation: str = ""

    # Gini
    gini: float = 0.0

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
    计算 KS (Kolmogorov-Smirnov) 统计量 —— 风控建模中最重要的区分度指标。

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

    logger.info(f"KS={ks_value:.4f}, 最优阈值={ks_threshold:.4f}")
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
    计算分类评估指标：混淆矩阵、Precision、Recall、F1、Accuracy

    参数:
        y_true: 真实标签
        y_pred: 预测类别 (0/1)
        y_prob: 预测概率（可选，用于计算 AUC）

    返回:
        dict: 各指标
    """
    from sklearn.metrics import (
        accuracy_score,
        confusion_matrix,
        f1_score,
        precision_score,
        recall_score,
    )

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


@dataclass
class RocCurveResult:
    """ROC 曲线计算结果"""

    auc: float
    fpr: list
    tpr: list
    thresholds: list


def calculate_auc_roc(
    y_true: np.ndarray,
    y_prob: np.ndarray,
) -> RocCurveResult:
    """
    计算 AUC 和 ROC 曲线数据

    参数:
        y_true: 真实标签
        y_prob: 预测概率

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
    except Exception:
        fpr, tpr, thresholds = np.array([0, 1]), np.array([0, 1]), np.array([0, 1])

    logger.info(f"AUC={auc_val:.4f}")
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
        actual_probs: 实际分布的概概率（验证/测试集预测概率）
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

    logger.info(f"PSI={psi:.4f} ({interpretation})")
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
    运行完整的模型评估流水线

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

    logger.info(f"模型评估完成: AUC={auc:.4f}, KS={ks:.4f}, F1={cls_metrics['f1']:.4f}, PSI={psi:.4f}")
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
