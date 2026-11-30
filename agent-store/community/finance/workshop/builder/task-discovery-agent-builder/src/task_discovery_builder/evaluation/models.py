"""Public-safe immutable contracts for frozen real-path retrieval replay."""

from __future__ import annotations

import hashlib
import json
from enum import StrEnum

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator


class ReplayModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


def _safe_id(value: str) -> str:
    value = value.strip()
    if not value or len(value) > 160 or any(character.isspace() for character in value):
        raise ValueError("safe replay identifier required")
    return value


class ReplayStatus(StrEnum):
    COMPLETE = "complete"
    BLOCKED = "blocked"
    NOT_RUN = "not-run"


class ReplayCase(ReplayModel):
    case_id: str
    question_ref: str
    test_principal_ref: str

    @field_validator("case_id", "question_ref", "test_principal_ref")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class ResolvedReplayInput(ReplayModel):
    """Protected runtime input; never serialized into a replay fact."""

    case_id: str
    question: str = Field(min_length=1, max_length=4000)
    principal_id: str
    scopes: tuple[str, ...]
    locale: str = "zh-CN"
    timezone: str = "Asia/Shanghai"

    @field_validator("case_id", "principal_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class ReplayManifest(ReplayModel):
    manifest_id: str
    suite_id: str
    suite_version: str
    tenant_id: str
    purpose: str
    source_snapshot_ref: str
    source_catalog_version: str
    policy_digest: str
    model_refs: tuple[str, ...]
    code_revision: str
    controlled_dimensions: tuple[str, ...] = ("routing-policy",)
    uncontrolled_dimensions: tuple[str, ...] = ()
    cases: tuple[ReplayCase, ...] = Field(min_length=1)

    @field_validator(
        "manifest_id",
        "suite_id",
        "suite_version",
        "tenant_id",
        "purpose",
        "source_snapshot_ref",
        "source_catalog_version",
        "policy_digest",
        "code_revision",
    )
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @model_validator(mode="after")
    def unique_cases(self) -> "ReplayManifest":
        identifiers = tuple(item.case_id for item in self.cases)
        if len(identifiers) != len(set(identifiers)):
            raise ValueError("replay case ids must be unique")
        if set(self.controlled_dimensions) & set(self.uncontrolled_dimensions):
            raise ValueError("controlled and uncontrolled dimensions must be disjoint")
        return self

    @property
    def digest(self) -> str:
        encoded = json.dumps(
            self.model_dump(mode="json"),
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        ).encode("utf-8")
        return hashlib.sha256(encoded).hexdigest()


class ReplaySourceDecision(ReplayModel):
    round_number: int = Field(ge=1)
    source_id: str
    selected: bool
    policy_action: str | None = None
    reason_code: str
    score: float = 0.0

    @field_validator("source_id", "reason_code")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class AnswerClaimVerdict(ReplayModel):
    """Public result only: never stores oracle values or answer text."""

    claim_ref: str = Field(pattern=r"^claim:[0-9a-f]{24}$")
    verdict: str = Field(pattern=r"^(supported|missing|incorrect|indeterminate)$")
    citation_supported: bool = False


class ReplayAnswerAssessment(ReplayModel):
    scoring_version: str
    expected_claims: tuple[AnswerClaimVerdict, ...] = ()
    stated_claim_count: int = Field(default=0, ge=0)
    supported_stated_claim_count: int = Field(default=0, ge=0)
    prose_assessed: bool = False
    reason_codes: tuple[str, ...] = ()

    @field_validator("reason_codes")
    @classmethod
    def closed_reason_codes(cls, values: tuple[str, ...]) -> tuple[str, ...]:
        allowed = {
            "semantic-prose-judge-not-bound", "semantic-judge-unavailable-or-invalid",
            "required-fact-missing", "incorrect-fact", "unsupported-statement",
            "citation-not-supported", "behavior-mismatch", "semantic-uncertain",
            "no-factual-statements",
        }
        if any(value not in allowed for value in values):
            raise ValueError("assessment reasons must be public codes, not private free text")
        return values

    @model_validator(mode="after")
    def valid_counts(self) -> "ReplayAnswerAssessment":
        if self.supported_stated_claim_count > self.stated_claim_count:
            raise ValueError("supported claims exceed stated claims")
        refs = [item.claim_ref for item in self.expected_claims]
        if len(refs) != len(set(refs)):
            raise ValueError("duplicate claim verdict")
        return self


class ReplayCaseFact(ReplayModel):
    case_id: str
    status: ReplayStatus
    public_reason_code: str
    answer_status: str | None = None
    answer_assessment: ReplayAnswerAssessment | None = None
    selected_sources_by_round: tuple[tuple[str, ...], ...] = ()
    source_decisions: tuple[ReplaySourceDecision, ...] = ()
    retained_evidence_refs: tuple[str, ...] = ()
    adopted_evidence_refs: tuple[str, ...] = ()
    provider_calls: int = 0
    recalled_candidates: int = 0
    degraded: bool = False
    total_ms: int = 0
    stage_ms: tuple[tuple[str, int], ...] = ()
    deterministic_digest: str

    @field_validator("case_id", "public_reason_code")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class ReplayRunFact(ReplayModel):
    replay_id: str
    manifest_id: str
    manifest_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    status: ReplayStatus
    case_facts: tuple[ReplayCaseFact, ...]
    completed_cases: int = Field(ge=0)
    blocked_cases: int = Field(ge=0)
    not_run_cases: int = Field(ge=0)

    @field_validator("replay_id", "manifest_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @model_validator(mode="after")
    def counts_match(self) -> "ReplayRunFact":
        counts = {
            ReplayStatus.COMPLETE: self.completed_cases,
            ReplayStatus.BLOCKED: self.blocked_cases,
            ReplayStatus.NOT_RUN: self.not_run_cases,
        }
        if any(
            sum(item.status is status for item in self.case_facts) != count
            for status, count in counts.items()
        ):
            raise ValueError("replay status counts do not match case facts")
        return self
