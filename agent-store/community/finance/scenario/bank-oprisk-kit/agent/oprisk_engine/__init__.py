"""
操作风险计量引擎 (Operational Risk Measurement Engine)
====================================================

基于模拟数据的操作风险计量完整演示引擎，对齐金监总局《银行保险机构操作风险
管理办法》与《商业银行资本管理办法》框架（国内监管口径，不含旧 AMA 高级计量法）。

核心流程:
    模拟数据生成 → 损失数据收集(LDC) → 风险与控制自评估(RCSA) → 关键风险指标(KRI)
    → 情景分析(蒙特卡洛) → 监管资本(基本指标法 + 新标准法) → 实验扩展(非监管) → 报表可视化

核心 API:
    - generate_oprisk_data(): 生成全套模拟数据
    - collect_loss_data(): 损失数据收集 LDC
    - run_rcsa(): 风险与控制自评估 RCSA
    - evaluate_kri(): 关键风险指标 KRI
    - run_scenario_analysis(): 情景分析（蒙特卡洛）
    - compute_bia() / compute_tsa(): 监管资本计量
    - score_severity_probability() / detect_anomalies(): 实验扩展（非监管）
    - build_report_sections() / export_markdown_report() / export_excel(): 报表
    - generate_all_charts(): 可视化

⚠️ 重要声明：全部数据由代码随机合成，仅用于学习、研究、演示，不可直接用于
银行生产合规，代码库不含任何真实金融机构敏感数据。
"""

from .capital import (
    BIA_ALPHA,
    BiaResult,
    TsaConfig,
    TsaResult,
    annual_loss_totals,
    compute_bia,
    compute_bic,
    compute_ilm,
    compute_tsa,
)
from .data_generator import (
    OpriskSimulationConfig,
    OpriskSimulationResult,
    generate_oprisk_data,
    save_to_csv,
)
from .experimental import (
    AnomalyResult,
    LogisticResult,
    detect_anomalies,
    logistic_regression,
    score_severity_probability,
    sigmoid,
)
from .kri import (
    KriResult,
    classify_kri,
    evaluate_kri,
)
from .ldc import (
    LossDataStats,
    collect_loss_data,
)
from .llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)
from .rcsa import (
    CONTROL_RETENTION,
    RcsaConfig,
    RcsaResult,
    run_rcsa,
)
from .report_export import (
    ReportData,
    build_report_sections,
    export_excel,
    export_markdown_report,
)
from .scenario_analysis import (
    ScenarioAnalysisResult,
    ScenarioConfig,
    ScenarioResult,
    run_scenario_analysis,
    simulate_scenario,
)
from .schemas import (
    BusinessLine,
    EventType,
    GrossIncomeRecord,
    KriRecord,
    LossEventRecord,
    RcsaRecord,
    ScenarioRecord,
)
from .visualizer import (
    generate_all_charts,
    plot_capital_comparison,
    plot_kri_status,
    plot_loss_distribution,
    plot_risk_heatmap,
)

__all__ = [
    # Schemas
    "BusinessLine",
    "EventType",
    "GrossIncomeRecord",
    "KriRecord",
    "LossEventRecord",
    "RcsaRecord",
    "ScenarioRecord",
    # Data Generator
    "OpriskSimulationConfig",
    "OpriskSimulationResult",
    "generate_oprisk_data",
    "save_to_csv",
    # LDC
    "LossDataStats",
    "collect_loss_data",
    # RCSA
    "CONTROL_RETENTION",
    "RcsaConfig",
    "RcsaResult",
    "run_rcsa",
    # KRI
    "KriResult",
    "classify_kri",
    "evaluate_kri",
    # Scenario Analysis
    "ScenarioConfig",
    "ScenarioAnalysisResult",
    "ScenarioResult",
    "run_scenario_analysis",
    "simulate_scenario",
    # Capital
    "BIA_ALPHA",
    "BiaResult",
    "TsaConfig",
    "TsaResult",
    "annual_loss_totals",
    "compute_bia",
    "compute_bic",
    "compute_ilm",
    "compute_tsa",
    # Experimental
    "AnomalyResult",
    "LogisticResult",
    "detect_anomalies",
    "logistic_regression",
    "score_severity_probability",
    "sigmoid",
    # Report
    "ReportData",
    "build_report_sections",
    "export_excel",
    "export_markdown_report",
    # Visualization
    "generate_all_charts",
    "plot_capital_comparison",
    "plot_kri_status",
    "plot_loss_distribution",
    "plot_risk_heatmap",
    # LLM Analysis
    "LLMAnalysisConfig",
    "build_analysis_prompt",
    "build_fallback_suggestions",
    "call_llm_analysis",
    "generate_analysis_suggestions",
]
