"""Immutable public-safe models for business-maintained source routing policy."""

from __future__ import annotations

import re
from datetime import UTC, datetime
from enum import StrEnum

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")


class PolicyModel(BaseModel):
    """Strict immutable base used on both governance and query boundaries."""

    model_config = ConfigDict(extra="forbid", frozen=True)


def _safe_id(value: str) -> str:
    value = value.strip()
    if not _ID.fullmatch(value):
        raise ValueError("safe logical identifier required")
    return value


class RoutingAction(StrEnum):
    REQUIRED = "required"
    ELIGIBLE = "eligible"
    EXCLUDED = "excluded"


class ConditionKind(StrEnum):
    EXACT_QUESTION = "exact-question"
    PHRASE_TEMPLATE = "phrase-template"
    ALL_KEYWORDS = "all-keywords"
    ENTITY = "entity"


class PolicyCondition(PolicyModel):
    kind: ConditionKind
    question_sha256: str | None = None
    terms: tuple[str, ...] = ()
    entity_type: str | None = None
    entity_value: str | None = None

    @field_validator("question_sha256")
    @classmethod
    def validate_digest(cls, value: str | None) -> str | None:
        if value is not None and not _SHA256.fullmatch(value):
            raise ValueError("question_sha256 must be a lowercase SHA-256 digest")
        return value

    @field_validator("terms")
    @classmethod
    def validate_terms(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(term.strip().casefold() for term in value)
        if any(not term or len(term) > 80 for term in normalized):
            raise ValueError("condition terms must be non-empty and at most 80 chars")
        if len(normalized) != len(set(normalized)):
            raise ValueError("condition terms must be unique")
        return normalized

    @field_validator("entity_type")
    @classmethod
    def validate_entity_type(cls, value: str | None) -> str | None:
        return None if value is None else _safe_id(value)

    @field_validator("entity_value")
    @classmethod
    def normalize_entity_value(cls, value: str | None) -> str | None:
        if value is None:
            return None
        value = value.strip().casefold()
        if not value or len(value) > 160:
            raise ValueError("entity_value must be non-empty and at most 160 chars")
        return value

    @model_validator(mode="after")
    def validate_shape(self) -> "PolicyCondition":
        if self.kind is ConditionKind.EXACT_QUESTION:
            valid = self.question_sha256 is not None and not (
                self.terms or self.entity_type or self.entity_value
            )
        elif self.kind in {
            ConditionKind.PHRASE_TEMPLATE,
            ConditionKind.ALL_KEYWORDS,
        }:
            valid = bool(self.terms) and self.question_sha256 is None and not (
                self.entity_type or self.entity_value
            )
        else:
            valid = (
                self.entity_type is not None
                and self.entity_value is not None
                and self.question_sha256 is None
                and not self.terms
            )
        if not valid:
            raise ValueError(f"invalid fields for condition kind {self.kind.value}")
        return self


class PolicyRule(PolicyModel):
    rule_id: str
    condition: PolicyCondition
    action: RoutingAction
    source_ids: tuple[str, ...] = Field(min_length=1, max_length=64)
    rounds: tuple[int, ...] = ()
    reason_code: str = "business-rule"

    @field_validator("rule_id", "reason_code")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("source_ids")
    @classmethod
    def validate_source_ids(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(_safe_id(item) for item in value)
        if len(normalized) != len(set(normalized)):
            raise ValueError("rule source_ids must be unique")
        return normalized

    @field_validator("rounds")
    @classmethod
    def validate_rounds(cls, value: tuple[int, ...]) -> tuple[int, ...]:
        if any(isinstance(item, bool) or item < 1 for item in value):
            raise ValueError("rounds must contain positive integers")
        if len(value) != len(set(value)):
            raise ValueError("rounds must be unique")
        return tuple(sorted(value))


class PolicyVersion(PolicyModel):
    policy_id: str
    version: str
    tenant_id: str
    purpose: str
    owner_id: str
    source_catalog_version: str
    rules: tuple[PolicyRule, ...]
    provenance: str
    effective_from: datetime = Field(default_factory=lambda: datetime.now(UTC))
    effective_until: datetime | None = None

    @field_validator(
        "policy_id",
        "version",
        "tenant_id",
        "purpose",
        "owner_id",
        "source_catalog_version",
        "provenance",
    )
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @model_validator(mode="after")
    def validate_version(self) -> "PolicyVersion":
        if len(self.rules) > 1000:
            raise ValueError("policy contains too many rules")
        identifiers = tuple(rule.rule_id for rule in self.rules)
        if len(identifiers) != len(set(identifiers)):
            raise ValueError("policy rule_id must be unique")
        if self.effective_until is not None and self.effective_until <= self.effective_from:
            raise ValueError("effective_until must follow effective_from")
        return self


class NormalizedEntity(PolicyModel):
    entity_type: str
    value: str

    @field_validator("entity_type")
    @classmethod
    def validate_type(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("value")
    @classmethod
    def normalize_value(cls, value: str) -> str:
        value = value.strip().casefold()
        if not value or len(value) > 160:
            raise ValueError("entity value must be non-empty and at most 160 chars")
        return value


class RoundRoutingContext(PolicyModel):
    original_question_ref: str
    question_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    current_objective: str = Field(min_length=1, max_length=500)
    normalized_terms: tuple[str, ...] = ()
    entities: tuple[NormalizedEntity, ...] = ()
    time_constraints: tuple[str, ...] = ()
    verified_clue_refs: tuple[str, ...] = ()
    remaining_gap_codes: tuple[str, ...] = ()
    attempted_source_ids: tuple[str, ...] = ()
    revisit_allowed: bool = False
    remaining_budget: int = Field(default=1, ge=0, le=64)
    round_number: int = Field(default=1, ge=1)

    @field_validator("original_question_ref")
    @classmethod
    def validate_question_ref(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("normalized_terms")
    @classmethod
    def normalize_terms(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(term.strip().casefold() for term in value)
        if any(not term or len(term) > 80 for term in normalized):
            raise ValueError("normalized terms must be non-empty and at most 80 chars")
        return tuple(dict.fromkeys(normalized))

    @field_validator(
        "verified_clue_refs",
        "remaining_gap_codes",
        "attempted_source_ids",
    )
    @classmethod
    def validate_reference_ids(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(_safe_id(item) for item in value)
        if len(normalized) != len(set(normalized)):
            raise ValueError("routing context references must be unique")
        return normalized


class SourcePolicyDecision(PolicyModel):
    source_id: str
    action: RoutingAction
    matched_rule_ids: tuple[str, ...] = ()
    specificity: int = Field(ge=0)
    reason_code: str

    @field_validator("source_id", "reason_code")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class PolicyEvaluation(PolicyModel):
    policy_id: str
    policy_version: str
    policy_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    round_number: int = Field(ge=1)
    decisions: tuple[SourcePolicyDecision, ...]

    @field_validator("policy_id", "policy_version")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @property
    def required_source_ids(self) -> tuple[str, ...]:
        return tuple(
            item.source_id for item in self.decisions
            if item.action is RoutingAction.REQUIRED
        )

    @property
    def eligible_source_ids(self) -> tuple[str, ...]:
        return tuple(
            item.source_id for item in self.decisions
            if item.action is RoutingAction.ELIGIBLE
        )

    @property
    def excluded_source_ids(self) -> tuple[str, ...]:
        return tuple(
            item.source_id for item in self.decisions
            if item.action is RoutingAction.EXCLUDED
        )
