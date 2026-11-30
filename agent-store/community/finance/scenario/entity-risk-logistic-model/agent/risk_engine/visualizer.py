"""
可视化模块 (Visualizer)
生成风控建模全套评估图表，每张图对应一个风控分析维度：

  1. ROC 曲线    — 模型整体区分能力（AUC），横轴误报率 vs 纵轴召回率
  2. KS 曲线     — 风控核心指标，好坏样本累计分布的最大间距
  3. 风险分布图   — 正常/风险主体的预测概率分布，理想情况下两组明显分离
  4. 风险等级饼图 — 五级风险等级的样本占比，便于识别风险集中度
  5. 评分分布图   — 按风险等级着色的评分直方图，展示评分整体形态
  6. 混淆矩阵     — TP/TN/FP/FN 四格热力图，直观展示分类错误类型
  7. WOE 分箱图   — 各特征每箱的 WOE 值柱状图，判断单调性和区分方向
  8. 特征系数图   — Logistic 回归系数的水平条形图，识别关键风险因子

所有图表使用 matplotlib 渲染为 PNG，通过 Flask 静态文件服务返回。
"""

import logging
import os
from collections import Counter

import matplotlib
import numpy as np

matplotlib.use("Agg")  # 非交互式后端
import matplotlib.pyplot as plt

logger = logging.getLogger(__name__)

# 全局样式配置
plt.rcParams.update(
    {
        "figure.dpi": 150,
        "savefig.dpi": 150,
        "font.size": 11,
        "axes.titlesize": 14,
        "axes.labelsize": 12,
        "legend.fontsize": 10,
        "figure.figsize": (12, 6),
    }
)

# 风险等级配色
RISK_COLORS = {
    "极低风险": "#4CAF50",
    "低风险": "#8BC34A",
    "中风险": "#FFC107",
    "高风险": "#FF9800",
    "极高风险": "#F44336",
}

LEVEL_COLORS_HEX = ["#4CAF50", "#8BC34A", "#FFC107", "#FF9800", "#F44336"]


def _get_output_path(filename: str, output_dir: str | None = None) -> str:
    """构建输出路径"""
    if output_dir:
        os.makedirs(output_dir, exist_ok=True)
        return os.path.join(output_dir, filename)
    return filename


# ==================== ROC 曲线 ====================


def plot_roc_curve(
    fpr: list,
    tpr: list,
    auc: float,
    thresholds: list | None = None,
    output_path: str | None = None,
) -> plt.Figure:
    """
    绘制 ROC 曲线

    参数:
        fpr: 假阳性率
        tpr: 真阳性率（召回率）
        auc: AUC 值
        thresholds: 阈值列表
        output_path: 输出文件路径（含目录）

    返回:
        matplotlib Figure
    """
    show_thresholds = True  # 默认显示阈值标注
    fig, ax = plt.subplots(figsize=(8, 8))

    ax.plot(fpr, tpr, "b-", linewidth=2, label=f"ROC Curve (AUC = {auc:.4f})")
    ax.plot([0, 1], [0, 1], "k--", linewidth=1, alpha=0.5, label="Random Classifier")
    ax.fill_between(fpr, tpr, alpha=0.15, color="blue")

    if show_thresholds and thresholds is not None and len(thresholds) > 0:
        # 均匀选择标注点
        n_annotations = min(10, len(thresholds))
        indices = np.linspace(0, len(thresholds) - 1, n_annotations, dtype=int)
        for i in indices:
            if i < len(fpr) and i < len(thresholds):
                ax.annotate(
                    f"{thresholds[i]:.2f}",
                    (fpr[i], tpr[i]),
                    fontsize=7,
                    alpha=0.7,
                    xytext=(5, 5),
                    textcoords="offset points",
                )

    ax.set_xlabel("False Positive Rate (FPR)")
    ax.set_ylabel("True Positive Rate (TPR / Recall)")
    ax.set_title(f"ROC Curve — AUC = {auc:.4f}")
    ax.legend(loc="lower right")
    ax.set_xlim([0.0, 1.0])
    ax.set_ylim([0.0, 1.05])
    ax.grid(True, alpha=0.3)

    fig.tight_layout()
    save_path = output_path or "roc_curve.png"
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"ROC 曲线已保存: {save_path}")
    return fig


# ==================== KS 曲线 ====================


def plot_ks_curve(
    ks_curve_data: dict,
    ks: float,
    ks_threshold: float,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制 KS 曲线（风控核心可视化）

    参数:
        ks_curve_data: 来自 calculate_ks 的曲线数据
        ks: KS 值
        ks_threshold: 最优 KS 阈值
    """
    fig, ax = plt.subplots(figsize=(12, 6))

    thresholds = ks_curve_data.get("thresholds", [])
    tpr = ks_curve_data.get("tpr", [])
    fpr = ks_curve_data.get("fpr", [])
    diff = ks_curve_data.get("diff", [])

    if len(thresholds) > 0:
        # x 轴用样本比例（按概率排序）
        x_axis = np.linspace(0, 1, len(thresholds))

        ax.plot(x_axis, tpr, "r-", linewidth=2, label="TPR (Bad Capture Rate)")
        ax.plot(x_axis, fpr, "b-", linewidth=2, label="FPR (Good Capture Rate)")
        ax.plot(x_axis, diff, "g--", linewidth=1.5, label=f"KS = {ks:.4f}")

        # 标注 KS 最大值点
        if len(diff) > 0:
            ks_idx = np.argmax(diff)
            ax.plot(x_axis[ks_idx], diff[ks_idx], "go", markersize=8)
            ax.annotate(
                f"KS={ks:.4f}\nthresh={ks_threshold:.2f}",
                (x_axis[ks_idx], diff[ks_idx]),
                fontsize=10,
                xytext=(15, -20),
                textcoords="offset points",
                arrowprops=dict(arrowstyle="->", color="green"),
            )

    ax.set_xlabel("Sample Proportion (sorted by risk score)")
    ax.set_ylabel("Cumulative Proportion")
    ax.set_title(f"KS Curve — KS = {ks:.4f}")
    ax.legend(loc="best")
    ax.grid(True, alpha=0.3)
    ax.set_xlim([0.0, 1.0])
    ax.set_ylim([0.0, 1.05])

    fig.tight_layout()
    save_path = _get_output_path(output_path or "ks_curve.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"KS 曲线已保存: {save_path}")
    return fig


# ==================== 风险概率分布 ====================


def plot_risk_distribution(
    y_prob_risk: np.ndarray,
    y_prob_normal: np.ndarray,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制风险主体与正常主体的概率分布对比

    参数:
        y_prob_risk: 风险主体 (y=1) 的预测概率
        y_prob_normal: 正常主体 (y=0) 的预测概率
    """
    fig, ax = plt.subplots(figsize=(12, 6))

    bins = np.linspace(0, 1, 51)

    ax.hist(
        y_prob_normal, bins=bins, alpha=0.6, color="#4CAF50", label=f"Normal (n={len(y_prob_normal)})", density=True
    )
    ax.hist(y_prob_risk, bins=bins, alpha=0.6, color="#F44336", label=f"Risk (n={len(y_prob_risk)})", density=True)

    ax.set_xlabel("Predicted Default Probability")
    ax.set_ylabel("Density")
    ax.set_title("Risk vs Normal Entity Probability Distribution")
    ax.legend(loc="upper center")
    ax.grid(True, alpha=0.3)

    fig.tight_layout()
    save_path = _get_output_path(output_path or "risk_distribution.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"风险分布图已保存: {save_path}")
    return fig


# ==================== 风险等级饼图 ====================


def plot_risk_level_pie(
    risk_levels: list,
    risk_labels: list,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制风险等级饼图

    参数:
        risk_levels: 风险等级编号列表
        risk_labels: 风险等级标签
    """
    label_counts = Counter(risk_labels)

    # 按风险等级排序
    level_order = ["极低风险", "低风险", "中风险", "高风险", "极高风险"]
    ordered_labels = [label for label in level_order if label in label_counts]
    ordered_values = [label_counts[label] for label in ordered_labels]
    ordered_colors = [RISK_COLORS.get(label, "#999999") for label in ordered_labels]

    fig, ax = plt.subplots(figsize=(8, 8))

    wedges, texts, autotexts = ax.pie(
        ordered_values,
        labels=ordered_labels,
        colors=ordered_colors,
        autopct="%1.1f%%",
        startangle=90,
        pctdistance=0.75,
    )

    for autotext in autotexts:
        autotext.set_fontsize(10)
        autotext.set_fontweight("bold")

    ax.set_title(f"Entity Risk Level Distribution (n={sum(ordered_values)})")

    fig.tight_layout()
    save_path = _get_output_path(output_path or "risk_level_pie.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"风险等级饼图已保存: {save_path}")
    return fig


# ==================== 评分分布 ====================


def plot_score_distribution(
    scores: np.ndarray,
    risk_levels: list,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制风险评分分布直方图（按风险等级着色）

    参数:
        scores: 风险评分数值
        risk_levels: 风险等级编号
    """
    fig, ax = plt.subplots(figsize=(12, 6))

    scores_arr = np.array(scores)
    levels_arr = np.array(risk_levels)

    bins = 40
    for level in sorted(set(risk_levels)):
        mask = levels_arr == level
        if mask.sum() > 0:
            color = LEVEL_COLORS_HEX[min(level - 1, len(LEVEL_COLORS_HEX) - 1)]
            level_labels = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
            label = level_labels.get(level, f"L{level}")
            ax.hist(scores_arr[mask], bins=bins, alpha=0.7, color=color, label=f"{label} (n={mask.sum()})")

    ax.set_xlabel("Risk Score")
    ax.set_ylabel("Entity Count")
    ax.set_title("Risk Score Distribution by Risk Level")
    ax.legend(loc="upper left")
    ax.grid(True, alpha=0.3)

    fig.tight_layout()
    save_path = _get_output_path(output_path or "score_distribution.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"评分分布图已保存: {save_path}")
    return fig


# ==================== WOE 分箱图 ====================


def plot_woe_bins(
    woe_bin_results: dict,
    top_n: int = 6,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制 WOE 分箱图（IV 最高的前 N 个特征）

    参数:
        woe_bin_results: {feature: WOEBinResult}
        top_n: 展示前 N 个特征
        output_path: 输出路径
    """
    # 按 IV 排序，取 top_n
    sorted_features = sorted(woe_bin_results.items(), key=lambda x: x[1].iv, reverse=True)[:top_n]

    if not sorted_features:
        logger.warning("无 WOE 分箱结果可绘制")
        return None

    n_cols = min(2, len(sorted_features))
    n_rows = (len(sorted_features) + n_cols - 1) // n_cols
    fig, axes = plt.subplots(n_rows, n_cols, figsize=(7 * n_cols, 5 * n_rows))
    if n_rows * n_cols == 1:
        axes = np.array([axes])
    axes = axes.flatten()

    for idx, (feat, bin_result) in enumerate(sorted_features):
        ax = axes[idx]
        bin_labels = [f"Bin{i + 1}" for i in range(len(bin_result.woe_values))]
        woe_vals = bin_result.woe_values

        colors = ["#4CAF50" if w >= 0 else "#F44336" for w in woe_vals]

        bars = ax.bar(range(len(woe_vals)), woe_vals, color=colors, alpha=0.8)
        ax.axhline(y=0, color="black", linewidth=0.5)
        ax.set_xticks(range(len(woe_vals)))
        ax.set_xticklabels(bin_labels, rotation=45, fontsize=8)
        ax.set_title(f"{feat}\nIV = {bin_result.iv:.4f} | {'Monotonic' if bin_result.monotonic else 'Non-monotonic'}")
        ax.set_ylabel("WOE")
        ax.grid(True, alpha=0.3)

        # 添加数值标注
        for bar, woe in zip(bars, woe_vals):
            ax.text(
                bar.get_x() + bar.get_width() / 2,
                bar.get_height() + (0.02 if woe >= 0 else -0.08),
                f"{woe:.2f}",
                ha="center",
                fontsize=8,
            )

    # 隐藏多余的子图
    for idx in range(len(sorted_features), len(axes)):
        axes[idx].set_visible(False)

    fig.suptitle("WOE Binning Analysis (Top Features by IV)", fontsize=16, y=1.01)
    fig.tight_layout()
    save_path = _get_output_path(output_path or "woe_bins.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"WOE分箱图已保存: {save_path}")
    return fig


# ==================== 特征系数柱状图 ====================


def plot_coefficients(
    coefficients: dict,
    p_values: dict | None = None,
    top_n: int = 15,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制特征系数柱状图（显著的用绿色，不显著的用灰色）

    参数:
        coefficients: {feature: coefficient}
        p_values: {feature: p_value}（可选）
        top_n: 展示前 N 个（按系数绝对值）
    """
    fig, ax = plt.subplots(figsize=(12, max(6, len(coefficients) * 0.4)))

    # 按系数绝对值排序
    sorted_items = sorted(coefficients.items(), key=lambda x: abs(x[1]), reverse=True)[:top_n]
    features = [item[0] for item in sorted_items]
    coefs = [item[1] for item in sorted_items]

    # 颜色：显著=蓝绿，不显著=灰
    colors = []
    for feat in features:
        if p_values and feat in p_values and p_values[feat] < 0.05:
            colors.append("#2196F3")
        else:
            colors.append("#9E9E9E")

    bars = ax.barh(range(len(features)), coefs, color=colors, alpha=0.85)
    ax.axvline(x=0, color="black", linewidth=0.8)
    ax.set_yticks(range(len(features)))
    ax.set_yticklabels(features)
    ax.invert_yaxis()  # 最重要在上
    ax.set_xlabel("Coefficient (log-odds)")
    ax.set_title("Feature Coefficients — Logistic Regression" + (" (blue = p<0.05)" if p_values else ""))

    # 数值标注
    for bar, coef in zip(bars, coefs):
        x_pos = bar.get_width() + (0.02 if coef >= 0 else -0.02)
        ax.text(
            x_pos,
            bar.get_y() + bar.get_height() / 2,
            f"{coef:.4f}",
            va="center",
            fontsize=9,
            ha="left" if coef >= 0 else "right",
        )

    ax.grid(True, alpha=0.3, axis="x")
    fig.tight_layout()
    save_path = _get_output_path(output_path or "coefficients.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"特征系数图已保存: {save_path}")
    return fig


# ==================== 混淆矩阵热力图 ====================


def plot_confusion_matrix(
    cm: dict,
    normalize: bool = True,
    output_path: str | None = None,
    output_dir: str | None = None,
) -> plt.Figure:
    """
    绘制混淆矩阵热力图

    参数:
        cm: {"tn": int, "fp": int, "fn": int, "tp": int}
        normalize: 是否归一化显示
    """
    import seaborn as sns

    cm_array = np.array(
        [
            [cm.get("tn", 0), cm.get("fp", 0)],
            [cm.get("fn", 0), cm.get("tp", 0)],
        ]
    )

    if normalize:
        cm_display = cm_array / cm_array.sum()
        fmt = ".2%"
        title_suffix = " (Normalized)"
    else:
        cm_display = cm_array
        fmt = "d"
        title_suffix = " (Count)"

    fig, ax = plt.subplots(figsize=(6, 5))

    labels = ["Normal (0)", "Risk (1)"]

    sns.heatmap(
        cm_display,
        annot=cm_array,
        fmt="d",
        cmap="Blues",
        xticklabels=labels,
        yticklabels=labels,
        ax=ax,
        cbar_kws={"label": "Proportion" if normalize else "Count"},
    )

    ax.set_xlabel("Predicted Label")
    ax.set_ylabel("True Label")
    ax.set_title(f"Confusion Matrix{title_suffix}")

    fig.tight_layout()
    save_path = _get_output_path(output_path or "confusion_matrix.png", output_dir)
    fig.savefig(save_path, bbox_inches="tight")
    plt.close(fig)
    logger.info(f"混淆矩阵已保存: {save_path}")
    return fig


# ==================== 全量可视化 ====================


def generate_all_charts(
    eval_result,  # EvaluationResult
    score_result,  # ScoreResult
    y_true: np.ndarray,
    y_prob: np.ndarray,
    optional_charts: dict | None = None,
) -> dict:
    """
    一键生成全部风控图表

    参数:
        eval_result: 模型评估结果
        score_result: 风险评分结果
        y_true: 真实标签
        y_prob: 预测概率
        optional_charts: 可选配置 {"output_dir":..., "woe_bin_results":..., "coefficients":..., "p_values":...}

    返回:
        dict: {chart_name: filepath}
    """
    # 解包可选配置
    opt = optional_charts or {}
    output_dir = opt.get("output_dir", "output")
    woe_bin_results = opt.get("woe_bin_results")
    coefficients = opt.get("coefficients")
    p_values = opt.get("p_values")
    os.makedirs(output_dir, exist_ok=True)
    outputs = {}

    # 1. ROC 曲线
    outputs["roc_curve"] = os.path.join(output_dir, "roc_curve.png")
    plot_roc_curve(
        eval_result.fpr,
        eval_result.tpr,
        eval_result.auc,
        thresholds=eval_result.thresholds_roc,
        output_path=outputs["roc_curve"],
    )

    # 2. KS 曲线
    outputs["ks_curve"] = os.path.join(output_dir, "ks_curve.png")
    plot_ks_curve(
        eval_result.ks_curve_data,
        eval_result.ks,
        eval_result.ks_threshold,
        output_path=outputs["ks_curve"],
    )

    # 3. 风险概率分布
    outputs["risk_distribution"] = os.path.join(output_dir, "risk_distribution.png")
    mask_risk = y_true == 1
    mask_normal = y_true == 0
    plot_risk_distribution(
        y_prob[mask_risk],
        y_prob[mask_normal],
        output_path=outputs["risk_distribution"],
    )

    # 4. 风险等级饼图
    outputs["risk_level_pie"] = os.path.join(output_dir, "risk_level_pie.png")
    plot_risk_level_pie(
        score_result.risk_levels,
        score_result.risk_level_labels,
        output_path=outputs["risk_level_pie"],
    )

    # 5. 评分分布
    outputs["score_distribution"] = os.path.join(output_dir, "score_distribution.png")
    plot_score_distribution(
        score_result.risk_scores,
        score_result.risk_levels,
        output_path=outputs["score_distribution"],
    )

    # 6. 混淆矩阵
    outputs["confusion_matrix"] = os.path.join(output_dir, "confusion_matrix.png")
    plot_confusion_matrix(
        eval_result.confusion_matrix,
        output_path=outputs["confusion_matrix"],
    )

    # 7. WOE 分箱图（如果有）
    if woe_bin_results:
        outputs["woe_bins"] = os.path.join(output_dir, "woe_bins.png")
        plot_woe_bins(woe_bin_results, output_path=outputs["woe_bins"])

    # 8. 特征系数图（如果有）
    if coefficients:
        outputs["coefficients"] = os.path.join(output_dir, "coefficients.png")
        plot_coefficients(coefficients, p_values, output_path=outputs["coefficients"])

    logger.info(f"全部图表已生成到目录: {output_dir}")
    return outputs
