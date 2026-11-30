"""Serializable semantic-candidate, finding, and coverage contracts."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Any


@dataclass(frozen=True, slots=True)
class SemanticCandidate:
    """A suspected conflict emitted by the broad discovery stage."""

    intent_paths: tuple[str, str]
    conflict_type: str
    evidence: tuple[str, ...]

    def __post_init__(self) -> None:
        if len(set(self.intent_paths)) != 2:
            raise ValueError("candidate must reference two distinct Intent paths")
        if not self.conflict_type.strip() or not self.evidence:
            raise ValueError("candidate type and evidence must be non-empty")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True, slots=True)
class CoverageSummary:
    """What one intelligence stage did and did not evaluate."""

    stage: str
    scope_size: int
    evaluated_size: int
    unexecuted: tuple[str, ...] = ()
    dependency_status: str = "available"
    status: str = "complete"
    error: str | None = None

    def __post_init__(self) -> None:
        if self.status not in {"complete", "partial", "failed"}:
            raise ValueError("coverage status must be complete, partial, or failed")
        if self.dependency_status not in {"available", "unavailable", "degraded"}:
            raise ValueError("invalid dependency status")
        if self.scope_size < 0 or not 0 <= self.evaluated_size <= self.scope_size:
            raise ValueError("invalid coverage counts")
        is_complete = self.status == "complete"
        has_full_coverage = self.evaluated_size == self.scope_size
        has_unexecuted_items = bool(self.unexecuted)
        has_incomplete_coverage = not has_full_coverage or has_unexecuted_items
        if is_complete and has_incomplete_coverage:
            raise ValueError("complete coverage cannot contain unexecuted scope")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True, slots=True)
class SemanticFinding:
    """A strict review outcome tied to original Intent evidence."""

    intent_paths: tuple[str, str]
    conflict_type: str
    status: str
    intent_names: tuple[str, str]
    descriptions: tuple[str, str]
    evidence: tuple[str, ...]
    reason: str

    def __post_init__(self) -> None:
        if self.status not in {"conflict", "not_conflict", "needs_review"}:
            raise ValueError("invalid semantic finding status")
        if len(self.intent_paths) != 2 or len(self.intent_names) != 2:
            raise ValueError("finding must reference exactly two Intents")
        if len(self.descriptions) != 2 or not self.reason.strip():
            raise ValueError("finding descriptions and reason must be present")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True, slots=True)
class SemanticCheckResult:
    """The observable result of discovery followed by strict review."""

    status: str
    candidate_coverage: CoverageSummary
    review_coverage: CoverageSummary
    candidates: tuple[SemanticCandidate, ...]
    findings: tuple[SemanticFinding, ...]

    def __post_init__(self) -> None:
        if self.status not in {"completed", "needs_review"}:
            raise ValueError("semantic result status must be completed or needs_review")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)
