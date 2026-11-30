"""Stable FEAT-003 candidate-workflow API."""

from .clients import (
    JsonHttpKnowledgeServiceClient,
    KnowledgeServiceClient,
    OpenJiuwenQueryRewriteClient,
    QueryRewriteClient,
)
from .contracts import (
    QueryRewriteConfig,
    RerankerConfig,
    RetrievalConfig,
    RetrievalRoute,
    SampleCandidate,
    VectorConfigurationError,
    VectorWorkflowConfig,
    VectorWorkflowError,
)
from .decision import IntentCandidate, VectorDecisionConfig, VectorIntentDecisionEngine
from .router_impl import VectorSimilarityRouter
from .workflow import VectorSimilarityWorkflow

__all__ = [
    "IntentCandidate",
    "JsonHttpKnowledgeServiceClient",
    "KnowledgeServiceClient",
    "OpenJiuwenQueryRewriteClient",
    "QueryRewriteClient",
    "QueryRewriteConfig",
    "RerankerConfig",
    "RetrievalConfig",
    "RetrievalRoute",
    "SampleCandidate",
    "VectorConfigurationError",
    "VectorDecisionConfig",
    "VectorIntentDecisionEngine",
    "VectorSimilarityRouter",
    "VectorSimilarityWorkflow",
    "VectorWorkflowConfig",
    "VectorWorkflowError",
]
