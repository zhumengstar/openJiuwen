"""
债务风险评估引擎 (Debt Risk Engine)
基于 Logistic 回归构建债务违约风险评估模型。

核心流程:
    模拟数据 → 特征工程(WOE/IV/VIF) → Logistic回归 → 概率校准
    → 模型评估(AUC/KS/PSI) → 风险评分 → 阈值优化 → 可视化

核心API:
    - generate_entity_data(): 生成模拟主体数据
    - run_full_feature_engineering(): 完整特征工程流水线
    - train_logistic_sklearn(): sklearn Logistic 回归训练
    - train_logistic_statsmodels(): statsmodels 统计推断
    - calibrate_probabilities(): Platt 概率校准
    - run_full_evaluation(): 完整模型评估
    - run_full_scoring(): 风险评分 & 阈值优化
    - generate_all_charts(): 全量可视化图表
"""

from .feature_engineering import (
    FeatureEngineeringResult,
    WOEBinResult,
    calculate_vif,
    calculate_woe_iv,
    create_bins,
    filter_by_vif,
    handle_missing_values,
    run_full_feature_engineering,
)
from .llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)
from .logistic_model import (
    CalibrationResult,
    LogisticModelResult,
    calibrate_probabilities,
    get_model_summary,
    predict_proba,
    train_logistic_sklearn,
    train_logistic_statsmodels,
)
from .model_evaluation import (
    EvaluationResult,
    RocCurveResult,
    calculate_auc_roc,
    calculate_gini,
    calculate_ks,
    calculate_psi,
    evaluate_classification,
    interpret_auc,
    interpret_ks,
    run_full_evaluation,
)
from .risk_scorer import (
    ScoreResult,
    find_optimal_threshold,
    generate_risk_report,
    probability_to_score,
    run_full_scoring,
    score_to_risk_level,
)
from .shap_analyzer import (
    ShapResult,
    compute_shap_values,
    explain_single_debt,
)
from .simulator import (
    DebtSimulationResult,
    DebtSimulatorConfig,
    generate_custom_debt_data,
    generate_debt_data,
    save_to_csv,
)
from .visualizer import (
    generate_all_charts,
    plot_coefficients,
    plot_confusion_matrix,
    plot_ks_curve,
    plot_risk_distribution,
    plot_risk_level_pie,
    plot_roc_curve,
    plot_score_distribution,
    plot_woe_bins,
)

__all__ = [
    # Simulator
    "DebtSimulatorConfig",
    "DebtSimulationResult",
    "generate_debt_data",
    "generate_custom_debt_data",
    "save_to_csv",
    # Feature Engineering
    "WOEBinResult",
    "FeatureEngineeringResult",
    "handle_missing_values",
    "create_bins",
    "calculate_woe_iv",
    "calculate_vif",
    "filter_by_vif",
    "run_full_feature_engineering",
    # Logistic Model
    "LogisticModelResult",
    "CalibrationResult",
    "train_logistic_sklearn",
    "train_logistic_statsmodels",
    "calibrate_probabilities",
    "predict_proba",
    "get_model_summary",
    # Model Evaluation
    "EvaluationResult",
    "RocCurveResult",
    "calculate_ks",
    "calculate_gini",
    "calculate_auc_roc",
    "calculate_psi",
    "evaluate_classification",
    "run_full_evaluation",
    "interpret_auc",
    "interpret_ks",
    # Risk Scorer
    "ScoreResult",
    "find_optimal_threshold",
    "probability_to_score",
    "score_to_risk_level",
    "run_full_scoring",
    "generate_risk_report",
    # Visualization
    "plot_roc_curve",
    "plot_ks_curve",
    "plot_risk_distribution",
    "plot_risk_level_pie",
    "plot_score_distribution",
    "plot_woe_bins",
    "plot_coefficients",
    "plot_confusion_matrix",
    "generate_all_charts",
    # SHAP Explainability
    "ShapResult",
    "compute_shap_values",
    "explain_single_debt",
    # LLM Analysis
    "LLMAnalysisConfig",
    "build_analysis_prompt",
    "build_fallback_suggestions",
    "call_llm_analysis",
    "generate_analysis_suggestions",
]
