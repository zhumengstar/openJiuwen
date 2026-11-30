"""Strict immutable contracts for evaluation and release governance."""

from __future__ import annotations

import re
from datetime import UTC, datetime
from enum import StrEnum
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
_SHA = re.compile(r"^[0-9a-f]{64}$")


class GovernanceModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class EnvironmentTier(StrEnum):
    REFERENCE = "reference"
    SANDBOX = "sandbox"
    PILOT = "pilot"
    PRODUCTION = "production"


class CheckKind(StrEnum):
    DETERMINISTIC = "deterministic"
    MODEL_ASSISTED = "model-assisted"
    HUMAN = "human"


class CheckStatus(StrEnum):
    PASSED = "passed"
    FAILED = "failed"
    BLOCKED = "blocked"
    SKIPPED = "skipped"
    INDETERMINATE = "indeterminate"


class RunStatus(StrEnum):
    RUNNING = "running"
    COMPLETED = "completed"
    CANCELLED = "cancelled"
    FAILED = "failed"


class GateDecisionStatus(StrEnum):
    PENDING = "pending"
    RUNNING = "running"
    PASSED = "passed"
    FAILED = "failed"
    BLOCKED = "blocked"
    EXPIRED = "expired"
    REVOKED = "revoked"


class AdmissionState(StrEnum):
    APPROVED = "approved"
    REVOKED = "revoked"
    EXPIRED = "expired"


def _id(value: str) -> str:
    value = value.strip()
    if not _ID.fullmatch(value):
        raise ValueError("safe logical identifier required")
    return value


class EvaluationCase(GovernanceModel):
    case_id: str
    question_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    expectation_refs: tuple[str, ...] = Field(min_length=1)
    evidence_requirements: tuple[str, ...] = Field(min_length=1)
    test_principal_ref: str
    required_scopes: tuple[str, ...] = ()
    anomaly_tags: tuple[str, ...] = ()
    source_segments: tuple[str, ...] = ()
    transaction_type: str
    risk_level: Literal["low", "medium", "high", "critical"]

    @field_validator("case_id", "test_principal_ref", "transaction_type")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)


class MetricDefinition(GovernanceModel):
    metric_id: str
    definition: str = Field(min_length=3, max_length=500)
    minimum: float | None = None
    maximum: float | None = None
    required: bool = True

    @field_validator("metric_id")
    @classmethod
    def validate_id(cls, value: str) -> str:
        return _id(value)


class EvaluationSuite(GovernanceModel):
    suite_id: str
    version: str
    policy_version: str
    cases: tuple[EvaluationCase, ...] = Field(min_length=1)
    metrics: tuple[MetricDefinition, ...] = Field(min_length=1)
    applicable_tiers: tuple[EnvironmentTier, ...] = Field(min_length=1)
    created_at: datetime = Field(default_factory=lambda: datetime.now(UTC))

    @field_validator("suite_id", "version", "policy_version")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)

    @model_validator(mode="after")
    def unique_members(self) -> "EvaluationSuite":
        if len({item.case_id for item in self.cases}) != len(self.cases):
            raise ValueError("case_id must be unique")
        if len({item.metric_id for item in self.metrics}) != len(self.metrics):
            raise ValueError("metric_id must be unique")
        return self


class EvaluationSnapshot(GovernanceModel):
    snapshot_id: str = Field(pattern=r"^snapshot-[0-9a-f]{24}$")
    suite_id: str
    suite_version: str
    suite_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    candidate_id: str = Field(pattern=r"^[0-9a-f]{64}$")
    config_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    model_ref: str
    policy_version: str
    code_revision: str
    case_ids: tuple[str, ...] = Field(min_length=1)
    frozen_at: datetime = Field(default_factory=lambda: datetime.now(UTC))

    @field_validator(
        "suite_id", "suite_version", "model_ref", "policy_version", "code_revision"
    )
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)


class SampleResult(GovernanceModel):
    sample_result_id: str
    case_id: str
    metric_id: str
    check_kind: CheckKind
    status: CheckStatus
    numerator: float | None = None
    denominator: float | None = Field(default=None, ge=0)
    evidence_ids: tuple[str, ...] = ()
    public_reason_code: str
    owner_domain: str | None = None

    @field_validator("sample_result_id", "case_id", "metric_id", "public_reason_code")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)

    @model_validator(mode="after")
    def denominator_truth(self) -> "SampleResult":
        if self.denominator == 0 and self.status is not CheckStatus.INDETERMINATE:
            raise ValueError("zero denominator must be indeterminate")
        return self


class SliceMetric(GovernanceModel):
    slice_key: str
    metric_id: str
    passed: int = Field(ge=0)
    total: int = Field(ge=0)
    value: float | None = None

    @model_validator(mode="after")
    def value_truth(self) -> "SliceMetric":
        expected = None if self.total == 0 else self.passed / self.total
        if self.value != expected:
            raise ValueError("slice value must preserve denominator semantics")
        return self


class EvaluationRun(GovernanceModel):
    run_id: str
    tenant_id: str
    snapshot: EvaluationSnapshot
    target_tier: EnvironmentTier
    status: RunStatus
    results: tuple[SampleResult, ...] = ()
    slices: tuple[SliceMetric, ...] = ()
    completion_ratio: float = Field(default=1.0, ge=0, le=1)
    missing_case_ids: tuple[str, ...] = ()
    sample_result_refs: tuple[str, ...] = ()
    executor_version: str = "governance-eval-v1"
    report_ref: str | None = None
    resume_token: str | None = None
    public_reason_code: str = "evaluation-completed"
    started_at: datetime
    completed_at: datetime | None = None
    updated_at: datetime | None = None

    @field_validator("run_id", "tenant_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)

    @field_validator("executor_version", "public_reason_code")
    @classmethod
    def validate_run_ids(cls, value: str) -> str:
        return _id(value)

    @model_validator(mode="after")
    def lifecycle_truth(self) -> "EvaluationRun":
        if self.status is RunStatus.COMPLETED:
            if self.completed_at is None:
                raise ValueError("completed run requires completed_at")
            if self.completion_ratio != 1 or self.missing_case_ids or self.resume_token:
                raise ValueError(
                    "completed run cannot retain missing work or resume token"
                )
        if self.status in {RunStatus.CANCELLED, RunStatus.FAILED}:
            if not self.resume_token:
                raise ValueError("interrupted run requires resume token")
            if self.completion_ratio >= 1 or not self.missing_case_ids:
                raise ValueError("interrupted run must preserve missing work")
        if self.sample_result_refs and self.sample_result_refs != tuple(
            item.sample_result_id for item in self.results
        ):
            raise ValueError("sample_result_refs must match immutable results")
        return self


class GateRule(GovernanceModel):
    rule_id: str
    metric_id: str
    required: bool = True
    minimum: float | None = None
    maximum: float | None = None
    hard_blocker: bool = False

    @field_validator("rule_id", "metric_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)


class GateProfile(GovernanceModel):
    profile_id: str
    version: str
    target_tier: EnvironmentTier
    rules: tuple[GateRule, ...] = Field(min_length=1)
    retention_profile: str | None = None

    @field_validator("profile_id", "version")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _id(value)


class GateException(GovernanceModel):
    exception_id: str
    rule_id: str
    approver_id: str
    reason_code: str
    issued_at: datetime
    expires_at: datetime

    @model_validator(mode="after")
    def valid_period(self) -> "GateException":
        if self.expires_at <= self.issued_at:
            raise ValueError("gate exception expiry must follow issue time")
        return self


class GateDecision(GovernanceModel):
    decision_id: str
    tenant_id: str
    run_id: str
    candidate_id: str = Field(pattern=r"^[0-9a-f]{64}$")
    target_tier: EnvironmentTier
    profile_id: str
    profile_version: str
    status: GateDecisionStatus
    blocker_codes: tuple[str, ...] = ()
    applied_exception_ids: tuple[str, ...] = ()
    decided_at: datetime = Field(default_factory=lambda: datetime.now(UTC))


class ReleaseAdmissionRecord(GovernanceModel):
    admission_id: str
    tenant_id: str
    candidate_id: str = Field(pattern=r"^[0-9a-f]{64}$")
    target_tier: EnvironmentTier
    status: AdmissionState
    approver_id: str
    policy_version: str
    gate_decision_id: str
    issued_at: datetime
    expires_at: datetime
    reason_code: str = "gate-approved"
    revoked_by: str | None = None
    revoked_at: datetime | None = None

    @model_validator(mode="after")
    def expiry_after_issue(self) -> "ReleaseAdmissionRecord":
        if self.expires_at <= self.issued_at:
            raise ValueError("admission expiry must follow issue time")
        return self
