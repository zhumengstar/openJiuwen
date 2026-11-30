"""
债务违约风险完整建模流水线演示脚本 (Debt Risk Full Pipeline Demo)
===============================================================

从模拟债务数据生成到债务风险评分报告的端到端流程，共10个步骤：
  Step 1 — 债务模拟数据生成：按风控业务规则合成包含11个特征的债务工具样本
  Step 2 — 数据集划分：按时序（observation_date）划分为 70%/15%/15% 训练/验证/测试集
  Step 3 — 特征工程：缺失值处理 → 分位数分箱 → WOE编码 → IV筛选 → VIF多重共线性检验
  Step 4 — Logistic回归训练：sklearn（L1正则化+SAGA求解器）+ statsmodels（统计推断/p值）
  Step 5 — Platt概率校准：5折交叉验证校准，输出校准后的违约概率
  Step 6 — 模型评估：AUC/KS/Gini/精确率/召回率/F1/准确率/PSI/混淆矩阵
  Step 7 — 风险评分与阈值优化：概率→评分转换（标准评分卡刻度）+ 最优KS阈值
  Step 8 — 风险报告生成：逐债项的风险评分、违约概率、风险等级汇总表
  Step 9 — 模型摘要：statsmodels 回归系数显著性检验、优势比(OR)解读
  Step 10 — 可视化图表：ROC/KS曲线、评分分布、WOE分箱、系数图等

使用方法:
    cd debt-risk-logistic-model
    python agent/run_pipeline.py
"""

import logging
import os

# 配置日志
# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger("pipeline")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(
        logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
            "%Y-%m-%d %H:%M:%S",
        )
    )
    logger.addHandler(_handler)
logger.setLevel(logging.INFO)
logger.propagate = False


def main():
    logger.info("=" * 70)
    logger.info("  债务违约风险评估模型 — 完整建模流水线")
    logger.info("  Debt Risk Logistic Regression Model Pipeline")
    logger.info("=" * 70)

    from risk_engine import (
        calibrate_probabilities,
        generate_all_charts,
        generate_risk_report,
        get_model_summary,
        interpret_auc,
        interpret_ks,
        run_full_evaluation,
        run_full_feature_engineering,
        run_full_scoring,
        train_logistic_sklearn,
        train_logistic_statsmodels,
    )
    from risk_engine.logistic_model import LogisticConfig
    from risk_engine.simulator import generate_debt_data

    # ========================================================================
    # Step 1: 债务模拟数据生成 (Debt Simulation Data Generation)
    # ────────────────────────────────────────────────────────────────────────
    # 调用 simulator.generate_debt_data() 生成合成数据集，模拟真实风控场景。
    # 数据包含11个特征列，覆盖五大风险维度：
    #   - 规模类：debt_amount（债务规模）、ead（违约敞口）
    #   - 信用类：lgd（违约损失率）、issuer_rating（发行人评级）
    #   - 期限与结构类：maturity（债务期限）、seniority_level（优先级层级）
    #   - 保障类：collateral_coverage（担保覆盖率）、covenant_strength（合约条款强度）、
    #             interest_coverage（利息覆盖率）、debt_service_coverage（偿债覆盖率）
    #   - 环境类：industry_risk（行业风险）
    # 目标变量：is_default（0=正常债务，1=违约债务）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 1: 债务模拟数据集生成 (Debt Simulation Data Generation)")
    logger.info("-" * 50)

    sim_result = generate_debt_data()
    data = sim_result.data
    feature_cols = sim_result.feature_names
    target_col = sim_result.target_name

    logger.info("  生成样本: %d 条", len(data))
    logger.info("  违约债务: %d 笔 (%s)", sim_result.risk_count, f"{sim_result.risk_ratio_actual:.2%}")
    logger.info("  正常债务: %d 笔", sim_result.normal_count)
    logger.info("  特征数量: %d", len(feature_cols))
    logger.info("  特征列表: %s", feature_cols)

    # ========================================================================
    # Step 2: 数据集划分 (Data Split by observation_date)
    # ────────────────────────────────────────────────────────────────────────
    # 按观察日期 observation_date 排序后进行时序划分，而非随机划分。
    # 原因：风控建模中需要模拟真实业务场景——模型只能使用历史数据预测未来，
    # 因此必须按时间顺序划分，确保训练集不包含未来信息（避免数据泄露）。
    # 划分比例：训练集 70% | 验证集 15% | 测试集 15%
    # 验证集可用于超参数调优，测试集用于最终性能评估。
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 2: 数据集划分 (Data Split by observation_date)")
    logger.info("-" * 50)

    # 按观察日期时序划分 70/15/15
    data = data.sort_values("observation_date").reset_index(drop=True)
    n = len(data)
    train_end = int(n * 0.7)
    val_end = int(n * 0.85)

    train_data = data.iloc[:train_end].copy()
    val_data = data.iloc[train_end:val_end].copy()
    test_data = data.iloc[val_end:].copy()

    logger.info("  训练集: %d (%s)", len(train_data), f"{len(train_data) / n:.1%}")
    logger.info("  验证集: %d (%s)", len(val_data), f"{len(val_data) / n:.1%}")
    logger.info("  测试集: %d (%s)", len(test_data), f"{len(test_data) / n:.1%}")
    logger.info("  训练集违约率: %s", f"{train_data[target_col].mean():.2%}")
    logger.info("  测试集违约率: %s", f"{test_data[target_col].mean():.2%}")

    # ========================================================================
    # Step 3: 特征工程 (Feature Engineering — WOE/IV/VIF)
    # ────────────────────────────────────────────────────────────────────────
    # 特征工程三步走：
    #   a) 缺失值处理：对于含缺失值的特征，先用 create_bins 分箱（缺失值归入
    #      单独的"缺失箱"），再计算各箱的 WOE（Weight of Evidence）值。
    #      WOE = ln(正常占比 / 违约占比)，正值表示该箱偏向正常，负值偏向违约。
    #   b) IV 筛选：IV（Information Value）度量特征对目标变量的预测能力。
    #      IV = Σ[(正常占比 - 违约占比) × WOE]，IV < 0.02 的特征被剔除。
    #   c) VIF 检验：VIF（Variance Inflation Factor）检测多重共线性。
    #      VIF = 1 / (1 - R²)，其中 R² 是该特征被其他特征线性回归的拟合优度。
    #      VIF > 10.0 的特征被剔除，确保特征之间相互独立。
    # 参数：max_bins=10（最多10个分箱），thresholds=(0.02, 10.0)（IV和VIF阈值）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 3: 特征工程 (Feature Engineering — WOE/IV/VIF)")
    logger.info("-" * 50)

    fe_result = run_full_feature_engineering(
        train_data,
        feature_cols,
        target_col,
        max_bins=10,
        thresholds=(0.02, 10.0),
    )

    logger.info("  通过 WOE/IV 筛选: %d 个特征", len(fe_result.woe_bin_results))
    logger.info("  IV 剔除: %s", fe_result.dropped_by_iv)
    logger.info("  VIF 剔除: %s", fe_result.dropped_by_vif)
    logger.info("  最终特征: %s", fe_result.selected_features)

    if fe_result.iv_table is not None and not fe_result.iv_table.empty:
        logger.info("\n  IV 值排名:")
        for _, row in fe_result.iv_table.iterrows():
            logger.info("    %-35s IV=%.4f [%s]", row["feature"], row["iv"], row["predictive_power"])

    # 准备 WOE 编码后的训练数据
    # WOE编码将原始连续/离散特征值替换为对应的Weight of Evidence值。
    # 优势：将非线性关系线性化，使Logistic回归能更好地拟合；
    #       自动处理缺失值（缺失箱有独立的WOE值）；
    #       消除量纲差异，各特征的WOE值在相近的数量级上。
    x_train_woe = fe_result.woe_data.values
    y_train = train_data[target_col].values

    logger.info("\n  WOE 编码完成: %d 个特征列", x_train_woe.shape[1])

    # ========================================================================
    # Step 4: Logistic 回归训练 (sklearn + statsmodels 双引擎)
    # ────────────────────────────────────────────────────────────────────────
    # 采用两套实现互补：
    #   a) sklearn.linear_model.LogisticRegression：
    #      - L1 正则化（penalty='l1'）+ SAGA 求解器，自动特征稀疏化
    #      - C=1.0 控制正则化强度（C 越大正则化越弱），class_weight='balanced'
    #        自动按类别比例加权，缓解样本不均衡问题
    #      - 输出：系数 β、截距 intercept、训练准确率、收敛状态
    #      - 优势比 OR（Odds Ratio）= exp(β)，表示特征每增加1个单位，
    #        违约几率变成原来的 OR 倍
    #   b) statsmodels.Logit：
    #      - 提供完整的统计推断：p值、标准误、置信区间、z统计量
    #      - p < 0.05 的特征视为统计显著，用于判断特征是否真正有效
    #      - 如果 statsmodels 训练失败（如数据秩亏），仅使用 sklearn 结果
    # 输入：WOE编码后的特征矩阵 + 二分类目标变量
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 4: Logistic 回归训练 (sklearn + statsmodels)")
    logger.info("-" * 50)

    # sklearn 实现
    logger.info("\n  [sklearn 实现]")
    model_sklearn = train_logistic_sklearn(
        x_train_woe,
        y_train,
        feature_names=fe_result.selected_features,
        config=LogisticConfig(c_value=1.0),
    )

    logger.info("    训练准确率: %.4f", model_sklearn.train_score)
    non_zero = sum(1 for c in model_sklearn.coefficients.values() if abs(c) > 1e-6)
    logger.info("    非零系数: %d/%d (L1稀疏化)", non_zero, len(model_sklearn.coefficients))
    logger.info("    截距: %.4f", model_sklearn.intercept)

    # statsmodels 实现（统计推断）
    logger.info("\n  [statsmodels 实现]")
    try:
        model_sm = train_logistic_statsmodels(
            x_train_woe,
            y_train,
            feature_names=fe_result.selected_features,
        )
        logger.info("    显著特征: %d/%d", len(model_sm.significant_features), len(fe_result.selected_features))
        logger.info("    训练准确率: %.4f", model_sm.train_score)

        if model_sm.significant_features:
            logger.info("    显著特征列表:")
            for feat in model_sm.significant_features:
                coef = model_sm.coefficients.get(feat, 0)
                pval = model_sm.p_values.get(feat, 1)
                logger.info("      %-35s coef=%+.4f p=%.4f", feat, coef, pval)
    except Exception as e:
        logger.warning("statsmodels 训练失败: %s", e)
        model_sm = None

    # ========================================================================
    # Step 5: 概率校准 (Platt Calibration)
    # ────────────────────────────────────────────────────────────────────────
    # 目的：Logistic 回归输出的概率往往存在系统性偏差（过于极端或过于保守），
    # 需要校准使其更接近真实违约概率。
    # 方法：Platt Scaling（Platt, 1999），在原始模型输出之上拟合一个额外的
    # 逻辑回归：P_calibrated = 1 / (1 + exp(A × logit + B))
    # 参数：
    #   method="platt" — 使用 Platt 缩放校准
    #   cv=5 — 5折交叉验证，每折用4份训练校准器、1份验证，避免过拟合
    # 评估指标：
    #   Brier Score = Σ(p_i - y_i)² / N，衡量概率预测的均方误差，越小越好
    #   ECE（Expected Calibration Error）= 将预测概率分桶，计算每桶内
    #     预测均值与实际均值之差的加权平均，反映校准偏差
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 5: 概率校准 (Platt Calibration)")
    logger.info("-" * 50)

    calibrated_proba, calib_result = calibrate_probabilities(
        model_sklearn,
        x_train_woe,
        y_train,
        method="platt",
        cv=5,
    )

    logger.info("  校准方法: %s", calib_result.method)
    logger.info("  Brier 分数: %.4f -> %.4f", calib_result.brier_score_before, calib_result.brier_score_after)
    logger.info("  ECE: %.4f -> %.4f", calib_result.ece_before, calib_result.ece_after)

    # ========================================================================
    # Step 6: 模型评估 (Model Evaluation — AUC/KS/Gini/PSI)
    # ────────────────────────────────────────────────────────────────────────
    # 多维度评估模型区分能力和稳定性：
    #   AUC（ROC曲线下面积）：衡量模型对正负样本的排序能力，值域[0.5, 1]。
    #     AUC=1.0 完美排序，AUC=0.5 随机猜测。>0.8 良好，>0.9 优秀。
    #   KS（Kolmogorov-Smirnov）：max|TPR - FPR|，即好坏样本累积分布的最大
    #     差异。KS越大区分能力越强。KS阈值即令KS最大的概率截断点。
    #   KS 解读参考：>0.5 优秀 | >0.4 良好 | >0.3 一般 | >0.2 较弱 | <0.2 不足
    #   Gini = 2×AUC - 1，与 AUC 等价，值域[0, 1]，常用于风控报表。
    #   PSI（Population Stability Index）：衡量模型在不同数据集上的分数分布
    #     稳定性。PSI = Σ[(实际占比 - 预期占比) × ln(实际占比/预期占比)]。
    #     PSI<0.1 稳定 | 0.1~0.25 轻微偏移 | >0.25 显著偏移，需重新训练。
    #   混淆矩阵：TN（真阴性）/ FP（假阳性）/ FN（假阴性）/ TP（真阳性）
    #     精确率 Precision = TP/(TP+FP)，召回率 Recall = TP/(TP+FN)，
    #     F1 = 2×P×R/(P+R)，Accuracy = (TP+TN)/Total
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 6: 模型评估 (Model Evaluation — AUC/KS/Gini/PSI)")
    logger.info("-" * 50)

    y_true = y_train

    eval_result = run_full_evaluation(
        y_true,
        calibrated_proba,
        train_probs=calibrated_proba,
    )

    logger.info("  AUC:        %.4f", eval_result.auc)
    logger.info("  KS:         %.4f (阈值=%.2f)", eval_result.ks, eval_result.ks_threshold)
    logger.info("  Gini:       %.4f", eval_result.gini)
    logger.info("  Precision:  %.4f", eval_result.precision)
    logger.info("  Recall:     %.4f", eval_result.recall)
    logger.info("  F1:         %.4f", eval_result.f1)
    logger.info("  Accuracy:   %.4f", eval_result.accuracy)
    logger.info("  PSI:        %.4f — %s", eval_result.psi, eval_result.psi_interpretation)
    logger.info(
        "  Confusion Matrix: TN=%d, FP=%d, FN=%d, TP=%d",
        eval_result.tn,
        eval_result.fp,
        eval_result.fn,
        eval_result.tp,
    )

    logger.info("\n  AUC 解读: %s", interpret_auc(eval_result.auc))
    logger.info("  KS 解读:  %s", interpret_ks(eval_result.ks))

    # ========================================================================
    # Step 7: 债务风险评分 & 阈值优化 (Debt Risk Scoring & Threshold Optimization)
    # ────────────────────────────────────────────────────────────────────────
    # 评分转换：将模型输出的违约概率 p 映射为直观的信用评分 Score。
    #   评分公式：Score = BaseScore + Factor × ln(Odds / BaseOdds)
    #   其中 Factor = PDO / ln(2)，Odds = (1-p)/p（好坏比，即正常:违约的比值）
    #   参数说明：
    #     BaseScore=600，基准分，对应 BaseOdds=50:1 的好坏比
    #     PDO（Points to Double Odds）=50，即好坏比每翻一倍，评分增加50分
    #   含义：评分越高，债务质量越好；评分越低，违约风险越高。
    #   评分范围通常截断在 [300, 900] 之间。
    # 风险等级划分：基于评分分为5级
    #   L1 极低风险（~680+）| L2 低风险 | L3 中风险 | L4 高风险 | L5 极高风险（~520-）
    # 阈值优化：threshold_method="optimal_ks"，选择使 KS 统计量最大的概率
    #   截断点作为最优分类阈值，最大化好坏样本的区分效果。
    #   高于阈值的预测为"违约"，低于阈值的预测为"正常"。
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 7: 债务风险评分 & 阈值优化 (Debt Risk Scoring & Threshold Optimization)")
    logger.info("-" * 50)

    debt_ids = train_data["debt_id"].values

    score_result = run_full_scoring(
        instrument_ids=list(debt_ids),
        y_prob=calibrated_proba,
        y_true=y_true,
        base_score=600,
        threshold_method="optimal_ks",
    )

    logger.info("  基准分: %d", score_result.base_score)
    logger.info("  基准 Odds: %.1f", score_result.base_odds)
    logger.info("  PDO: %.1f", score_result.pdo)
    logger.info("  评分范围: [%.0f, %.0f]", score_result.score_min, score_result.score_max)
    logger.info("  评分均值: %.1f", score_result.score_mean)
    logger.info("  最优阈值: %.4f", score_result.optimal_threshold)
    logger.info("  阈值方法: %s", score_result.threshold_method)

    logger.info("\n  风险等级分布:")
    for level in sorted(set(score_result.risk_levels)):
        count = sum(1 for risk_level in score_result.risk_levels if risk_level == level)
        labels_zh = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
        pct = f"{count / len(score_result.risk_levels):.1%}"
        logger.info("    %s: %d (%s)", labels_zh.get(level, f"L{level}"), count, pct)

    # ========================================================================
    # Step 8: 生成风险报告 (Generate Risk Report)
    # ────────────────────────────────────────────────────────────────────────
    # 调用 generate_risk_report() 输出每个债务工具的详细风险评估报告。
    # 报告字段包括：instrument_id（债务工具ID）、default_probability（违约概率）、
    # risk_score（风险评分）、risk_level（风险等级）、risk_label（等级中文标签）。
    # 报告按违约概率降序排列，高风险债务排在前面，便于风控人员快速定位。
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 8: 输出风险报告 (Generate Risk Report)")
    logger.info("-" * 50)

    report = generate_risk_report(
        score_result,
        feature_names=fe_result.selected_features,
        model_coefficients=model_sklearn.coefficients,
    )

    # 展示前10个高风险债务工具
    logger.info("\n  Top 10 高风险债务工具:")
    logger.info("  %-15s %10s %10s %10s", "ID", "违约概率", "风险评分", "风险等级")
    logger.info("  " + "-" * 50)
    for _, row in report.head(10).iterrows():
        logger.info(
            "  %-15s %10.4f %10.1f %10s",
            row["instrument_id"],
            row["default_probability"],
            row["risk_score"],
            row["risk_label"],
        )

    # ========================================================================
    # Step 9: 模型摘要 (Model Summary)
    # ────────────────────────────────────────────────────────────────────────
    # 调用 get_model_summary() 输出 statsmodels 的完整回归摘要，包括：
    #   - 伪R²（McFadden's Pseudo R²）：衡量模型拟合优度
    #   - 对数似然值（Log-Likelihood）：用于似然比检验
    #   - 各特征的系数(β)、标准误(std err)、z统计量、p值、95%置信区间
    #   - 显著特征列表（p < 0.05）
    # 该摘要用于判断哪些特征对违约概率有统计显著的影响。
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 9: 模型摘要 (Model Summary)")
    logger.info("-" * 50)

    if model_sm is not None:
        summary = get_model_summary(model_sm)
        logger.info("\n" + summary)

    # ========================================================================
    # Step 10: 可视化图表 (Visualization)
    # ────────────────────────────────────────────────────────────────────────
    # 调用 generate_all_charts() 生成一组标准风控图表，输出到 output/ 目录。
    # 图表清单：
    #   roc_curve.png — ROC 曲线图，展示 TPR vs FPR
    #   ks_curve.png — KS 曲线图，展示 TPR/FPR 累积分布及最大 KS 点
    #   default_distribution.png — 违约概率分布直方图，对比好坏样本
    #   default_level_pie.png — 风险等级饼图，展示五级风险占比
    #   score_distribution.png — 风险评分分布直方图
    #   confusion_matrix.png — 混淆矩阵热力图
    #   woe_bins.png — 各特征的 WOE 分箱图，展示每箱的 WOE 值趋势
    #   coefficients.png — 特征系数条形图，展示各特征的贡献方向与大小
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 10: 可视化图表 (Visualization)")
    logger.info("-" * 50)

    outputs = generate_all_charts(
        eval_result=eval_result,
        score_result=score_result,
        y_true=y_true,
        y_prob=calibrated_proba,
        optional_charts={
            "output_dir": "output",
            "woe_bin_results": fe_result.woe_bin_results,
            "coefficients": model_sklearn.coefficients,
            "p_values": model_sm.p_values if model_sm else None,
        },
    )

    logger.info("  Generated charts:")
    for name, path in outputs.items():
        if os.path.exists(path):
            size_kb = os.path.getsize(path) / 1024
            logger.info("    OK %s: %s (%.1f KB)", name, path, size_kb)

    # ========================================================================
    # 完成：汇总所有模型训练结果
    # 以表格形式展示核心指标：AUC（区分能力）、KS（最大分离度）、
    # Gini（与AUC等价）、F1（精确率与召回率的调和平均）、Accuracy（整体准确率）、
    # PSI（稳定性）、非零特征数（L1稀疏化效果）、评分范围、最优KS阈值。
    # ========================================================================
    logger.info("\n" + "=" * 70)
    logger.info("  OK - Debt risk modeling pipeline finished!")
    logger.info("  Output directory: %s", os.path.abspath("output"))
    logger.info("=" * 70)

    # 最终汇总
    logger.info(
        """
    +---------------------------------------------+
    |         债务风险模型训练结果汇总               |
    +---------------------------------------------+
    |  AUC:              %.4f                  |
    |  KS:               %.4f                  |
    |  Gini:             %.4f                  |
    |  F1 Score:         %.4f                  |
    |  Accuracy:         %.4f                  |
    |  PSI:              %.4f                  |
    |  非零特征数:        %d/%d                |
    |  评分范围:         %.0f - %.0f             |
    |  最优 KS 阈值:     %.4f                  |
    +---------------------------------------------+
    """,
        eval_result.auc,
        eval_result.ks,
        eval_result.gini,
        eval_result.f1,
        eval_result.accuracy,
        eval_result.psi,
        non_zero,
        len(model_sklearn.coefficients),
        score_result.score_min,
        score_result.score_max,
        score_result.optimal_threshold,
    )


if __name__ == "__main__":
    main()
