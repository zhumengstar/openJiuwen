"""
SHAP 可解释性分析模块 (SHAP Explainability)
满足金融监管对模型可解释性的要求：
  - 全局特征重要性：SHAP summary + bar plot
  - 单债项解释：Waterfall 图展示每个特征对违约预测的贡献方向和大小
  - 依赖图：特征值与 SHAP 值的关系
"""

import logging
import os
from dataclasses import dataclass, field

import numpy as np

logger = logging.getLogger(__name__)


@dataclass
class ShapResult:
    """SHAP 分析完整结果 —— 满足金融监管对模型可解释性的要求。

    SHAP (SHapley Additive exPlanations) 基于合作博弈论中的 Shapley 值，
    将模型预测分解为各特征的贡献之和，回答"为什么这个债项的违约概率是 X%"。
    """

    # ── 全局特征重要性 ──
    feature_importance: dict = field(default_factory=dict)
    """全局特征重要性: {feature_name: mean_|SHAP|}，按 |SHAP| 均值降序排列。
    数值越大，该特征对模型预测的平均影响越大。
    例如: {"lgd_woe": 0.234, "issuer_rating_woe": 0.198, ...}
    表示 LGD 是影响违约预测的最重要特征，平均贡献 0.234 个 log-odds 单位。"""

    feature_names: list = field(default_factory=list)
    """特征名列表，与 SHAP 矩阵列顺序一致，用于索引和标签"""

    # ── SHAP 原始数据 ──
    shap_values_matrix: list | None = None
    """SHAP 值矩阵 (n_samples × n_features)，仅当样本数 ≤ 500 时填充。
    每个元素 shap_values[i,j] 表示第 j 个特征对第 i 个样本预测的贡献。
    shap > 0: 该特征推动预测向"违约"方向（增加风险）
    shap < 0: 该特征推动预测向"正常"方向（降低风险）"""

    base_value: float = 0.0
    """基值 E[f(x)]: 模型对所有样本的平均预测值（期望输出）。
    可以理解为"没有任何具体特征信息时"的基准风险水平。
    shap_values 各行之和 + base_value = 该样本的 log-odds 预测值。"""

    # ── 单债项解释 ──
    individual_explanations: list = field(default_factory=list)
    """单个高风险债项的详细 SHAP 解释列表，每项包含:
      - debt_id: 债项标识
      - default_probability: 违约概率
      - base_value: 基准值
      - top_contributions: 按 |SHAP| 降序排列的特征贡献列表 [{feature, shap_value, direction}]
      - predicted_value: base_value + sum(shap_values)
    用于生成 Waterfall 瀑布图，直观展示"哪些特征推高/拉低了风险"。"""

    chart_paths: dict = field(default_factory=dict)
    """生成的可视化图表路径: {"shap_summary": path, "shap_bar": path, "shap_waterfall": path}"""

    def to_dict(self) -> dict:
        return {
            "feature_importance": self.feature_importance,
            "feature_names": self.feature_names,
            "base_value": round(self.base_value, 4),
            "individual_explanations": self.individual_explanations,
            "chart_paths": self.chart_paths,
        }


def compute_shap_values(
    model,
    x_data: np.ndarray,
    feature_names: list,
    output_dir: str | None = None,
    explain_config: dict | None = None,
) -> ShapResult:
    """
    计算 SHAP 值，生成全局 + 单样本解释 —— 满足金融监管的模型可解释性要求。

    【SHAP 值核心概念】
    SHAP 将模型对某个样本的预测值分解为：基值 + 各特征贡献之和。
      - shap_value > 0: 该特征将预测推向"违约"方向（增加风险）
      - shap_value < 0: 该特征将预测推向"正常"方向（降低风险）
      - |shap_value| 越大: 该特征的贡献越大

    例如，某债务工具违约概率 25%，基值 15%：
      LGD=0.6      → SHAP = +0.06  (高违约损失率推高风险)
      利息覆盖率=1.2 → SHAP = -0.03  (低偿债能力推高风险...等等)
      担保覆盖率=0.8 → SHAP = -0.02  (高担保推低风险)

    【LinearExplainer vs KernelExplainer —— 两种解释器选择】
        LinearExplainer (首选):
          - 专为线性模型（Logistic/Linear Regression）设计
          - 利用线性系数 + 特征值直接计算 SHAP，O(n_features) 极快
          - 结果精确（无采样误差），适合债务评分卡模型
          - 局限：只能用于线性模型

        KernelExplainer (降级备选):
          - 模型无关（model-agnostic），通过采样 + 加权回归估计 SHAP
          - 适用于任何黑盒模型，但计算开销大（O(n_background × n_samples)）
          - 当 LinearExplainer 失败时自动降级使用
          - 降级时采样限制：背景样本 ≤ 100，解释样本 ≤ 500（性能考虑）

    【金融监管合规要点】
      - EC/CCAR 等压力测试要求模型预测结果可逐笔解释
      - SHAP 满足 15 U.S.C. 1681m(a) 不利行动通知的可解释性要求
      - 单债项 Waterfall 图可用于向监管和审计展示特征贡献

    参数:
        model: 已训练的 sklearn Logistic 回归模型（或其容器，通过 .model 属性访问）
        x_data: 特征矩阵 (n_samples × n_features)
        feature_names: 特征名列表
        output_dir: 图表输出目录（None 则不保存文件）
        explain_config: 可选配置 dict:
            - n_background (int): 背景样本数，默认 200。背景样本用于计算特征的期望值
            - max_display (int): 最多显示特征数，默认 20
            - top_n_debts (int): 单债项解释数，默认 10（选违约概率最高的前 N 个）
            - debt_ids (list): 债项 ID 列表，用于单债项报告标识
            - y_prob (np.ndarray): 预测违约概率，用于筛选高风险债项

    返回:
        ShapResult: 含全局重要性、SHAP 矩阵、单债项解释、图表路径
    """
    import shap

    cfg = explain_config or {}
    n_background = cfg.get("n_background", 200)
    max_display = cfg.get("max_display", 20)
    top_n_debts = cfg.get("top_n_debts", 10)
    debt_ids = cfg.get("debt_ids")
    y_prob = cfg.get("y_prob")

    logger.info("SHAP 分析开始: %s 样本, %s 特征", x_data.shape[0], x_data.shape[1])

    n_samples = x_data.shape[0]
    n_features = x_data.shape[1]

    # 获取 sklearn 模型对象（兼容 LogisticModelResult 包装类）
    if hasattr(model, "model"):
        sklearn_model = model.model
    else:
        sklearn_model = model

    # ---- Step 1: 选择背景样本 (Background Dataset) ----
    # 背景样本代表了特征取值的"参考分布"，用于将特征值相对于参考做边际贡献分解
    # 通常使用训练集或全量数据的随机子集（200个即可满足精度要求）
    bg_size = min(n_background, n_samples)
    if n_samples > bg_size:
        rng = np.random.RandomState(42)
        bg_indices = rng.choice(n_samples, size=bg_size, replace=False)
        background = x_data[bg_indices]
    else:
        background = x_data

    # ---- Step 2: 选择解释器并计算 SHAP 值 ----
    # 首选 LinearExplainer —— 利用 Logistic 回归的线性结构，快速精准
    try:
        explainer = shap.LinearExplainer(sklearn_model, background)
        shap_values = explainer.shap_values(x_data)

        # LinearExplainer 对于多分类返回 (n_samples, n_features, n_classes)
        # 二分类时返回的 shape 取决于 shap 版本，统一归一化处理
        if shap_values.ndim == 3:
            # 多分类 → 取正类（index=1，即违约类）的 SHAP 值
            shap_values = shap_values[:, :, 1]
        expected_value = explainer.expected_value
        if isinstance(expected_value, np.ndarray):
            expected_value = float(expected_value[1]) if len(expected_value) > 1 else float(expected_value[0])
        else:
            expected_value = float(expected_value)

    except Exception as exc:
        # LinearExplainer 失败时降级为 KernelExplainer（模型无关，但更慢）
        logger.warning("LinearExplainer 失败 (%s)，降级使用 KernelExplainer", exc)
        explainer = shap.KernelExplainer(
            sklearn_model.predict_proba,
            background[: min(100, bg_size)],
        )
        # KernelExplainer 性能有限，限制解释样本数
        shap_values = explainer.shap_values(x_data[: min(500, n_samples)])

        if isinstance(shap_values, list):
            shap_values = np.array(shap_values[1])  # 取正类的 SHAP
        expected_value = explainer.expected_value
        if isinstance(expected_value, list):
            expected_value = expected_value[1]
        expected_value = float(expected_value)

    logger.info("SHAP 值计算完成: 矩阵形状 %s", shap_values.shape)

    # ---- Step 3: 全局特征重要性 ----
    # 计算每个特征在所有样本上的 |SHAP| 均值 → 全局重要性
    # |SHAP| 越大，该特征对模型预测的平均影响越大
    mean_abs_shap = np.abs(shap_values).mean(axis=0)
    sorted_idx = np.argsort(mean_abs_shap)[::-1]  # 降序排列：最重要特征在前
    feature_importance = {}
    for idx in sorted_idx:
        if idx < len(feature_names):
            name = feature_names[idx]
            feature_importance[name] = round(float(mean_abs_shap[idx]), 6)

    # ---- Step 4: 单债项解释（高风险债项 Waterfall 分析）----
    # 为违约概率最高的前 top_n_debts 个债项生成逐特征贡献分析
    # 每条解释回答："这个债的 X% 违约概率是如何由各个特征贡献/抵消的"
    individual_explanations = []
    if y_prob is not None and debt_ids is not None:
        # 按违约概率降序排列，选风险最高的债项进行详细解释
        risk_order = np.argsort(y_prob)[::-1]
        selected = risk_order[: min(top_n_debts, n_samples)]

        for rank, sample_idx in enumerate(selected):
            debt_id = debt_ids[sample_idx] if sample_idx < len(debt_ids) else f"DBT_{sample_idx}"
            prob = float(y_prob[sample_idx])

            # 逐特征提取 SHAP 贡献，标记方向
            contributions = []
            for feat_idx in range(min(n_features, shap_values.shape[1])):
                feat_name = feature_names[feat_idx] if feat_idx < len(feature_names) else f"F{feat_idx}"
                shap_val = float(shap_values[sample_idx, feat_idx])
                contributions.append(
                    {
                        "feature": feat_name,
                        "shap_value": round(shap_val, 6),
                        # direction 用于前端红/绿色标注：
                        #   increases_risk → 红色/暖色（推高风险）
                        #   decreases_risk → 绿色/冷色（降低风险）
                        "direction": "increases_risk" if shap_val > 0 else "decreases_risk",
                    }
                )

            # 按 |SHAP| 降序排列 → 最重要的贡献排在前面（Waterfall 从上到下）
            contributions.sort(key=lambda c: abs(c["shap_value"]), reverse=True)

            # 过滤掉接近于零的贡献（< 1e-8 即视为噪声）
            contributions = [c for c in contributions if abs(c["shap_value"]) > 1e-8]

            # predicted_value = base_value + Σ(shap_values)
            # 验证：predicted_value 应接近 logit(default_probability)
            individual_explanations.append(
                {
                    "rank": rank + 1,
                    "debt_id": debt_id,
                    "default_probability": round(prob, 4),
                    "base_value": round(float(expected_value), 4),
                    "predicted_value": round(float(expected_value) + sum(c["shap_value"] for c in contributions), 4),
                    "top_contributions": contributions[:max_display],
                }
            )

    # ---- Step 5: 图表生成 ----
    chart_paths = {}
    if output_dir is not None:
        os.makedirs(output_dir, exist_ok=True)
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt

        try:
            # Summary bar plot
            fig, ax = plt.subplots(figsize=(10, max(6, min(n_features, max_display) * 0.4)))
            shap.summary_plot(
                shap_values,
                x_data,
                feature_names=feature_names,
                max_display=max_display,
                show=False,
            )
            bar_path = os.path.join(output_dir, "shap_summary.png")
            fig.savefig(bar_path, bbox_inches="tight", dpi=120)
            plt.close(fig)
            chart_paths["shap_summary"] = bar_path
            logger.info("SHAP summary 图已保存: %s", bar_path)

            # Bar plot — 全局特征重要性
            fig2, ax2 = plt.subplots(figsize=(10, max(6, min(n_features, max_display) * 0.35)))
            shap.summary_plot(
                shap_values,
                x_data,
                feature_names=feature_names,
                plot_type="bar",
                max_display=max_display,
                show=False,
            )
            bar2_path = os.path.join(output_dir, "shap_bar.png")
            fig2.savefig(bar2_path, bbox_inches="tight", dpi=120)
            plt.close(fig2)
            chart_paths["shap_bar"] = bar2_path

            # Waterfall — 最高风险债项
            if n_samples > 0:
                top_risk_idx = np.argmax(y_prob) if y_prob is not None else 0
                fig3, ax3 = plt.subplots(figsize=(10, max(6, min(n_features, max_display) * 0.35)))
                shap.waterfall_plot(
                    shap.Explanation(
                        values=shap_values[top_risk_idx],
                        base_values=expected_value,
                        data=x_data[top_risk_idx],
                        feature_names=feature_names,
                    ),
                    max_display=max_display,
                    show=False,
                )
                wf_path = os.path.join(output_dir, "shap_waterfall.png")
                fig3.savefig(wf_path, bbox_inches="tight", dpi=120)
                plt.close(fig3)
                chart_paths["shap_waterfall"] = wf_path
                logger.info("SHAP waterfall 图已保存: %s", wf_path)

        except Exception as exc:
            logger.warning("SHAP 图表生成部分失败: %s", exc)

    # ---- Step 6: 汇总 ----
    result = ShapResult(
        feature_importance=feature_importance,
        feature_names=feature_names,
        shap_values_matrix=shap_values.tolist() if n_samples <= 500 else None,
        base_value=float(expected_value),
        individual_explanations=individual_explanations,
        chart_paths=chart_paths,
    )

    logger.info(
        "SHAP 分析完成: %s 个特征重要性, %s 个单债项解释, %s 个图表",
        len(feature_importance),
        len(individual_explanations),
        len(chart_paths),
    )
    return result


def explain_single_debt(
    model,
    x_single: np.ndarray,
    feature_names: list,
    debt_id: str = "UNKNOWN",
    background: np.ndarray | None = None,
) -> dict:
    """
    对单只债项生成 SHAP 解释（用于 API 实时查询/前端交互）。

    【使用场景】
        - 信贷审批人员查询某只债项的违约驱动因素
        - 前端展示"违约概率 25% 的原因分析"Waterfall 图
        - 监管审计中解释单笔大额敞口的风险评估依据

    【SHAP 值的业务解读示例】
        假设某债项预测违约概率 25%，基值（全量平均概率）15%：
          SHAP 贡献:
            issuer_rating_woe    +0.08  (发行人评级较差 → 推高违约风险)
            lgd_woe             +0.05  (违约损失率偏高 → 推高违约风险)
            interest_coverage   -0.04  (利息覆盖率尚可 → 降低违约风险)
            collateral_coverage -0.01  (有部分担保 → 微弱降低风险)
          总和: base_value(15%) + ΣSHAP → 25% 违约概率

    【实现流程】
        1. 构建背景样本（无背景数据时用 x_single 复制，近似"仅自身信息"贡献）
        2. 使用 LinearExplainer 计算 SHAP（线性模型无采样误差）
        3. 解析每个特征的 SHAP 值并标注方向
        4. 按贡献大小排序，过滤零贡献，返回结构化解释字典

    参数:
        model: 已训练模型（或 LogisticModelResult 容器）
        x_single: 单样本特征 (1 × n_features 或 (n_features,))
        feature_names: 特征名列表
        debt_id: 债项标识（如 "DEBT_000042"）
        background: 背景数据矩阵（可选，用于更准确的计算特征期望值。
            不传则用 x_single 复制 100 份作为背景，解释为"仅基于自身"的贡献）

    返回:
        单债项解释字典:
        {
            "debt_id": str,
            "base_value": float,              # 基准预测值
            "predicted_value": float,          # 完整预测值 = base + ΣSHAP
            "contributions": [
                {
                    "feature": str,            # 特征名
                    "feature_value": float,    # 该债项在该特征上的取值
                    "shap_value": float,       # SHAP 贡献值
                    "direction": "increases_risk" | "decreases_risk"
                },
                ...  # 按 |shap_value| 降序排列
            ]
        }
    """
    import shap

    if hasattr(model, "model"):
        sklearn_model = model.model
    else:
        sklearn_model = model

    # 确保输入为 2D (1, n_features)
    if x_single.ndim == 1:
        x_single = x_single.reshape(1, -1)

    # ── 构建背景数据 ──
    # 背景样本定义了"特征期望值"的参考分布
    # 无外部背景时，复制自身 100 份作为背景（近似"仅自身信息"解释）
    bg_size = 200
    if background is None:
        bg_data = np.tile(x_single, (min(bg_size, 100), 1))
    else:
        bg_samples = min(bg_size, background.shape[0])
        rng = np.random.RandomState(42)
        indices = rng.choice(background.shape[0], size=bg_samples, replace=False)
        bg_data = background[indices]

    # 使用 LinearExplainer —— 对 Logistic 回归精确且快速（单样本毫秒级）
    explainer = shap.LinearExplainer(sklearn_model, bg_data)
    shap_vals = explainer.shap_values(x_single)

    # 统一处理不同 shape 的输出
    if shap_vals.ndim == 3:
        shap_vals = shap_vals[0, :, 1]  # 多分类 → 取违约类
    elif shap_vals.ndim == 2:
        shap_vals = shap_vals[0, :]  # 二分类 → 取第一个样本

    # 基值（期望值）
    expected = explainer.expected_value
    if isinstance(expected, np.ndarray):
        expected = float(expected[1]) if len(expected) > 1 else float(expected[0])
    else:
        expected = float(expected)

    # ── 构建特征贡献列表 ──
    contributions = []
    for idx in range(min(len(feature_names), len(shap_vals))):
        val = float(shap_vals[idx])
        contributions.append(
            {
                "feature": feature_names[idx],
                "feature_value": float(x_single[0, idx]) if idx < x_single.shape[1] else None,
                "shap_value": round(val, 6),
                # shap > 0: 该特征推高违约风险；shap < 0: 该特征压低违约风险
                "direction": "increases_risk" if val > 0 else "decreases_risk",
            }
        )

    # 按贡献绝对值降序排列 → 最重要的特征排在最前面
    contributions.sort(key=lambda c: abs(c["shap_value"]), reverse=True)
    # 过滤接近零的噪声贡献
    contributions = [c for c in contributions if abs(c["shap_value"]) > 1e-8]

    return {
        "debt_id": debt_id,
        "base_value": round(expected, 4),
        "predicted_value": round(expected + sum(c["shap_value"] for c in contributions), 4),
        "contributions": contributions,
    }
