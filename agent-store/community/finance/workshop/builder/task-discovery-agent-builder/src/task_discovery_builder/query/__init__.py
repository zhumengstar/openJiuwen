"""Trustworthy compound-query runtime for Task Discovery."""

from .answer_synthesis import (
    AnswerSynthesizer,
    DeterministicAnswerSynthesizer,
    ModelAnswerSynthesizer,
)
from .compiler import ProblemCompiler
from .evidence_gap import ModelEvidenceGapPlanner
from .model_provider import JsonHttpModelProvider, ModelInferenceProvider
from .models import (
    AnswerEnvelope,
    ControlledActionProposal,
    QueryRequest,
    QueryStatus,
)
from .service import QueryService, build_reference_query_service

__all__ = [
    "AnswerEnvelope",
    "AnswerSynthesizer",
    "ControlledActionProposal",
    "DeterministicAnswerSynthesizer",
    "JsonHttpModelProvider",
    "ModelEvidenceGapPlanner",
    "ModelAnswerSynthesizer",
    "ModelInferenceProvider",
    "ProblemCompiler",
    "QueryRequest",
    "QueryService",
    "QueryStatus",
    "build_reference_query_service",
]
