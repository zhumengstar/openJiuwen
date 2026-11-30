"""
股票组合风险评估引擎 (Risk Engine)
提供 CAPM 模型计算、风险拆解、滚动窗口测算等核心能力。

核心API:
    - run_capm_regression(): CAPM回归，估计Alpha/Beta
    - decompose_risk(): 风险拆解（系统性/非系统性风险）
    - rolling_capm(): 滚动窗口CAPM测算
    - calculate_portfolio_returns(): 组合加权收益计算
    - fetch_stock_prices(): 批量获取股票数据
    - generate_synthetic_data(): 生成模拟数据（测试/演示用）
"""

from .capm_calculator import (
    CAPMResult,
    compute_beta_confidence_interval,
    interpret_alpha,
    interpret_beta,
    run_capm_regression,
)
from .data_loader import (
    fetch_benchmark,
    fetch_risk_free_rate,
    fetch_stock_prices,
    generate_synthetic_data,
)
from .llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)
from .portfolio_builder import (
    calculate_portfolio_returns,
    calculate_weights_from_holdings,
    validate_portfolio_weights,
)
from .risk_decomposer import (
    RiskDecomposition,
    decompose_risk,
    interpret_risk_decomposition,
)
from .rolling_window import (
    detect_beta_regime_change,
    rolling_capm,
    summarize_rolling_results,
)

__all__ = [
    # CAPM
    "CAPMResult",
    "run_capm_regression",
    "compute_beta_confidence_interval",
    "interpret_beta",
    "interpret_alpha",
    # Risk Decomposition
    "RiskDecomposition",
    "decompose_risk",
    "interpret_risk_decomposition",
    # Rolling Window
    "rolling_capm",
    "detect_beta_regime_change",
    "summarize_rolling_results",
    # Portfolio
    "calculate_portfolio_returns",
    "calculate_weights_from_holdings",
    "validate_portfolio_weights",
    # Data
    "fetch_stock_prices",
    "fetch_benchmark",
    "fetch_risk_free_rate",
    "generate_synthetic_data",
    # LLM Analysis
    "LLMAnalysisConfig",
    "build_analysis_prompt",
    "build_fallback_suggestions",
    "call_llm_analysis",
    "generate_analysis_suggestions",
]
