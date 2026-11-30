"""Evaluation 的可选聚合分析能力。"""

from evaluation_agent.analysis.category import (
    NO_MATCH_LABEL,
    BadCaseAnalysis,
    ConfusionPair,
    ErrorDistribution,
    IntentClassMetrics,
    TestsetBadCaseAnalysis,
    compute_badcase_analysis,
)

__all__ = [
    "NO_MATCH_LABEL",
    "BadCaseAnalysis",
    "ConfusionPair",
    "ErrorDistribution",
    "IntentClassMetrics",
    "TestsetBadCaseAnalysis",
    "compute_badcase_analysis",
]
