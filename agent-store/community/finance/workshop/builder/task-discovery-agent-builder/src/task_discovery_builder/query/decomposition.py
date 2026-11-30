"""Compatibility wrapper around the production problem compiler."""

from __future__ import annotations

from .compiler import DeterministicProblemCompiler, normalize_question, requires_minimal_input
from .models import QueryPlan, QueryRequest

__all__ = ["decompose", "normalize_question", "requires_minimal_input"]


def decompose(request: QueryRequest) -> QueryPlan:
    """Build a safe candidate plan; execution policy remains deterministic."""

    return DeterministicProblemCompiler().compile(request)
