"""Deterministic validation for Intent hierarchy structure."""

from .structure import (
    LayerNode,
    LayerTreeSummary,
    StructureCheckResult,
    StructureFinding,
    check_intent_structure,
)

__all__ = [
    "LayerNode",
    "LayerTreeSummary",
    "StructureCheckResult",
    "StructureFinding",
    "check_intent_structure",
]
