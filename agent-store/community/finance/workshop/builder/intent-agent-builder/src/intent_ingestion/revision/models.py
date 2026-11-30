"""Auditable records for one controlled Intent catalog revision."""

from __future__ import annotations

import re
from dataclasses import asdict, dataclass
from typing import Any, Literal

from ..models import IntentRecord


def _intent(value: Any) -> IntentRecord | None:
    if value is None:
        return None
    if not isinstance(value, dict):
        raise ValueError("revision Intent must be an object")
    intent = IntentRecord.from_dict(value)
    required_fields = (
        intent.intent_name,
        intent.intent_description,
        intent.layer,
    )
    for text in required_fields:
        if not text.strip():
            raise ValueError("revision Intent fields must be non-empty")
    return intent


@dataclass(frozen=True, slots=True)
class CatalogChange:
    """One replace/remove operation tied to a confirmed Finding."""

    finding_id: str
    action: Literal["replace", "remove"]
    reason: str
    before: IntentRecord
    after: IntentRecord | None = None

    def __post_init__(self) -> None:
        if not self.finding_id.strip() or not self.reason.strip():
            raise ValueError("revision change requires finding_id and reason")
        if self.action == "replace" and self.after is None:
            raise ValueError("replace change requires after")
        if self.action == "remove" and self.after is not None:
            raise ValueError("remove change cannot include after")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CatalogChange:
        action = str(data.get("action", ""))
        if action not in {"replace", "remove"}:
            raise ValueError("revision action must be replace or remove")
        return cls(
            finding_id=str(data.get("finding_id", "")),
            action=action,
            reason=str(data.get("reason", "")),
            before=_intent(data.get("before")) or _missing_before(),
            after=_intent(data.get("after")),
        )


def _missing_before() -> IntentRecord:
    raise ValueError("revision change requires before")


@dataclass(frozen=True, slots=True)
class CatalogRevisionProposal:
    """A model-produced proposal bound to one immutable task snapshot."""

    proposal_id: str
    source_version: int
    source_baseline: int
    changes: tuple[CatalogChange, ...]
    created_at: str

    def __post_init__(self) -> None:
        if not re.fullmatch(r"[0-9a-f]{32}", self.proposal_id):
            raise ValueError("revision proposal id must be 32 lowercase hex characters")
        if not self.changes:
            raise ValueError("revision proposal requires changes")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True, slots=True)
class CatalogRevisionAudit:
    """Immutable outcome of one controlled catalog revision attempt."""

    attempt_id: str
    source_version: int
    source_baseline: int
    finding_ids: tuple[str, ...]
    status: Literal["accepted", "rejected", "failed"]
    failure_reason: str
    proposal: CatalogRevisionProposal | None
    created_at: str

    def __post_init__(self) -> None:
        if not re.fullmatch(r"[0-9a-f]{32}", self.attempt_id):
            raise ValueError("revision attempt id must be 32 lowercase hex characters")
        if self.source_version < 1 or self.source_baseline < 1:
            raise ValueError("revision audit requires positive source versions")
        if not self.finding_ids or any(not item.strip() for item in self.finding_ids):
            raise ValueError("revision audit requires finding_ids")
        if self.status == "accepted":
            if self.proposal is None or self.failure_reason:
                raise ValueError("accepted revision audit requires only a proposal")
        elif self.status == "rejected":
            if self.proposal is None or not self.failure_reason.strip():
                raise ValueError("rejected revision audit requires a proposal and failure reason")
        elif self.status == "failed":
            if self.proposal is not None or not self.failure_reason.strip():
                raise ValueError("failed revision audit requires a failure reason without a proposal")
        else:
            raise ValueError("unsupported revision audit status")

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema": "intent-ingestion-catalog-revision-audit/v1",
            "attempt_id": self.attempt_id,
            "source_version": self.source_version,
            "source_baseline": self.source_baseline,
            "finding_ids": list(self.finding_ids),
            "status": self.status,
            "failure_reason": self.failure_reason,
            "proposal": None if self.proposal is None else self.proposal.to_dict(),
            "created_at": self.created_at,
        }
