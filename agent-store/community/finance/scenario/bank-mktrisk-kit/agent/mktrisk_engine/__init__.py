"""
市场风险计量引擎 (Market Risk Measurement Engine)
=================================================

基于模拟数据的市场风险计量完整演示引擎，对标金融监管总局商业银行市场风险
资本计量相关规则框架（国内监管口径教学简化）。

核心流程:
    模拟数据生成 → 数据校验 → 敞口计量（净敞口 + IRRBB）→ VaR/sVaR（参数法
    /历史模拟/蒙特卡洛）→ 内部模型法监管资本 → 标准法资本 → 压力测试 →
    回测 → 限额监测 → What-If 仿真 → 报表可视化 + 指标时序存储

核心 API:
    - generate_mktrisk_data(): 生成全套模拟数据
    - load_params(): 加载监管/模型参数（外部 YAML，禁止硬编码）
    - compute_exposures(): 交易账户净敞口 / compute_irrbb(): 银行账户 IRRBB
    - compute_var(): VaR/sVaR 三方法 + 内部模型法资本
    - compute_standard_capital(): 标准法资本
    - run_stress_test(StressTestInput()) / run_backtest() / monitor_limits()
    - run_whatif(): What-If 仿真
    - save_metrics() / load_history(): SQLite 指标时序
    - build_report_sections() / export_markdown_report() / export_excel(): 报表
    - generate_all_charts(ChartGenInput()): 可视化
    - generate_analysis_suggestions(): 大模型智能分析（未配置回退规则建议）

⚠️ 重要声明：全部数据由代码随机合成，监管系数为教学示意值，仅用于学习、
研究、演示，不可直接用于银行生产合规与监管报送，代码库不含任何真实金融
机构敏感数据。
"""

from .backtest import (
    BacktestResult,
    run_backtest,
)
from .call_inputs import ChartGenInput, StressTestInput
from .data_generator import (
    MktriskSimulationConfig,
    MktriskSimulationResult,
    generate_mktrisk_data,
    save_to_csv,
    validate_data,
)
from .exposure import (
    ExposureResult,
    IrrbbResult,
    compute_exposures,
    compute_irrbb,
)
from .limits import (
    LimitsResult,
    monitor_limits,
)
from .llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)
from .params import (
    ENGINE_VERSION,
    BucketDef,
    ParamSet,
    load_params,
    repricing_bucket_of,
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
    AccountType,
    BankingPosition,
    BankingProductType,
    Direction,
    MarketDataRecord,
    RateType,
    RiskCategory,
    TradingPosition,
    TradingProductType,
)
from .standard import (
    StandardCapitalResult,
    compute_standard_capital,
)
from .storage import (
    load_history,
    save_metrics,
)
from .stress import (
    SCENARIO_LABELS,
    StressTestResult,
    run_stress_test,
)
from .var import (
    VarResult,
    compute_var,
    portfolio_pnl,
    portfolio_weights,
    select_stress_window,
    var_historical,
    var_montecarlo,
    var_parametric,
)
from .visualizer import (
    generate_all_charts,
    plot_gap_bars,
    plot_pnl_distribution,
    plot_rate_curve,
    plot_stress_mv,
    plot_var_timeseries,
)
from .whatif import (
    ACTION_LABELS,
    WhatIfResult,
    apply_actions,
    run_whatif,
)

__all__ = [
    # Schemas
    "AccountType",
    "BankingPosition",
    "BankingProductType",
    "Direction",
    "MarketDataRecord",
    "RateType",
    "RiskCategory",
    "TradingPosition",
    "TradingProductType",
    # Params
    "ENGINE_VERSION",
    "BucketDef",
    "ParamSet",
    "load_params",
    "repricing_bucket_of",
    # Data Generator
    "MktriskSimulationConfig",
    "MktriskSimulationResult",
    "generate_mktrisk_data",
    "save_to_csv",
    "validate_data",
    # Exposure / IRRBB
    "ExposureResult",
    "IrrbbResult",
    "compute_exposures",
    "compute_irrbb",
    # VaR / sVaR
    "VarResult",
    "compute_var",
    "portfolio_pnl",
    "portfolio_weights",
    "select_stress_window",
    "var_historical",
    "var_montecarlo",
    "var_parametric",
    # Standard Capital
    "StandardCapitalResult",
    "compute_standard_capital",
    # Stress
    "SCENARIO_LABELS",
    "StressTestResult",
    "run_stress_test",
    # Backtest
    "BacktestResult",
    "run_backtest",
    # Limits
    "LimitsResult",
    "monitor_limits",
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
    "plot_gap_bars",
    "plot_pnl_distribution",
    "plot_rate_curve",
    "plot_stress_mv",
    "plot_var_timeseries",
    # LLM Analysis
    "LLMAnalysisConfig",
    "build_analysis_prompt",
    "build_fallback_suggestions",
    "call_llm_analysis",
    "generate_analysis_suggestions",
]
