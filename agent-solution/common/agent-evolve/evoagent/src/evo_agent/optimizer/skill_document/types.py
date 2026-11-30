"""Type definitions for skill document optimizer."""

from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Literal

from evo_agent.errors import ValidationCoverageError
from evo_agent.evaluator.batch_result import EvaluationBatchResult

if TYPE_CHECKING:
    from openjiuwen.agent_evolving.dataset import Case, EvaluatedCase
    from openjiuwen.agent_evolving.trajectory.types import Trajectory

EditOp = Literal["append", "insert_after", "replace", "delete"]


@dataclass(frozen=True)
class Edit:
    """Single edit operation on a skill document."""

    op: EditOp
    content: str
    target: str = ""
    support_count: int = 0
    source_type: str = "failure"
    source_ids: tuple[str, ...] = ()


@dataclass(frozen=True)
class Patch:
    """Collection of edits with reasoning."""

    edits: list[Edit]
    reasoning: str = ""


@dataclass(frozen=True)
class RawPatch:
    """Raw patch from reflect phase, before aggregation."""

    patch: Patch
    source_type: str
    batch_size: int = 0
    failure_summary: str = ""
    operator_id: str = ""
    repaired: bool = False
    parse_mode: str = "exact"
    repair_operations: tuple[dict[str, Any], ...] = ()
    source_ids: tuple[str, ...] = ()


@dataclass(frozen=True)
class AttributedBatch:
    """Failure/success batch attributed to a single operator."""

    operator_id: str
    failures: list[tuple[Trajectory, EvaluatedCase, Case]]
    successes: list[tuple[Trajectory, EvaluatedCase, Case]]


@dataclass(frozen=True)
class SlowUpdateResult:
    """Result from epoch-level slow update guidance."""

    reasoning: str
    slow_update_content: str
    action: str


@dataclass(frozen=True)
class GateEvaluationRecord:
    """Validation decision and provenance for one epoch.

    Comparison epochs contain both base and candidate scores. A no-op epoch has
    no candidate score and explicitly retains the unchanged state.
    """

    base_score: float
    candidate_score: float | None
    decision: Literal["base", "candidate", "unchanged"]
    tie_revalued: bool = False
    candidate_score_first: float | None = None
    candidate_score_reval: float | None = None
    kind: Literal["comparison", "no_op"] = "comparison"
    reason: str | None = None


@dataclass(frozen=True)
class GateEpochArtifactInput:
    """Complete validation artifact input for comparison and no-op epochs."""

    gate: GateEvaluationRecord
    base_batch: EvaluationBatchResult
    candidate_batches: tuple[EvaluationBatchResult, ...]
    selected_batch: EvaluationBatchResult


@dataclass(frozen=True)
class ValidationCoverageFailureInput:
    base_batch: EvaluationBatchResult
    candidate_batches: tuple[EvaluationBatchResult, ...]
    error: ValidationCoverageError


__all__ = [
    "AttributedBatch",
    "Edit",
    "EditOp",
    "GateEpochArtifactInput",
    "GateEvaluationRecord",
    "Patch",
    "RawPatch",
    "SlowUpdateResult",
    "ValidationCoverageFailureInput",
]
