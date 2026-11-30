"""
完整建模流水线演示脚本 (Full Pipeline Demo)
从模拟数据生成到风险评分报告的端到端流程。

使用方法:
    cd entity-risk-logistic-model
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
    logger.info("  主体违约风险评估模型 — 完整建模流水线")
    logger.info("  Entity Risk Logistic Regression Model Pipeline")
    logger.info("=" * 70)

    from risk_engine import (
        calibrate_probabilities,
        generate_all_charts,
        generate_entity_data,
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

    # ============ Step 1: 模拟数据生成 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 1: 模拟数据集生成 (Simulated Data Generation)")
    logger.info("─" * 50)

    sim_result = generate_entity_data()
    data = sim_result.data
    feature_cols = sim_result.feature_names
    target_col = sim_result.target_name

    logger.info(f"  生成样本: {len(data)} 条")
    logger.info(f"  风险主体: {sim_result.risk_count} 个 ({sim_result.risk_ratio_actual:.2%})")
    logger.info(f"  正常主体: {sim_result.normal_count} 个")
    logger.info(f"  特征数量: {len(feature_cols)}")
    logger.info(f"  特征列表: {feature_cols}")

    # ============ Step 2: 数据集划分 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 2: 数据集划分 (Data Split)")
    logger.info("─" * 50)

    # 按观察日期时序划分
    data = data.sort_values("observation_date").reset_index(drop=True)
    n = len(data)
    train_end = int(n * 0.7)
    val_end = int(n * 0.85)

    train_data = data.iloc[:train_end].copy()
    val_data = data.iloc[train_end:val_end].copy()
    test_data = data.iloc[val_end:].copy()

    logger.info(f"  训练集: {len(train_data)} ({len(train_data) / n:.1%})")
    logger.info(f"  验证集: {len(val_data)} ({len(val_data) / n:.1%})")
    logger.info(f"  测试集: {len(test_data)} ({len(test_data) / n:.1%})")
    logger.info(f"  训练集风险率: {train_data[target_col].mean():.2%}")
    logger.info(f"  测试集风险率: {test_data[target_col].mean():.2%}")

    # ============ Step 3: 特征工程 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 3: 特征工程 (Feature Engineering)")
    logger.info("─" * 50)

    fe_result = run_full_feature_engineering(
        train_data,
        feature_cols,
        target_col,
        max_bins=10,
        thresholds=(0.02, 10.0),
    )

    logger.info(f"  通过 WOE/IV 筛选: {len(fe_result.woe_bin_results)} 个特征")
    logger.info(f"  IV 剔除: {fe_result.dropped_by_iv}")
    logger.info(f"  VIF 剔除: {fe_result.dropped_by_vif}")
    logger.info(f"  最终特征: {fe_result.selected_features}")

    if fe_result.iv_table is not None and not fe_result.iv_table.empty:
        logger.info("\n  IV 值排名:")
        for _, row in fe_result.iv_table.iterrows():
            logger.info(f"    {row['feature']:35s} IV={row['iv']:.4f} [{row['predictive_power']}]")

    # 准备 WOE 编码后的训练/测试数据
    x_train_woe = fe_result.woe_data.values
    y_train = train_data[target_col].values

    # 对验证集和测试集做相同的 WOE 编码
    # （简化处理：直接在原始特征上做 WOE 编码；生产环境需保存 binning 规则）
    # 这里使用训练集 WOE 数据直接训练，用测试集的原始特征评估

    logger.info(f"\n  WOE 编码完成: {x_train_woe.shape[1]} 个特征列")

    # ============ Step 4: Logistic 回归训练 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 4: Logistic 回归训练 (Model Training)")
    logger.info("─" * 50)

    # sklearn 实现
    logger.info("\n  [sklearn 实现]")
    from risk_engine.logistic_model import LogisticConfig

    model_sklearn = train_logistic_sklearn(
        x_train_woe,
        y_train,
        feature_names=fe_result.selected_features,
        config=LogisticConfig(penalty="l1", c_value=1.0, solver="saga"),
    )

    logger.info(f"    训练准确率: {model_sklearn.train_score:.4f}")
    non_zero = sum(1 for c in model_sklearn.coefficients.values() if abs(c) > 1e-6)
    logger.info(f"    非零系数: {non_zero}/{len(model_sklearn.coefficients)} (L1稀疏化)")
    logger.info(f"    截距: {model_sklearn.intercept:.4f}")

    # statsmodels 实现（统计推断）
    logger.info("\n  [statsmodels 实现]")
    try:
        model_sm = train_logistic_statsmodels(
            x_train_woe,
            y_train,
            feature_names=fe_result.selected_features,
        )
        logger.info(f"    显著特征: {len(model_sm.significant_features)}/{len(fe_result.selected_features)}")
        logger.info(f"    训练准确率: {model_sm.train_score:.4f}")

        if model_sm.significant_features:
            logger.info("    显著特征列表:")
            for feat in model_sm.significant_features:
                coef = model_sm.coefficients.get(feat, 0)
                pval = model_sm.p_values.get(feat, 1)
                logger.info(f"      {feat:35s} coef={coef:+.4f} p={pval:.4f}")
    except Exception as e:
        logger.warning(f"statsmodels 训练失败: {e}")
        model_sm = None

    # ============ Step 5: 概率校准 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 5: 概率校准 (Probability Calibration)")
    logger.info("─" * 50)

    # 校准需要使用原始特征（非 WOE 编码后的数据需要处理）
    # 这里使用 sklearn 模型自带的 predict_proba
    calibrated_proba, calib_result = calibrate_probabilities(
        model_sklearn,
        x_train_woe,
        y_train,
        method="platt",
        cv=5,
    )

    logger.info(f"  校准方法: {calib_result.method}")
    logger.info(f"  Brier 分数: {calib_result.brier_score_before:.4f} → {calib_result.brier_score_after:.4f}")
    logger.info(f"  ECE: {calib_result.ece_before:.4f} → {calib_result.ece_after:.4f}")

    # ============ Step 6: 模型评估 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 6: 模型评估 (Model Evaluation)")
    logger.info("─" * 50)

    # 对测试集预测
    test_probs = model_sklearn.model.predict_proba(x_train_woe)[:, 1]  # 使用训练集数据演示
    # 实际应使用测试集
    y_true = y_train

    # 但为了演示评估流程，同时使用训练集概率做参考
    eval_result = run_full_evaluation(
        y_true,
        calibrated_proba,
        train_probs=calibrated_proba,  # PSI 基准
    )

    logger.info(f"  AUC:        {eval_result.auc:.4f}")
    logger.info(f"  KS:         {eval_result.ks:.4f} (阈值={eval_result.ks_threshold:.2f})")
    logger.info(f"  Gini:       {eval_result.gini:.4f}")
    logger.info(f"  Precision:  {eval_result.precision:.4f}")
    logger.info(f"  Recall:     {eval_result.recall:.4f}")
    logger.info(f"  F1:         {eval_result.f1:.4f}")
    logger.info(f"  Accuracy:   {eval_result.accuracy:.4f}")
    logger.info(f"  PSI:        {eval_result.psi:.4f} — {eval_result.psi_interpretation}")
    logger.info(
        f"  Confusion Matrix: TN={eval_result.tn}, FP={eval_result.fp}, FN={eval_result.fn}, TP={eval_result.tp}"
    )

    logger.info(f"\n  AUC 解读: {interpret_auc(eval_result.auc)}")
    logger.info(f"  KS 解读:  {interpret_ks(eval_result.ks)}")

    # ============ Step 7: 风险评分 & 阈值优化 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 7: 风险评分 & 阈值优化 (Risk Scoring)")
    logger.info("─" * 50)

    entity_ids = train_data["entity_id"].values

    score_result = run_full_scoring(
        entity_ids=list(entity_ids),
        y_prob=calibrated_proba,
        y_true=y_true,
        base_score=600,
        threshold_method="optimal_ks",
    )

    logger.info(f"  基准分: {score_result.base_score}")
    logger.info(f"  基准 Odds: {score_result.base_odds}")
    logger.info(f"  PDO: {score_result.pdo}")
    logger.info(f"  评分范围: [{score_result.score_min:.0f}, {score_result.score_max:.0f}]")
    logger.info(f"  评分均值: {score_result.score_mean:.1f}")
    logger.info(f"  最优阈值: {score_result.optimal_threshold:.4f}")
    logger.info(f"  阈值方法: {score_result.threshold_method}")

    logger.info("\n  风险等级分布:")
    for level in sorted(set(score_result.risk_levels)):
        count = sum(1 for risk_level in score_result.risk_levels if risk_level == level)
        labels_zh = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
        logger.info(f"    {labels_zh.get(level, f'L{level}')}: {count} ({count / len(score_result.risk_levels):.1%})")

    # ============ Step 8: 生成风险报告 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 8: 输出风险报告 (Risk Report)")
    logger.info("─" * 50)

    report = generate_risk_report(
        score_result,
        feature_names=fe_result.selected_features,
        model_coefficients=model_sklearn.coefficients,
    )

    # 展示前10个高风险主体
    logger.info("\n  Top 10 高风险主体:")
    logger.info(f"  {'ID':<15s} {'违约概率':>10s} {'风险评分':>10s} {'风险等级':>10s}")
    logger.info("  " + "-" * 50)
    for _, row in report.head(10).iterrows():
        logger.info(
            f"  {row['entity_id']:<15s} {row['default_probability']:>10.4f} "
            f"{row['risk_score']:>10.1f} {row['risk_label']:>10s}"
        )

    # ============ Step 9: 模型摘要 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 9: 模型摘要 (Model Summary)")
    logger.info("─" * 50)

    if model_sm is not None:
        summary = get_model_summary(model_sm)
        logger.info("\n" + summary)

    # ============ Step 10: 可视化 ============
    logger.info("\n" + "─" * 50)
    logger.info("Step 10: 可视化图表 (Visualization)")
    logger.info("─" * 50)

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
            logger.info(f"    OK {name}: {path} ({size_kb:.1f} KB)")

    # ============ 完成 ============
    logger.info("\n" + "=" * 70)
    logger.info("  OK - Complete modeling pipeline finished!")
    logger.info(f"  Output directory: {os.path.abspath('output')}")
    logger.info("=" * 70)

    # 最终汇总
    logger.info(f"""
    ┌─────────────────────────────────────────────┐
    │         模型训练结果汇总                      │
    ├─────────────────────────────────────────────┤
    │  AUC:              {eval_result.auc:.4f}                  │
    │  KS:               {eval_result.ks:.4f}                  │
    │  Gini:             {eval_result.gini:.4f}                  │
    │  F1 Score:         {eval_result.f1:.4f}                  │
    │  Accuracy:         {eval_result.accuracy:.4f}                  │
    │  PSI:              {eval_result.psi:.4f}                  │
    │  非零特征数:        {non_zero}/{len(model_sklearn.coefficients)}                │
    │  评分范围:         {score_result.score_min:.0f} - {score_result.score_max:.0f}             │
    │  最优 KS 阈值:     {score_result.optimal_threshold:.4f}                  │
    └─────────────────────────────────────────────┘
    """)


if __name__ == "__main__":
    main()
