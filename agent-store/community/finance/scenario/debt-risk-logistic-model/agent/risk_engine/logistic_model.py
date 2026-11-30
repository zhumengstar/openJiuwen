"""
Logistic 回归模型模块（债务风险评估）
提供 sklearn（工程预测）和 statsmodels（统计推断）两种实现。
支持 L1 正则化、Platt 概率校准、系数显著性检验、
WOE/IV 编码、ROC 曲线评估。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd
import statsmodels.api as sm
from sklearn.calibration import CalibratedClassifierCV
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import brier_score_loss, roc_auc_score, roc_curve

logger = logging.getLogger(__name__)


# ==================== 配置与结果数据结构 ====================


@dataclass
class LogisticConfig:
    """Logistic 回归训练配置（可选参数集中管理）

    设计原则：sklearn 参数名与金融业务含义之间的桥接层。
    避免调用方直接接触 sklearn 原始参数（C、penalty 等），
    通过有业务含义的配置集中控制模型行为。
    """

    penalty: str = "l1"
    """正则化类型:
        l1 (Lasso):  产生稀疏解，自动剔除无关特征，适合特征较多且有冗余的场景。
                     债务风险场景推荐 L1，因为 WOE 编码后特征间可能有弱相关，
                     L1 能自动做特征选择，系数为 0 的特征可直接排除。
        l2 (Ridge):  控制系数大小但不产生稀疏解，适合已知所有特征都有预测价值的场景。
        elasticnet:  L1 + L2 的混合，适合特征高度相关的场景。
    """
    c_value: float = 1.0
    """正则化强度倒数（映射到 sklearn C 参数）。
        C 越小 = 正则化越强 = 系数越趋于 0 = 模型越简单。
        C=0.1: 较强正则化 → 更多系数被压缩到 0（L1）或接近 0（L2）
        C=1.0: 默认强度 → 平衡拟合与泛化
        C=10.0: 弱正则化 → 模型更接近 OLS，可能过拟合
        建议通过交叉验证选择最优 C 值。
    """
    solver: str = "saga"
    """优化算法。
        saga: 支持 L1/L2/elasticnet，大数据集下快速收敛，推荐默认使用。
        lbfgs: L2 专用，内存小但对 L1 无原生支持。
        liblinear: 小数据集 L1/L2，但 OVR 方案比 SAGA 慢。
    """
    max_iter: int = 1000
    """最大迭代次数。对于 WOE 编码后的债务特征（10-20 维），1000 次足够收敛。"""
    class_weight: str = "balanced"
    """类别权重策略。
        balanced: 自动按 1/n_classes 比例调整权重，缓解样本不均衡问题。
                  违约率 15% 时，少数类（违约）权重 = 1/(2*0.15) ≈ 3.33，
                  多数类（正常）权重 = 1/(2*0.85) ≈ 0.59，
                  模型会额外"关心"违约样本，提升召回率。
        None: 所有样本等权重，偏向多数类。
    """
    fit_intercept: bool = True
    """是否拟合截距项。评分卡模型中截距对应"基准信用风险水平"，通常需要拟合。"""
    random_state: int = 42
    """随机种子，保证实验可复现。SAGA solver 有随机性，固定种子可消除差异。"""


@dataclass
class LogisticModelResult:
    """Logistic 回归拟合结果 —— 统一封装 sklearn（预测）和 statsmodels（推断）的输出"""

    # ── 模型对象 ──
    model: object
    """sklearn LogisticRegression 或 statsmodels LogitResults 对象，供后续预测/校准使用"""
    model_type: str = "sklearn"
    """"sklearn" 侧重工程预测（支持 L1 正则化等），"statsmodels" 侧重统计推断（p 值/标准误）"""

    # ── 模型系数 ──
    intercept: float = 0.0
    """截距项 (β₀)，对应 Logit 中的基准风险水平。截距越大 = 违约概率越高"""
    coefficients: dict = None
    """特征系数映射 {feature_name: β_j}。
    β_j > 0: 特征值增加 → 违约概率上升（危险因子，如 LGD）
    β_j < 0: 特征值增加 → 违约概率下降（保护因子，如利息覆盖率）
    在 WOE 编码后，β 通常为负数（WOE 使用 Good/Bad 比率公式）"""
    feature_names: list = None
    """特征名列表，保持与系数和输入矩阵的列顺序一致"""

    # ── 训练元信息 ──
    n_features: int = 0
    n_samples: int = 0
    penalty: str = "l1"
    """正则化类型: l1 (Lasso 特征选择) / l2 (Ridge 系数压缩)"""
    c_value: float = 1.0
    """正则化强度倒数。C 越小正则化越强，系数越趋近于 0"""

    # ── 统计检验 — 仅 statsmodels 提供 ──
    p_values: dict = None
    """{feature: p_value}。p < 0.05 表示该系数在 95% 置信水平下显著不为 0"""
    z_scores: dict = None
    """{feature: z_statistic}。z 值 = 系数 / 标准误，用于 Wald 检验"""
    standard_errors: dict = None
    """{feature: std_err}。系数估计的标准误差，越小估计越精确"""
    significant_features: list = None
    """p < 0.05 的特征列表，对应在统计上与违约显著相关的债务特征"""

    # ── 训练性能 ──
    train_score: float = 0.0
    """训练集准确率（Accuracy）。注意：样本不均衡时此指标可能虚高，
    更可靠的指标是 AUC、KS"""
    converged: bool = True
    """优化算法是否收敛。False 表示需增加 max_iter 或调整 solver"""
    n_iterations: int = 0
    """实际迭代次数。sklearn 模型中 n_iter_ 的值；statsmodels 中为样本数"""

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
            "c_value": self.c_value,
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
    """概率校准结果 —— 评估模型预测概率与真实频率的一致性"""

    calibrated: bool = False
    """是否实际执行了校准"""
    method: str = "platt"
    """校准方法: "platt" (Platt Scaling Sigmoid) / "isotonic" (保序回归) / "none" """

    calibrator: object = None
    """sklearn CalibratedClassifierCV 校准器对象，后续预测时复用"""

    # ── 校准前后对比指标 ──
    brier_score_before: float = None
    """校准前 Brier 分数 (MSE between predicted prob and true label)。越小越好，0 表示完美。"""
    brier_score_after: float = None
    """校准后 Brier 分数。若 brier_after < brier_before，校准有效果。"""

    ece_before: float = None
    """校准前期望校准误差 (Expected Calibration Error)。
    ECE = Σ (|B_b|/n) × |accuracy(B_b) - confidence(B_b)|。
    越小表示预测概率越接近真实频率。"""
    ece_after: float = None
    """校准后 ECE。ECE 下降幅度反映了校准改善程度。"""

    def to_dict(self) -> dict:
        return {
            "calibrated": self.calibrated,
            "method": self.method,
            "brier_score_before": round(self.brier_score_before, 6) if self.brier_score_before is not None else None,
            "brier_score_after": round(self.brier_score_after, 6) if self.brier_score_after is not None else None,
            "ece_before": round(self.ece_before, 4) if self.ece_before is not None else None,
            "ece_after": round(self.ece_after, 4) if self.ece_after is not None else None,
        }


@dataclass
class RocCurveResult:
    """ROC 曲线及模型区分能力评估结果 —— 风控模型最核心的评价维度"""

    fpr: np.ndarray = None
    """假阳性率 (False Positive Rate)：被误判为违约的正常样本比例。
    FPR = FP / (FP + TN)。取值范围 [0,1]，越接近 0 越好。"""
    tpr: np.ndarray = None
    """真阳性率 (True Positive Rate / Recall / 敏感度)：被正确识别的违约样本比例。
    TPR = TP / (TP + FN)。取值范围 [0,1]，越接近 1 越好。"""
    thresholds: np.ndarray = None
    """与 fpr/tpr 对应的分类阈值序列。每个阈值对应一对 (fpr, tpr) 坐标。"""

    auc: float = 0.0
    """ROC 曲线下面积 (Area Under Curve)：综合衡量模型区分能力。
    AUC=1.0 完美区分的理论上限；AUC=0.5 随机猜测（无用模型）；
    AUC<0.5 模型反着用更好。债务风控通常要求 AUC ≥ 0.7。"""
    gini: float = 0.0
    """Gini 系数 = 2 × AUC - 1。风控行业常用指标，取值范围 [-1,1]。
    Gini > 0.4 表示模型有较好区分度。"""

    ks_value: float = 0.0
    """KS 统计量 = max(|TPR - FPR|)：好/坏样本累积分布的最大垂直距离。
    风控中最直观的区分度指标。KS > 0.4 良好，> 0.5 优秀。"""
    ks_threshold: float = 0.0
    """KS 最大值对应的分类阈值：业务中常用的"最优切分点"。"""
    optimal_threshold: float = 0.0
    """Youden 指数最优阈值：max(TPR - FPR)，综合平衡灵敏度和特异度。"""

    def to_dict(self) -> dict:
        return {
            "auc": round(self.auc, 6),
            "gini": round(self.gini, 6),
            "ks_value": round(self.ks_value, 6),
            "ks_threshold": round(self.ks_threshold, 6),
            "optimal_threshold": round(self.optimal_threshold, 6),
        }


@dataclass
class WoeIvResult:
    """WOE/IV 分箱计算结果 —— 单个特征的证据权重和信息量"""

    feature_name: str = ""
    """特征名称"""

    iv_value: float = 0.0
    """Information Value (信息量): 衡量该特征对目标变量的整体预测能力。
    IV < 0.02 无预测力 → 建议剔除；IV > 0.3 强预测力 → 核心特征。"""

    bins: list = None
    """分箱边界列表。例如 [0, 10, 50, 100] 表示分 3 箱: (0,10], (10,50], (50,100]。"""

    woe_values: list = None
    """各分箱的 WOE（证据权重）值。与 bins 一一对应。
    WOE > 0: 该箱偏安全（好样本比例高于坏样本比例）。
    WOE < 0: 该箱偏危险（坏样本比例高于好样本比例）。"""

    event_rates: list = None
    """各分箱的违约率（Bad Rate）。例如 [0.02, 0.08, 0.25]
    表示三个分箱的违约率分别为 2%、8%、25%。"""

    sample_counts: list = None
    """各分箱的样本数。用于判断分箱的统计可靠性（样本太少→WOE 不可靠）。"""

    def __post_init__(self):
        if self.bins is None:
            self.bins = []
        if self.woe_values is None:
            self.woe_values = []
        if self.event_rates is None:
            self.event_rates = []
        if self.sample_counts is None:
            self.sample_counts = []

    def to_dict(self) -> dict:
        return {
            "feature_name": self.feature_name,
            "iv_value": round(self.iv_value, 6),
            "bins": self.bins,
            "woe_values": [round(w, 6) for w in self.woe_values],
            "event_rates": [round(r, 6) for r in self.event_rates],
            "sample_counts": self.sample_counts,
        }

    @property
    def iv_strength(self) -> str:
        """IV 值对应的预测力等级"""
        if self.iv_value < 0.02:
            return "无预测力"
        elif self.iv_value < 0.1:
            return "弱"
        elif self.iv_value < 0.3:
            return "中等"
        elif self.iv_value < 0.5:
            return "强"
        else:
            return "极强"


# ==================== WOE / IV 计算 ====================


def calculate_woe_iv(
    x_data: np.ndarray,
    y_data: np.ndarray,
    feature_name: str = "feature",
    n_bins: int = 10,
    strategy: str = "quantile",
) -> WoeIvResult:
    """
    计算单个特征的 Weight of Evidence (WOE) 和 Information Value (IV)。

    **WOE 定义**

    对于第 :math:`i` 个分箱 :math:`B_i`，定义：

    .. math::

        \\text{Good}_i &= \\text{该分箱中 } Y=0 \\text{ 的样本数} \\\\
        \\text{Bad}_i  &= \\text{该分箱中 } Y=1 \\text{ 的样本数} \\\\
        \\text{Good}_T &= \\sum_i \\text{Good}_i \\\\
        \\text{Bad}_T  &= \\sum_i \\text{Bad}_i

    .. math::

        WOE_i = \\ln\\left(\\frac{\\text{Bad}_i \\,/\\, \\text{Bad}_T}
                                   {\\text{Good}_i \\,/\\, \\text{Good}_T}\\right)

    WOE 衡量各分箱中违约客群与非违约客群比例的相对差异：
      - WOE > 0：该分箱违约比例高于整体 → 风险较高
      - WOE < 0：该分箱违约比例低于整体 → 风险较低
      - WOE = 0：该分箱与整体无差异

    **IV 定义**

    .. math::

        IV_i = \\left(\\frac{\\text{Bad}_i}{\\text{Bad}_T}
                     - \\frac{\\text{Good}_i}{\\text{Good}_T}\\right)
               \\times WOE_i

    .. math::

        IV = \\sum_{i=1}^{k} IV_i

    IV 衡量特征对目标变量的整体区分能力：
      - IV < 0.02：无预测力
      - 0.02 <= IV < 0.1：弱预测力
      - 0.1  <= IV < 0.3：中等预测力
      - 0.3  <= IV < 0.5：强预测力
      - IV >= 0.5：极强预测力（需注意过拟合风险）

    参数:
        x_data: 特征向量 (n_samples,)
        y_data: 标签向量 (n_samples,), 1 表示违约
        feature_name: 特征名称
        n_bins: 分箱数
        strategy: 分箱策略 "quantile" (等频) / "uniform" (等宽)

    返回:
        WoeIvResult: 含 WOE、IV 及各分箱统计信息
    """
    if len(x_data.shape) > 1 and x_data.shape[1] > 1:
        raise ValueError("calculate_woe_iv 只接受单个特征，请传入一维数组或 (n,1) 形状")

    x_flat = x_data.flatten() if len(x_data.shape) > 1 else x_data
    y_flat = y_data.flatten() if len(y_data.shape) > 1 else y_data

    eps = 1e-10  # 防止 log(0) 或除以零

    # 分箱
    if strategy == "quantile":
        bins_array = np.quantile(x_flat, np.linspace(0, 1, n_bins + 1))
        # 去重边界以处理重复分位点
        bins_array = np.unique(bins_array)
    elif strategy == "uniform":
        bins_array = np.linspace(x_flat.min(), x_flat.max(), n_bins + 1)
    else:
        raise ValueError(f"不支持的分箱策略: {strategy}")

    # 如果唯一分界点太少，直接使用全部数据作为一个分箱
    if len(bins_array) < 2:
        bins_array = np.array([x_flat.min() - eps, x_flat.max() + eps])

    bin_indices = np.digitize(x_flat, bins_array[1:-1])

    total_bad = float(np.sum(y_flat))
    total_good = float(len(y_flat) - total_bad)

    if total_bad == 0 or total_good == 0:
        return WoeIvResult(
            feature_name=feature_name,
            iv_value=0.0,
            bins=[float(b) for b in bins_array],
            woe_values=[],
            event_rates=[],
            sample_counts=[],
        )

    woe_list = []
    iv_list = []
    event_rate_list = []
    count_list = []
    bin_labels = []

    n_actual_bins = len(np.unique(bin_indices))
    for i in range(n_actual_bins):
        mask = bin_indices == i
        n_bin = int(mask.sum())
        if n_bin == 0:
            continue

        bad_i = float(np.sum(y_flat[mask]))
        good_i = float(n_bin - bad_i)

        # 平滑处理
        bad_i = max(bad_i, eps)
        good_i = max(good_i, eps)

        woe = np.log((bad_i / total_bad) / (good_i / total_good))
        iv_part = (bad_i / total_bad - good_i / total_good) * woe

        woe_list.append(float(woe))
        iv_list.append(float(iv_part))
        event_rate_list.append(float(bad_i / n_bin))
        count_list.append(n_bin)
        bin_labels.append(i)

    iv_total = float(sum(iv_list))

    return WoeIvResult(
        feature_name=feature_name,
        iv_value=iv_total,
        bins=[float(b) for b in bins_array],
        woe_values=woe_list,
        event_rates=event_rate_list,
        sample_counts=count_list,
    )


def calculate_batch_woe_iv(
    x_data: np.ndarray,
    y_data: np.ndarray,
    feature_names: list | None = None,
    n_bins: int = 10,
    strategy: str = "quantile",
) -> list:
    """
    批量计算多个特征的 WOE/IV。

    参数:
        x_data: 特征矩阵 (n_samples, n_features)
        y_data: 标签向量
        feature_names: 特征名列表，None 则自动命名
        n_bins: 分箱数
        strategy: 分箱策略

    返回:
        List[WoeIvResult]: 按 IV 降序排列的结果列表
    """
    if feature_names is None:
        feature_names = [f"feature_{i}" for i in range(x_data.shape[1])]

    results = []
    for idx, name in enumerate(feature_names):
        result = calculate_woe_iv(
            x_data[:, idx],
            y_data,
            feature_name=name,
            n_bins=n_bins,
            strategy=strategy,
        )
        results.append(result)

    # 按 IV 降序排列
    results.sort(key=lambda r: r.iv_value, reverse=True)
    return results


# ==================== sklearn 实现 ====================


def train_logistic_sklearn(
    x_train: np.ndarray,
    y_train: np.ndarray,
    feature_names: list | None = None,
    config: LogisticConfig | None = None,
) -> LogisticModelResult:
    """
    使用 sklearn 训练 Logistic 回归模型（工程预测用途）。

    【sklearn vs statsmodels 选择】
        - sklearn: 支持 L1/L2 正则化（防止过拟合），class_weight 处理样本不均衡，
          CalibratedClassifierCV 概率校准，速度快，适合生产预测。
        - statsmodels: 提供 p 值、标准误、z 统计，适合风险归因解释和监管报告。

    【sklearn LogisticRegression 参数说明】
        - penalty='l1': 产生稀疏解，系数中不重要的特征直接归零（自动特征选择）。
          在债务风险场景推荐使用，可剔除冗余的 WOE 特征。
        - C=1.0: 正则化强度的倒数。C 越小惩罚越强，更多系数 → 0。
          需要在验证集上用交叉验证调优最优 C 值。
        - solver='saga': 唯一同时支持 L1 和 class_weight 的 solver，默认选择。
        - class_weight='balanced': 对少数类（违约）自动加权，缓解 15% 违约率下的类别不均衡。
        - max_iter=1000: 优化迭代上限。如果 n_iter_ >= max_iter，提示未收敛，需增大。
        - fit_intercept=True: 必须拟合截距，评分卡中截距对应"基准违约风险"。

    【L1 vs L2 正则化的金融含义】
        - L1 (Lasso): 倾向于将无预测力特征的系数压缩到 0，实现"硬"特征选择。
        - L2 (Ridge): 将系数向 0 方向收缩但不归零，所有特征都有贡献，系数量级更均衡。
        - 债务风控场景推荐 L1：特征间有弱共线性且并非所有特征都有真实预测力。

    参数:
        x_train: 训练特征矩阵 (n_samples, n_features)
        y_train: 训练标签 (n_samples,)，0=正常，1=违约
        feature_names: 特征名列表，None 则自动命名
        config: LogisticConfig 训练配置，None 则使用默认参数 (L1, C=1.0, balanced)

    返回:
        LogisticModelResult: 含模型对象、系数、训练信息
    """
    if config is None:
        config = LogisticConfig()
    if feature_names is None:
        feature_names = [f"feature_{i}" for i in range(x_train.shape[1])]

    # 构建 sklearn LogisticRegression —— 所有参数通过 LogisticConfig 桥接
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

    # 提取系数: model.coef_ 形状为 (1, n_features)
    coefficients = dict(zip(feature_names, model.coef_[0]))

    # 训练集性能（准确率，不均衡样本下需配合 AUC/KS 评估）
    train_score = model.score(x_train, y_train)

    # L1 稀疏化效果统计：系数严格为 0 的特征数量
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
        f"penalty={config.penalty}, c_value={config.c_value}, "
        f"非零系数 {n_nonzero}/{len(feature_names)} (L1 稀疏化), "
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
    使用 statsmodels 训练 Logistic 回归模型（统计推断用途）。

    【统计推断 vs 机器学习预测 —— 两种范式】
        sklearn（ML 范式）:
          目标是最小化预测误差，通过正则化、交叉验证等手段优化泛化能力。
          输出：系数 + 预测概率，但不关心系数是否"显著"。
          适用：线上评分、自动决策等纯预测场景。

        statsmodels（统计推断范式）:
          目标是理解和解释变量之间的关系，通过假设检验判断特征是否
          "真正对违约概率有影响"。
          输出：系数 + p 值 + z 统计量 + 标准误 + 置信区间。
          适用：监管报告、风险归因、向业务方解释"为什么这只债违约概率高"。

    【输出解读示例】
        特征: interest_coverage_woe, 系数: -0.85, p 值: 0.003
        解读: 利息覆盖率与违约概率显著负相关（p < 0.01），
              利息覆盖率每提高 1 个标准单位，违约 log-odds 降低 0.85。
              该结论有 99.7% 的置信度（1 - 0.003 = 0.997）。

    参数:
        x_train: 训练特征矩阵 (n_samples, n_features)
        y_train: 训练标签 (n_samples,)
        feature_names: 特征名列表，None 则自动命名
        significance_level: 显著性水平，默认 0.05（95% 置信度）
        fit_intercept: 是否拟合截距。statsmodels 需要显式 sm.add_constant()

    返回:
        LogisticModelResult: 含 p_values, z_scores, standard_errors, significant_features

    异常:
        RuntimeError: 当默认方法和 bfgs 均不收敛时抛出
    """
    if feature_names is None:
        feature_names = [f"feature_{i}" for i in range(x_train.shape[1])]

    # statsmodels 需要显式添加常数项（不像 sklearn 有 fit_intercept 参数）
    if fit_intercept:
        x_aug = sm.add_constant(x_train)
        all_features = ["const"] + feature_names
    else:
        x_aug = x_train
        all_features = feature_names

    # ── 拟合 Logistic 回归 ──
    # 默认使用 Newton-Raphson 方法（速度快但要求 Hessian 正定）
    # 若失败则回退到 BFGS（拟牛顿法，更鲁棒但稍慢）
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


# ==================== ROC 曲线评估 ====================


def compute_roc_curve(
    model_result: LogisticModelResult,
    x_data: np.ndarray,
    y_data: np.ndarray,
) -> RocCurveResult:
    """
    计算 ROC 曲线、AUC、Gini 系数及 KS 统计量。

    **Gini 系数**

    .. math::

        \\text{Gini} = 2 \\times \\text{AUC} - 1

    Gini 取值 [-1, 1]，越大表示模型区分能力越强。

    **KS 统计量**

    .. math::

        KS = \\max_{t} \\,|TPR(t) - FPR(t)|

    KS 衡量模型在正负样本间的最大区分度，
    通常在 0.2~0.75 之间，>0.3 可接受，>0.5 优秀。

    参数:
        model_result: 训练好的模型结果
        x_data: 特征矩阵
        y_data: 标签向量

    返回:
        RocCurveResult
    """
    y_prob = predict_proba(model_result, x_data)
    fpr, tpr, thresholds = roc_curve(y_data, y_prob)
    auc = float(roc_auc_score(y_data, y_prob))
    gini = 2.0 * auc - 1.0

    # KS 统计量
    ks_array = np.abs(tpr - fpr)
    ks_idx = int(np.argmax(ks_array))
    ks_value = float(ks_array[ks_idx])
    ks_threshold = float(thresholds[ks_idx]) if ks_idx < len(thresholds) else 0.0

    # Youden 指数最优阈值 (maximize TPR - FPR)
    youden_idx = int(np.argmax(tpr - fpr))
    optimal_threshold = float(thresholds[youden_idx]) if youden_idx < len(thresholds) else 0.5

    result = RocCurveResult(
        fpr=fpr,
        tpr=tpr,
        thresholds=thresholds,
        auc=auc,
        gini=gini,
        ks_value=ks_value,
        ks_threshold=ks_threshold,
        optimal_threshold=optimal_threshold,
    )

    logger.info(f"ROC评估完成: AUC={auc:.4f}, Gini={gini:.4f}, KS={ks_value:.4f} (threshold={ks_threshold:.4f})")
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

    .. math::

        ECE = \\sum_{b=1}^{B} \\frac{|B_b|}{n}
              \\left| \\text{accuracy}(B_b) - \\text{confidence}(B_b) \\right|

    其中 :math:`B_b` 为第 :math:`b` 个分箱的样本集合，
    :math:`n` 为总样本数。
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
    预测违约概率 —— 核心预测接口。

    【输出格式】
        返回 shape=(n_samples,) 的 numpy 数组，每个元素 ∈ [0,1]。
        数组的每个值表示该债务工具的违约概率。
        例如 [0.03, 0.25, 0.01] 表示：
          - 债项 1 违约概率 3%（较安全）
          - 债项 2 违约概率 25%（较高风险）
          - 债项 3 违约概率 1%（很安全）

    【预测路径】
        1. 若 calibrated=True 且校准器可用 → 使用校准后的概率（推荐，更准确）
        2. 若模型有 predict_proba 方法（sklearn）→ 使用原始模型概率
        3. 否则（statsmodels）→ 回退到手动计算 log_odds → sigmoid

    【概率 vs 分类阈值】
        默认分类阈值是 0.5，但金融场景中通常需要根据业务代价优化阈值：
        - 逾期催收场景：阈值可适当降低（宁可多催也不漏过）
        - 授信审批场景：阈值可适当提高（宁可错过也不放坏账）

    参数:
        model_result: 模型结果
        x_data: 特征矩阵 (n_samples, n_features)
        calibrated: 是否使用校准器
        calibrator: 校准器对象（CalibratedClassifierCV 实例）

    返回:
        ndarray: 违约概率 [0, 1]，长度 = n_samples
    """
    if calibrated and calibrator is not None:
        probs = calibrator.predict_proba(x_data)[:, 1]
    elif hasattr(model_result.model, "predict_proba"):
        probs = model_result.model.predict_proba(x_data)[:, 1]
    else:
        probs = _predict_proba_fallback(model_result, x_data)
    return probs


def predict_class(
    model_result: LogisticModelResult,
    x_data: np.ndarray,
    threshold: float = 0.5,
    calibrated: bool = False,
    calibrator: object | None = None,
) -> np.ndarray:
    """
    预测违约类别

    参数:
        model_result: 模型结果
        x_data: 特征矩阵
        threshold: 分类阈值，默认 0.5
        calibrated: 是否使用校准器
        calibrator: 校准器对象

    返回:
        ndarray: 违约类别 (0/1)
    """
    probs = predict_proba(model_result, x_data, calibrated=calibrated, calibrator=calibrator)
    return (probs >= threshold).astype(int)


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
    lines.append(f"- **正则化:** {model_result.penalty} (c_value={model_result.c_value})")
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


def score(
    model_result: LogisticModelResult,
    x_data: np.ndarray,
    base_score: float = 600.0,
    pdo: float = 50.0,
    odds_at_base: float = 50.0,
) -> np.ndarray:
    """
    将违约概率转换为信用评分卡分数。

    **评分转换公式**

    设 :math:`p` 为违约概率，:math:`odds = p / (1-p)`：

    .. math::

        \\text{Score} = \\text{base}_{\\text{score}}
        - \\frac{\\text{PDO}}{\\ln(2)}
        \\times \\ln(\\text{odds} \\,/\\, \\text{odds}_{\\text{base}})

    其中：
      - :math:`\\text{base}_{\\text{score}}`：基准分（odds_at_base 对应的分数）
      - :math:`\\text{PDO}`：Point of Double Odds，odds 翻倍时分数变化的绝对值
      - :math:`\\text{odds}_{\\text{base}}`：基准 odds

    分数越高，违约风险越低。

    参数:
        model_result: 模型结果
        x_data: 特征矩阵
        base_score: 基准分数
        pdo: 当 odds 翻倍时分数变化的绝对值
        odds_at_base: 基准 odds（对应 base_score 的 odds）

    返回:
        ndarray: 信用评分
    """
    probs = predict_proba(model_result, x_data)
    # 防止边界值
    probs = np.clip(probs, 1e-15, 1.0 - 1e-15)
    odds = probs / (1.0 - probs)
    factor = pdo / np.log(2)
    scores = base_score - factor * np.log(odds / odds_at_base)
    return scores
