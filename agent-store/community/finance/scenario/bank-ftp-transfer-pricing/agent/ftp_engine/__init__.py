"""
银行 FTP 客户转移定价引擎 (Bank FTP Transfer Pricing Engine)
=============================================================

基于模拟数据的银行内部资金转移定价（FTP）完整演示引擎。

核心流程:
    模拟存贷数据 → 构建收益率曲线 → FTP 定价(期限匹配/现金流拆分)
    → 客户盈利聚合 & EVA → 利率场景模拟 → 报表与可视化

核心 API:
    - generate_ftp_data(): 生成全套模拟业务数据
    - build_base_curve(): 构建基准收益率曲线
    - run_ftp_pricing(): 逐笔存贷业务 FTP 定价
    - aggregate_customer_profit(): 客户维度盈利聚合 & EVA
    - run_rate_scenarios(): 升息/降息场景模拟
    - export_excel() / export_markdown_report(): 报表输出
    - generate_all_charts(): 全量可视化图表
"""

from .curve_builder import (
    YieldCurve,
    build_base_curve,
    build_scenario_curve,
    tenor_years,
)
from .customer_profit import (
    CustomerProfitConfig,
    CustomerProfitResult,
    aggregate_customer_profit,
)
from .data_generator import (
    FtpSimulationConfig,
    FtpSimulationResult,
    generate_ftp_data,
    save_to_csv,
)
from .ftp_calc import (
    FtpParams,
    FtpResult,
    price_asset,
    price_liability,
    run_ftp_pricing,
)
from .llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)
from .report_export import (
    ReportContext,
    ReportData,
    build_report_sections,
    export_excel,
    export_markdown_report,
)
from .scenario import (
    BatchScenarioConfig,
    BatchScenarioResult,
    ScenarioConfig,
    ScenarioData,
    ScenarioResult,
    run_batch_scenarios,
    run_rate_scenarios,
    simulate_scenario,
)
from .visualizer import (
    generate_all_charts,
    plot_customer_profit_distribution,
    plot_top_customers,
    plot_yield_curves,
)

__all__ = [
    # Curve Builder
    "YieldCurve",
    "build_base_curve",
    "build_scenario_curve",
    "tenor_years",
    # Data Generator
    "FtpSimulationConfig",
    "FtpSimulationResult",
    "generate_ftp_data",
    "save_to_csv",
    # FTP Pricing
    "FtpParams",
    "FtpResult",
    "price_liability",
    "price_asset",
    "run_ftp_pricing",
    # Customer Profit
    "CustomerProfitConfig",
    "CustomerProfitResult",
    "aggregate_customer_profit",
    # Scenario
    "ScenarioConfig",
    "ScenarioData",
    "ScenarioResult",
    "simulate_scenario",
    "run_rate_scenarios",
    "BatchScenarioConfig",
    "BatchScenarioResult",
    "run_batch_scenarios",
    # Report Export
    "ReportData",
    "ReportContext",
    "export_excel",
    "export_markdown_report",
    "build_report_sections",
    # Visualization
    "plot_yield_curves",
    "plot_customer_profit_distribution",
    "plot_top_customers",
    "generate_all_charts",
    # LLM Analysis
    "LLMAnalysisConfig",
    "build_analysis_prompt",
    "build_fallback_suggestions",
    "call_llm_analysis",
    "generate_analysis_suggestions",
]
