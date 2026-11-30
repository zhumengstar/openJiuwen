"""
Logistic 回归模型模块
提供 sklearn（工程预测）和 statsmodels（统计推断）两种实现。
支持 L1 正则化、Platt 概率校准、系数显著性检验。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class LogisticModelResult:
    """Logistic 回归拟合结果"""

    # 模型对象
    model: object  # sklearn 或 statsmodels 模型对象
    model_type: str = "sklearn"  # "sklearn" / "statsmodels"

    # 系数
    intercept: float = 0.0
    coefficients: dict = None  # {feature_name: coefficient}
    feature_names: list = None

    # 训练信息
    n_features: int = 0
    n_samples: int = 0
    penalty: str = "l1"  # 正则化类型
    c_value: float = 1.0  # 正则化强度倒数（内部存储名，对应sklearn的C参数）

    # 统计检验 (statsmodels)
    p_values: dict = None  # {feature: p_value}
    z_scores: dict = None  # {feature: z_statistic}
    standard_errors: dict = None  # {feature: std_err}
    significant_features: list = None  # p < 0.05 的特征列表

    # 训练性能
    train_score: float = 0.0  # 训练集准确率
    converged: bool = True
    n_iterations: int = 0

    def __post_init__(self):
        if self.coefficients is None:
            self.coefficients = {}
        if self.feature_names is None:
            self.feature_names = []
        if self.p_values is None:
            self.p_values = {}
        if self.z_scores is None:
            self.z_scores = {}
        if self.standard_errors is None:
            self.standard_errors = {}
        if self.significant_features is None:
            self.significant_features = []

    def to_dict(self) -> dict:
        return {
            "intercept": round(self.intercept, 6),
            "coefficients": {k: round(v, 6) for k, v in self.coefficients.items()},
            "n_features": self.n_features,
            "n_samples": self.n_samples,
            "penalty": self.penalty,
            "C": self.c_value,
            "train_score": round(self.train_score, 4),
            "converged": self.converged,
            "n_iterations": self.n_iterations,
            "model_type": self.model_type,
            "significant_features": self.significant_features,
            "p_values": {k: round(v, 6) for k, v in self.p_values.items()} if self.p_values else None,
        }

    def get_odds_ratios(self) -> dict:
        """计算优势比 (Odds Ratio = exp(coefficient))"""
        return {feat: round(np.exp(coef), 4) for feat, coef in self.coefficients.items()}

    def get_feature_importance(self, normalize: bool = True) -> dict:
        """
        特征重要性（基于系数绝对值）

        参数:
            normalize: 是否归一化到 [0, 1]

        返回:
            {feature: importance_score}
        """
        importance = {feat: abs(coef) for feat, coef in self.coefficients.items()}
        if normalize and sum(importance.values()) > 0:
            total = sum(importance.values())
            importance = {k: v / total for k, v in importance.items()}
        return dict(sorted(importance.items(), key=lambda x: x[1], reverse=True))


@dataclass
class CalibrationResult:
    """概率校准结果"""

    calibrated: bool = False
    method: str = "platt"  # "platt" / "isotonic" / "none"
    calibrator: object = None  # 校准器对象
    brier_score_before: float = None  # 校准前 Brier 分数
    brier_score_after: float = None  # 校准后 Brier 分数
    ece_before: float = None  # 校准前期望校准误差
    ece_after: float = None  # 校准后期望校准误差

    def to_dict(self) -> dict:
        return {
            "calibrated": self.calibrated,
            "method": self.method,
            "brier_score_before": round(self.brier_score_before, 6) if self.brier_score_before is not None else None,
            "brier_score_after": round(self.brier_score_after, 6) if self.brier_score_after is not None else None,
            "ece_before": round(self.ece_before, 4) if self.ece_before is not None else None,
            "ece_after": round(self.ece_after, 4) if self.ece_after is not None else None,
        }


# ==================== sklearn 实现 ====================


@dataclass
class LogisticConfig:
    """Logistic 回归训练配置（可选参数集中管理）"""

    penalty: str = "l1"  # 正则化类型: l1 / l2 / elasticnet
    c_value: float = 1.0  # 正则化强度倒数（越小越强），映射到 sklearn C 参数
    solver: str = "saga"  # 优化算法
    max_iter: int = 1000  # 最大迭代次数
    class_weight: str = "balanced"  # 类别权重策略
    fit_intercept: bool = True  # 是否拟合截距
    random_state: int = 42  # 随机种子


def train_logistic_sklearn(
    x_train: np.ndarray,
    y_train: np.ndarray,
    feature_names: list | None = None,
    config: LogisticConfig | None = None,
    x_val: np.ndarray | None = None,
) -> LogisticModelResult:
    """
    使用 sklearn 训练 Logistic 回归模型（工程预测用途）。

    参数:
        x_train: 训练特征矩阵
        y_train: 训练标签
        feature_names: 特征名列表
        config: LogisticConfig 训练配置，None 则使用默认参数
        x_val: 验证特征矩阵（可选，如有则计算验证准确率）

    返回:
        LogisticModelResult
    """
    from sklearn.linear_model import LogisticRegression

    if config is None:
        config = LogisticConfig()
    if feature_names is None:
        feature_names = [f"feature_{i}" for i in range(x_train.shape[1])]

    y_val = None  # 从 x_val 推导

    model = LogisticRegression(
        penalty=config.penalty,
        C=config.c_value,
        solver=config.solver,
        max_iter=config.max_iter,
        class_weight=config.class_weight,
        fit_intercept=config.fit_intercept,
        random_state=config.random_state,
    )

    model.fit(x_train, y_train)

    # 提取系数
    coefficients = dict(zip(feature_names, model.coef_[0]))

    # 训练集性能
    train_score = model.score(x_train, y_train)

    # 验证集性能
    if x_val is not None and y_val is not None:
        val_score = model.score(x_val, y_val)
        logger.info(f"验证集准确率: {val_score:.4f}")

    # 非零系数数量（L1 稀疏化效果）
    n_nonzero = sum(1 for c in model.coef_[0] if abs(c) > 1e-6)

    intercept = float(model.intercept_[0]) if config.fit_intercept else 0.0

    result = LogisticModelResult(
        model=model,
        model_type="sklearn",
        intercept=intercept,
        coefficients=coefficients,
        feature_names=feature_names,
        n_features=x_train.shape[1],
        n_samples=x_train.shape[0],
        penalty=config.penalty,
        c_value=config.c_value,
        train_score=train_score,
        converged=(getattr(model, "n_iter_", [0])[0] < config.max_iter if hasattr(model, "n_iter_") else True),
        n_iterations=(getattr(model, "n_iter_", [0])[0] if hasattr(model, "n_iter_") else 0),
    )

    logger.info(
        f"sklearn Logistic回归训练完成: "
        f"penalty={config.penalty}, C={config.c_value}, "
        f"非零系数 {n_nonzero}/{len(feature_names)}, "
        f"训练准确率 {train_score:.4f}"
    )
    return result


# ==================== statsmodels 实现 ====================


def train_logistic_statsmodels(
    x_train: np.ndarray,
    y_train: np.ndarray,
    feature_names: list | None = None,
    significance_level: float = 0.05,
    fit_intercept: bool = True,
) -> LogisticModelResult:
    """
    使用 statsmodels 训练 Logistic 回归模型（统计推断用途）
    输出系数 p 值、显著性检验、标准误，适合风险归因解释。

    参数:
        x_train: 训练特征矩阵
        y_train: 训练标签
        feature_names: 特征名列表
        significance_level: 显著性水平
        fit_intercept: 是否拟合截距

    返回:
        LogisticModelResult (含完整统计检验结果)
    """
    import statsmodels.api as sm

    if feature_names is None:
        feature_names = [f"feature_{i}" for i in range(x_train.shape[1])]

    # 添加常数项
    if fit_intercept:
        x_aug = sm.add_constant(x_train)
        all_features = ["const"] + feature_names
    else:
        x_aug = x_train
        all_features = feature_names

    # 拟合 Logistic 回归
    try:
        model = sm.Logit(y_train, x_aug).fit(disp=0, maxiter=1000)
        converged = True
    except Exception as e:
        logger.warning(f"statsmodels Logit 拟合失败: {e}，尝试使用 method='bfgs'")
        try:
            model = sm.Logit(y_train, x_aug).fit(disp=0, maxiter=1000, method="bfgs")
            converged = True
        except Exception as e2:
            logger.error(f"statsmodels 所有方法均失败: {e2}")
            raise RuntimeError(f"Logistic 回归拟合失败: {e2}") from e2

    # 提取系数（兼容 statsmodels 返回 numpy array 或 pandas Series）
    def _to_series(val, labels):
        """将 statsmodels 输出转为带标签的 Series"""
        if isinstance(val, pd.Series):
            return val
        if isinstance(val, np.ndarray):
            return pd.Series(val, index=labels)
        return pd.Series(val)

    labels = all_features if fit_intercept else feature_names
    params = _to_series(model.params, labels)
    pvalues = _to_series(model.pvalues, labels)
    stderr = _to_series(model.bse, labels)
    try:
        zvalues = _to_series(model.tvalues, labels)
    except AttributeError:
        zvalues = params / stderr

    intercept = float(params.get("const", 0.0)) if fit_intercept else 0.0

    coefficients = {}
    p_values = {}
    z_scores = {}
    standard_errors = {}
    significant_features = []

    for feat in feature_names:
        if feat in params.index:
            coefficients[feat] = float(params[feat])
            pval = float(pvalues.get(feat, 1.0))
            p_values[feat] = pval
            z_scores[feat] = float(zvalues.get(feat, 0.0))
            standard_errors[feat] = float(stderr.get(feat, 0.0))
            if pval < significance_level:
                significant_features.append(feat)

    # 训练集准确率
    y_pred_prob = model.predict(x_aug)
    y_pred_class = (y_pred_prob >= 0.5).astype(int)
    train_score = float(np.mean(y_pred_class == y_train))

    result = LogisticModelResult(
        model=model,
        model_type="statsmodels",
        intercept=intercept,
        coefficients=coefficients,
        feature_names=feature_names,
        n_features=x_train.shape[1],
        n_samples=x_train.shape[0],
        train_score=train_score,
        converged=converged,
        n_iterations=int(getattr(model, "nobs", 0)),
        p_values=p_values,
        z_scores=z_scores,
        standard_errors=standard_errors,
        significant_features=significant_features,
    )

    logger.info(
        f"statsmodels Logistic回归完成: "
        f"显著特征 {len(significant_features)}/{len(feature_names)}, "
        f"Pseudo R²={getattr(model, 'prsquared', None)}"
    )
    return result


# ==================== 概率校准 ====================


def calibrate_probabilities(
    model_result: LogisticModelResult,
    x_cal: np.ndarray,
    y_cal: np.ndarray,
    method: str = "platt",
    cv: int = 5,
) -> tuple[np.ndarray, CalibrationResult]:
    """
    Platt 概率校准 —— 修正 Logistic 回归输出的系统性概率偏差。

    【为什么需要校准？】
    Logistic 回归通过最大化似然函数求解参数，其输出的"概率"在训练集上
    可能偏乐观或偏悲观。例如：
      - 模型预测违约概率 10%，但实际该分数段违约率为 15%（模型过于乐观）
      - 模型预测违约概率 30%，但实际该分数段违约率为 25%（模型过于悲观）

    【Platt Scaling 原理】
    在 Logistic 回归输出 logit 之后，再训练一个单变量 Sigmoid 校准器：
        P_calibrated = 1 / (1 + e^-(A × logit(P_raw) + B))
    其中 A 和 B 在校准集上拟合，不改变模型的排序能力（AUC 不变），
    仅修正概率的绝对值。

    【评估指标】
      - Brier Score：预测概率与真实标签的均方误差，越小越好
      - ECE (Expected Calibration Error)：预测置信度与真实准确率的期望偏差

    参数:
        model_result: 训练好的模型结果
        x_cal: 校准集特征（建议使用验证集，避免过拟合）
        y_cal: 校准集标签
        method: 校准方法 "platt" / "isotonic" / "none"
        cv: 交叉验证折数（防止校准器过拟合校准集）

    返回:
        (校准后概率, CalibrationResult含Brier/ECE前后对比)
    """
    from sklearn.calibration import CalibratedClassifierCV
    from sklearn.metrics import brier_score_loss

    if method == "none" or not hasattr(model_result.model, "predict_proba"):
        if hasattr(model_result.model, "predict_proba"):
            calibrated_proba = model_result.model.predict_proba(x_cal)[:, 1]
        else:
            calibrated_proba = _predict_proba_fallback(model_result, x_cal)
        return calibrated_proba, CalibrationResult(calibrated=False)

    # 校准前 Brier 分数
    proba_before = model_result.model.predict_proba(x_cal)[:, 1]
    brier_before = brier_score_loss(y_cal, proba_before)
    ece_before = _compute_ece(y_cal, proba_before)

    if method == "platt":
        calibrated_model = CalibratedClassifierCV(
            estimator=model_result.model,
            method="sigmoid",  # Platt scaling
            cv=cv,
        )
    elif method == "isotonic":
        calibrated_model = CalibratedClassifierCV(
            estimator=model_result.model,
            method="isotonic",
            cv=cv,
        )
    else:
        return proba_before, CalibrationResult(calibrated=False)

    calibrated_model.fit(x_cal, y_cal)
    calibrated_proba = calibrated_model.predict_proba(x_cal)[:, 1]

    # 校准后 Brier 分数
    brier_after = brier_score_loss(y_cal, calibrated_proba)
    ece_after = _compute_ece(y_cal, calibrated_proba)

    result = CalibrationResult(
        calibrated=True,
        method=method,
        calibrator=calibrated_model,
        brier_score_before=brier_before,
        brier_score_after=brier_after,
        ece_before=ece_before,
        ece_after=ece_after,
    )

    logger.info(
        f"概率校准完成 [{method}]: "
        f"Brier: {brier_before:.4f} → {brier_after:.4f}, "
        f"ECE: {ece_before:.4f} → {ece_after:.4f}"
    )
    return calibrated_proba, result


def _compute_ece(y_true: np.ndarray, y_prob: np.ndarray, n_bins: int = 10) -> float:
    """
    计算期望校准误差 (Expected Calibration Error)

    ECE = Σ(|B_bin| / n) × |accuracy(B_bin) - confidence(B_bin)|
    """
    bins = np.linspace(0.0, 1.0, n_bins + 1)
    ece = 0.0
    n = len(y_true)

    for i in range(n_bins):
        bin_mask = (y_prob >= bins[i]) & (y_prob < bins[i + 1])
        n_bin = bin_mask.sum()
        if n_bin == 0:
            continue
        bin_acc = y_true[bin_mask].mean()
        bin_conf = y_prob[bin_mask].mean()
        ece += (n_bin / n) * abs(bin_acc - bin_conf)

    return float(ece)


def _predict_proba_fallback(
    model_result: LogisticModelResult,
    x_data: np.ndarray,
) -> np.ndarray:
    """预测概率的回退方法（当模型不支持 predict_proba 时）"""
    coef_array = np.array([model_result.coefficients.get(feat, 0.0) for feat in model_result.feature_names])
    log_odds = x_data @ coef_array + model_result.intercept
    proba = 1.0 / (1.0 + np.exp(-log_odds))
    return proba


# ==================== 便捷函数 ====================


def predict_proba(
    model_result: LogisticModelResult,
    x_data: np.ndarray,
    calibrated: bool = False,
    calibrator: object | None = None,
) -> np.ndarray:
    """
    预测违约概率

    参数:
        model_result: 模型结果
        x_data: 特征矩阵
        calibrated: 是否使用校准器
        calibrator: 校准器对象

    返回:
        ndarray: 违约概率 [0, 1]
    """
    if calibrated and calibrator is not None:
        probs = calibrator.predict_proba(x_data)[:, 1]
    elif hasattr(model_result.model, "predict_proba"):
        probs = model_result.model.predict_proba(x_data)[:, 1]
    else:
        probs = _predict_proba_fallback(model_result, x_data)
    return probs


def get_model_summary(model_result: LogisticModelResult) -> str:
    """
    生成模型拟合摘要报告

    参数:
        model_result: 模型结果

    返回:
        str: Markdown 格式的摘要文本
    """
    lines = []
    lines.append("# Logistic 回归模型摘要")
    lines.append("")
    lines.append(f"- **模型类型:** {model_result.model_type}")
    lines.append(f"- **样本数:** {model_result.n_samples}")
    lines.append(f"- **特征数:** {model_result.n_features}")
    lines.append(f"- **正则化:** {model_result.penalty} (C={model_result.c_value})")
    lines.append(f"- **截距:** {model_result.intercept:.4f}")
    lines.append(f"- **训练准确率:** {model_result.train_score:.4f}")
    lines.append(f"- **收敛:** {'是' if model_result.converged else '否'}")
    lines.append("")

    if model_result.p_values:
        lines.append("## 系数及显著性检验")
        lines.append("")
        lines.append("| 特征 | 系数 | 优势比 | p值 | 显著 |")
        lines.append("|------|------|--------|------|------|")
        for feat in model_result.feature_names:
            coef = model_result.coefficients.get(feat, 0)
            odds = np.exp(coef)
            pval = model_result.p_values.get(feat, 1.0)
            sig = "✓" if pval < 0.05 else ""
            lines.append(f"| {feat} | {coef:.4f} | {odds:.4f} | {pval:.4f} | {sig} |")

        n_sig = len(model_result.significant_features)
        lines.append(f"\n共 {n_sig}/{len(model_result.feature_names)} 个特征在 0.05 水平显著")

    return "\n".join(lines)
