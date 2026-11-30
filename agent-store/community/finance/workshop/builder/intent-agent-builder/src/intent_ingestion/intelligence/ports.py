"""Narrow async contracts for the two semantic-analysis stages."""

from __future__ import annotations

from collections.abc import Sequence
from typing import TYPE_CHECKING, Protocol

from ..models import IntentRecord
from ..validation import StructureCheckResult

if TYPE_CHECKING:
    from ..feedback import FindingFeedback
    from ..revision import CatalogRevisionProposal
    from ..validation.semantic.models import (
        CoverageSummary,
        SemanticCandidate,
        SemanticFinding,
    )


class CandidateDiscoveryPort(Protocol):
    """Find likely conflicts across the complete Intent collection."""

    async def discover(
        self,
        intents: Sequence[IntentRecord],
        structure: StructureCheckResult,
    ) -> tuple[Sequence[SemanticCandidate], CoverageSummary]:
        ...


class ConflictReviewPort(Protocol):
    """Re-read original evidence and strictly review every candidate."""

    async def review(
        self,
        candidates: Sequence[SemanticCandidate],
        intents: Sequence[IntentRecord],
        structure: StructureCheckResult,
    ) -> tuple[Sequence[SemanticFinding], CoverageSummary]:
        ...


class CatalogRevisionPort(Protocol):
    """Propose auditable changes for already-confirmed Findings."""

    async def propose(
        self,
        intents: Sequence[IntentRecord],
        findings: Sequence[FindingFeedback],
        *,
        source_version: int,
        source_baseline: int,
    ) -> CatalogRevisionProposal:
        ...
