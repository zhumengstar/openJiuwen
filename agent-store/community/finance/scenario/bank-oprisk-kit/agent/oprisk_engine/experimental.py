"""
实验扩展模块 (Experimental Extensions)
=====================================

提供操作风险计量的**实验性扩展**方法，用于学习与研究，**不属于监管资本计量**：

  - 损失事件严重度概率评分（Logistic 回归，numpy 梯度下降实现）
  - 异常损失事件检测（z-score / IQR 两种方法）

⚠️ 重要声明（必须理解）：
  - 本模块的 Logistic 回归 / 评分模型**不能替代监管资本计量**；
  - 本模块输出仅供学习、研究、演示，不可直接用于银行生产合规；
  - 全部输入为模拟合成数据，不含真实金融机构敏感数据。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class LogisticResult:
    """Logistic 回归结果（实验扩展）"""

    feature_names: list[str]
    """特征名（one-hot 后的列名）"""
    weights: np.ndarray
    """回归权重"""
    bias: float
    """截距"""
    history: list[float]
    """交叉熵损失迭代历史"""
    predictions: np.ndarray
    """训练集预测（0/1）"""
    accuracy: float
    """训练集准确率"""

    def summary(self) -> dict:
        """返回 Logistic 回归摘要。"""
        return {
            "n_features": len(self.feature_names),
            "accuracy": round(self.accuracy, 4),
            "bias": round(float(self.bias), 6),
        }


@dataclass
class AnomalyResult:
    """异常检测结果（实验扩展）"""

    method: str
    """检测方法（iqr / zscore）"""
    lower: float
    """下界"""
    upper: float
    """上界"""
    indices: list[int]
    """异常样本索引"""
    mask: np.ndarray
    """异常布尔掩码"""

    @property
    def n_anomalies(self) -> int:
        """异常样本数量。"""
        return int(len(self.indices))

    def summary(self) -> dict:
        """返回异常检测摘要。"""
        return {
            "method": self.method,
            "lower": round(self.lower, 4),
            "upper": round(self.upper, 4),
            "n_anomalies": self.n_anomalies,
        }


def sigmoid(z: np.ndarray) -> np.ndarray:
    """Logistic（sigmoid）激活函数，数值稳定实现。"""
    z = np.asarray(z, dtype=float)
    return np.where(z >= 0, 1.0 / (1.0 + np.exp(-z)), np.exp(z) / (1.0 + np.exp(z)))


def logistic_regression(
    features: np.ndarray,
    labels: np.ndarray,
    learning_rate: float = 0.1,
    n_iterations: int = 2000,
) -> LogisticResult:
    """训练二元 Logistic 回归模型（numpy 梯度下降实现）。

    参数:
        features: 特征矩阵 (n_samples, n_features)，建议先标准化。
        labels: 标签 (n_samples,)，取值 0/1。
        learning_rate: 学习率。
        n_iterations: 迭代次数。

    返回:
        LogisticResult: 权重 / 截距 / 损失历史 / 预测 / 准确率。

    ⚠️ 仅供学习演示，不构成任何计量或预测依据。
    """
    features_matrix = np.asarray(features, dtype=float)
    y = np.asarray(labels, dtype=float)
    n_samples, n_features = features_matrix.shape

    weights = np.zeros(n_features)
    bias = 0.0
    history: list[float] = []
    for _ in range(n_iterations):
        logits = features_matrix @ weights + bias
        prob = sigmoid(logits)
        grad_w = features_matrix.T @ (prob - y) / n_samples
        grad_b = float(np.mean(prob - y))
        weights -= learning_rate * grad_w
        bias -= learning_rate * grad_b
        # 记录交叉熵损失（加极小值避免 log(0)）
        loss = -np.mean(y * np.log(prob + 1e-9) + (1.0 - y) * np.log(1.0 - prob + 1e-9))
        history.append(float(loss))

    prob = sigmoid(features_matrix @ weights + bias)
    predictions = (prob >= 0.5).astype(int)
    accuracy = float(np.mean(predictions == y))

    logger.info("Logistic 回归完成：特征 %d 维，准确率 %.4f", n_features, accuracy)
    return LogisticResult(
        feature_names=[f"x{i}" for i in range(n_features)],
        weights=weights,
        bias=float(bias),
        history=history,
        predictions=predictions,
        accuracy=accuracy,
    )


def score_severity_probability(
    loss_events: pd.DataFrame,
    threshold: float | None = None,
    learning_rate: float = 0.1,
    n_iterations: int = 2000,
) -> dict:
    """估计损失事件成为「重大损失」的概率（实验扩展，非监管）。

    以 biz_line / event_type 的 one-hot 编码为特征，目标为「损失金额是否超过阈值」，
    通过 Logistic 回归学习各条线/事件类型与严重度的关联强度。

    参数:
        loss_events: 损失事件明细（含 biz_line / event_type / loss_amount）。
        threshold: 重大损失判定阈值，缺省取 75% 分位数。
        learning_rate / n_iterations: 训练参数。

    返回:
        dict: 含阈值、特征名、权重、准确率与各特征权重排序。

    ⚠️ 本评分模型不能替代监管资本计量，仅供学习研究。
    """
    df = loss_events.copy()
    threshold = threshold if threshold is not None else float(df["loss_amount"].quantile(0.75))

    encoded = pd.get_dummies(df[["biz_line", "event_type"]]).astype(float)
    feature_names = list(encoded.columns)
    features_matrix = encoded.to_numpy()
    y = (df["loss_amount"] > threshold).astype(int).to_numpy()

    model = logistic_regression(features_matrix, y, learning_rate, n_iterations)
    model.feature_names = feature_names

    # 权重排序（绝对值降序），便于观察哪类条线/事件类型与高严重度正相关
    ranked = sorted(
        zip(feature_names, model.weights.tolist()),
        key=lambda item: abs(item[1]),
        reverse=True,
    )
    return {
        "threshold": threshold,
        "n_features": len(feature_names),
        "feature_names": feature_names,
        "weights": [round(float(w), 6) for w in model.weights],
        "bias": round(float(model.bias), 6),
        "accuracy": round(model.accuracy, 6),
        "top_features": [{"name": n, "weight": round(w, 6)} for n, w in ranked[:10]],
    }


def detect_anomalies(
    values: np.ndarray,
    method: str = "iqr",
    threshold: float = 1.5,
) -> AnomalyResult:
    """检测异常损失事件（实验扩展，非监管）。

    参数:
        values: 一维数值数组（如损失金额）。
        method: 检测方法，"iqr"（四分位距，默认）或 "zscore"（z 分数）。
        threshold: IQR 倍数（默认 1.5）或 z-score 阈值（默认 3.0）。

    返回:
        AnomalyResult: 上下界、异常索引与掩码。

    ⚠️ 仅供学习研究，不构成任何计量或预测依据。
    """
    arr = np.asarray(values, dtype=float)
    if method == "zscore":
        mean = float(np.mean(arr))
        std = float(np.std(arr))
        cut = threshold if threshold else 3.0
        lower = mean - cut * std
        upper = mean + cut * std
        mask = np.abs((arr - mean) / (std + 1e-12)) > cut
        method_label = "zscore"
    else:  # iqr（默认）
        q1 = float(np.quantile(arr, 0.25))
        q3 = float(np.quantile(arr, 0.75))
        iqr = q3 - q1
        k = threshold if threshold else 1.5
        lower = q1 - k * iqr
        upper = q3 + k * iqr
        mask = (arr < lower) | (arr > upper)
        method_label = "iqr"

    indices = [int(i) for i in np.nonzero(mask)[0]]
    logger.info("异常检测完成：方法 %s，异常 %d 条", method_label, len(indices))
    return AnomalyResult(
        method=method_label,
        lower=lower,
        upper=upper,
        indices=indices,
        mask=mask,
    )
