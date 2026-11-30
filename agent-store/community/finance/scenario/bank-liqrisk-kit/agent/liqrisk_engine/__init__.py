"""
流动性风险计量引擎 (Liquidity Risk Measurement Engine)
=====================================================

基于模拟数据的流动性风险计量完整演示引擎，对标《商业银行流动性风险管理办法》
框架（国内监管口径：LCR / NSFR / 流动性比例 / 流动性匹配率 / 优质流动性资产充足率）。

核心流程:
    模拟数据生成 → 数据校验 → 现金流分桶（行为模型）→ LCR → NSFR → 辅助监管指标
    → 压力测试（三类情景 × 三档压力）→ What-If 仿真 → 报表可视化 + 指标时序存储

核心 API:
    - generate_liqrisk_data(): 生成全套模拟数据
    - load_params(): 加载监管折算系数（外部 YAML，不与代码硬编码）
    - compute_cashflows(): 现金流分桶计算器
    - fx_weighted_sum() / fx_convert(): 币种折算（空集安全，pandas 2.x/3.x 通用）
    - compute_lcr(LedgerMetricInput()) / compute_nsfr(LedgerMetricInput()): 核心监管指标
    - compute_all_metrics(LedgerMetricInput()): 全指标 + 告警
    - run_stress_test(StressTestInput()) / run_whatif(WhatIfInput()): 压力测试与 What-If 仿真
    - save_metrics() / load_history(): SQLite 指标时序
    - build_report_sections() / export_markdown_report() / export_excel(): 报表
    - generate_all_charts(ChartGenInput()): 可视化
    - generate_analysis_suggestions(): 大模型智能分析（未配置回退规则建议）

⚠️ 重要声明：全部数据由代码随机合成，监管系数为教学示意值，仅用于学习、
研究、演示，不可直接用于银行生产合规与监管报送，代码库不含任何真实金融
机构敏感数据。
"""

from .cashflow import (
    CashflowResult,
    compute_cashflows,
)
from .data_generator import (
    LiqriskSimulationConfig,
    LiqriskSimulationResult,
    generate_liqrisk_data,
    save_to_csv,
    validate_data,
)
from .fx import (
    fx_convert,
    fx_factor,
    fx_series,
    fx_weighted_sum,
)
from .lcr import (
    LcrResult,
    compute_hqla,
    compute_lcr,
)
from .ledger_input import (
    ChartGenInput,
    LedgerMetricInput,
    StressTestInput,
    WhatIfInput,
)
from .llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)
from .nsfr import (
    NsfrResult,
    compute_nsfr,
)
from .params import (
    ENGINE_VERSION,
    BucketDef,
    ParamSet,
    StressParams,
    bucket_of,
    bucket_upper_days,
    load_params,
)
from .ratios import (
    MetricsResult,
    RatioResult,
    check_alerts,
    compute_all_metrics,
    compute_hqla_adequacy,
    compute_liquidity_match_ratio,
    compute_liquidity_ratio,
)
from .report_export import (
    ReportData,
    build_report_sections,
    export_excel,
    export_markdown_report,
    export_metrics_json,
    export_results_csv,
)
from .schemas import (
    AssetRecord,
    AssetType,
    CounterpartyType,
    HqlaLevel,
    LiabilityRecord,
    LiabilityType,
    MarketDataRecord,
    OffBalanceRecord,
    OffBalanceType,
)
from .storage import (
    load_history,
    save_metrics,
)
from .stress import (
    SCENARIO_TYPE_LABELS,
    SEVERITY_LABELS,
    StressScenarioResult,
    StressTestResult,
    run_stress_test,
)
from .visualizer import (
    generate_all_charts,
    plot_gap_stacked,
    plot_metrics_bar,
    plot_stress_lcr,
    plot_survival_curve,
)
from .whatif import (
    ACTION_LABELS,
    WhatIfResult,
    apply_actions,
    run_whatif,
)

__all__ = [
    # Schemas
    "AssetRecord",
    "AssetType",
    "CounterpartyType",
    "HqlaLevel",
    "LiabilityRecord",
    "LiabilityType",
    "MarketDataRecord",
    "OffBalanceRecord",
    "OffBalanceType",
    # Params
    "ENGINE_VERSION",
    "BucketDef",
    "ParamSet",
    "StressParams",
    "bucket_of",
    "bucket_upper_days",
    "load_params",
    # Data Generator
    "LiqriskSimulationConfig",
    "LiqriskSimulationResult",
    "generate_liqrisk_data",
    "save_to_csv",
    "validate_data",
    # Cashflow
    "CashflowResult",
    "compute_cashflows",
    # FX（币种折算公共实现）
    "fx_convert",
    "fx_factor",
    "fx_series",
    "fx_weighted_sum",
    # LCR
    "LcrResult",
    "compute_hqla",
    "compute_lcr",
    # NSFR
    "NsfrResult",
    "compute_nsfr",
    # Ratios
    "MetricsResult",
    "RatioResult",
    "check_alerts",
    "compute_all_metrics",
    "compute_hqla_adequacy",
    "compute_liquidity_match_ratio",
    "compute_liquidity_ratio",
    # Stress
    "SCENARIO_TYPE_LABELS",
    "SEVERITY_LABELS",
    "StressScenarioResult",
    "StressTestResult",
    "run_stress_test",
    # What-If
    "ACTION_LABELS",
    "WhatIfResult",
    "apply_actions",
    "run_whatif",
    # Storage
    "load_history",
    "save_metrics",
    # Report
    "ReportData",
    "build_report_sections",
    "export_excel",
    "export_markdown_report",
    "export_metrics_json",
    "export_results_csv",
    # Visualization
    "generate_all_charts",
    "plot_gap_stacked",
    "plot_metrics_bar",
    "plot_stress_lcr",
    "plot_survival_curve",
    # LLM Analysis
    "LLMAnalysisConfig",
    "build_analysis_prompt",
    "build_fallback_suggestions",
    "call_llm_analysis",
    "generate_analysis_suggestions",
]
