"""Strict public models for deterministic Agent Candidate delivery."""

from __future__ import annotations

import re
from enum import StrEnum
from typing import Literal

from finance_builder_base.contracts import ContractModel
from pydantic import ConfigDict, Field, field_validator, model_serializer, model_validator

from .revision_config import AgentRevisionAsset


_IDENTIFIER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
_VERSION = re.compile(r"^[A-Za-z0-9][A-Za-z0-9.+_-]{0,63}$")
_SHA256 = r"^[0-9a-f]{64}$"
PERSONAL_MEMORY_CAPABILITIES = frozenset({"owner-scoped-cas", "shared-visible"})
PERSON_AUTHORITY_CAPABILITIES = frozenset({"stable-person-id", "current-acl-check"})


class CandidateModel(ContractModel):
    """Immutable, extra-forbid model used by Candidate contracts."""

    model_config = ConfigDict(extra="forbid", validate_assignment=True, frozen=True)


def _safe_identifier(value: str) -> str:
    value = value.strip()
    if not _IDENTIFIER.fullmatch(value):
        raise ValueError("a safe logical identifier is required")
    return value


class CandidateTier(StrEnum):
    REFERENCE = "reference"
    SANDBOX = "sandbox"
    PILOT = "pilot"
    PRODUCTION = "production"


class ValidationStatus(StrEnum):
    VALID = "valid"
    INVALID = "invalid"
    UNVERIFIED = "unverified"


class GateStatus(StrEnum):
    PASSED = "passed"
    FAILED = "failed"
    BLOCKED = "blocked"


class CompatibilitySeverity(StrEnum):
    BLOCKING = "blocking"
    WARNING = "warning"
    INFORMATIONAL = "informational"


class FieldProvenance(CandidateModel):
    field_name: str
    origin: str
    default_value: str | int | float | bool | None = None
    current_value: str | int | float | bool | None = None
    validation_status: ValidationStatus = ValidationStatus.UNVERIFIED
    effective_version: str

    @field_validator("field_name", "origin")
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        return _safe_identifier(value)

    @field_validator("effective_version")
    @classmethod
    def validate_version(cls, value: str) -> str:
        value = value.strip()
        if not _VERSION.fullmatch(value):
            raise ValueError("invalid version")
        return value


class QueryPolicy(CandidateModel):
    profile_id: str
    profile_version: str
    max_rounds: int = Field(default=3, ge=1, le=8)
    provider_budget: int = Field(default=24, ge=1, le=200)
    timeout_ms: int = Field(default=15000, ge=100, le=120000)
    reranker_binding_id: str | None = None
    model_binding_id: str | None = None

    @field_validator("profile_id", "reranker_binding_id", "model_binding_id")
    @classmethod
    def validate_optional_identifier(cls, value: str | None) -> str | None:
        return None if value is None else _safe_identifier(value)


class ConfirmationPolicy(CandidateModel):
    policy_id: str
    high_impact_requires_human: Literal[True] = True
    idempotency_required: Literal[True] = True
    evidence_required: Literal[True] = True

    @field_validator("policy_id")
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        return _safe_identifier(value)


class GuardrailLock(CandidateModel):
    authorization_before_retrieval: Literal[True] = True
    evidence_required: Literal[True] = True
    high_impact_confirmation: Literal[True] = True
    idempotency_required: Literal[True] = True
    connection_tier_enforced: Literal[True] = True
    deny_preview_writes: Literal[True] = True


class ScenarioLock(CandidateModel):
    scenario_id: str
    scenario_version: str
    template_ref: str
    transaction_types: tuple[str, ...] = Field(min_length=1)
    relationships: tuple[str, ...] = Field(min_length=1)
    time_semantics: tuple[str, ...] = Field(min_length=1)
    authority_policy: str
    conflict_policy: str
    query_policy: QueryPolicy
    confirmation_policy: ConfirmationPolicy
    binding_ids: tuple[str, ...] = Field(min_length=1)
    mappings: tuple[FieldProvenance, ...] = Field(min_length=1)
    contract_refs: tuple[str, ...] = Field(min_length=1)

    @field_validator(
        "scenario_id",
        "template_ref",
        "authority_policy",
        "conflict_policy",
    )
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        return _safe_identifier(value)

    @field_validator("scenario_version")
    @classmethod
    def validate_version(cls, value: str) -> str:
        value = value.strip()
        if not _VERSION.fullmatch(value):
            raise ValueError("invalid scenario version")
        return value

    @field_validator(
        "transaction_types",
        "relationships",
        "time_semantics",
        "binding_ids",
        "contract_refs",
    )
    @classmethod
    def validate_identifier_tuple(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(_safe_identifier(item) for item in value)
        if len(set(normalized)) != len(normalized):
            raise ValueError("duplicate logical identifier")
        return normalized

    @model_validator(mode="after")
    def unique_mapping_fields(self) -> "ScenarioLock":
        names = [item.field_name for item in self.mappings]
        if len(names) != len(set(names)):
            raise ValueError("mapping field_name must be unique")
        return self


class LogicalBinding(CandidateModel):
    binding_id: str
    binding_type: str
    purpose: str
    minimum_scopes: tuple[str, ...] = Field(min_length=1)
    connection_tier: CandidateTier
    required_capabilities: tuple[str, ...] = Field(min_length=1)
    provider_version: str
    provider_sha256: str = Field(pattern=_SHA256)

    @field_validator("binding_id", "binding_type", "purpose")
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        return _safe_identifier(value)

    @field_validator("minimum_scopes", "required_capabilities")
    @classmethod
    def validate_identifier_tuple(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(_safe_identifier(item) for item in value)
        if len(set(normalized)) != len(normalized):
            raise ValueError("duplicate binding value")
        return normalized


class BindingLock(CandidateModel):
    lock_version: str = "binding-lock-v1"
    bindings: tuple[LogicalBinding, ...] = Field(min_length=1)

    @model_validator(mode="after")
    def unique_bindings(self) -> "BindingLock":
        ids = [item.binding_id for item in self.bindings]
        if len(ids) != len(set(ids)):
            raise ValueError("binding_id must be unique")
        memory = [item for item in self.bindings if item.binding_type == "personal-memory"]
        authorities = [item for item in self.bindings if item.binding_type == "person-authority"]
        if memory:
            if len(memory) != 1 or len(authorities) != 1:
                raise ValueError("personal memory requires one paired person authority")
            if not PERSONAL_MEMORY_CAPABILITIES.issubset(memory[0].required_capabilities):
                raise ValueError("personal memory binding lacks atomic shared capabilities")
            if not PERSON_AUTHORITY_CAPABILITIES.issubset(authorities[0].required_capabilities):
                raise ValueError("person authority binding lacks current validation capabilities")
            if memory[0].connection_tier != authorities[0].connection_tier:
                raise ValueError("personal memory and person authority tiers differ")
        return self


class RuntimeTarget(CandidateModel):
    target_id: Literal["task-discovery-python-service-v1"] = (
        "task-discovery-python-service-v1"
    )
    runtime_version: str
    runtime_sha256: str = Field(pattern=_SHA256)
    python_requirement: str = ">=3.11"
    api_entrypoint: str = "task_discovery_builder.webui.app:create_app"
    worker_entrypoint: str = "task_discovery_builder.worker:main"
    required_capabilities: tuple[str, ...] = Field(min_length=1)


class FrameworkDependencyLock(CandidateModel):
    """Exact installed distribution identity; not permission to redistribute it."""

    distribution: str
    version: str
    sha256: str = Field(pattern=_SHA256)

    @field_validator("distribution")
    @classmethod
    def validate_distribution(cls, value: str) -> str:
        return _safe_identifier(value)

    @field_validator("version")
    @classmethod
    def validate_locked_version(cls, value: str) -> str:
        if not _VERSION.fullmatch(value):
            raise ValueError("an exact dependency version is required")
        return value


class RuntimeTargetV2(CandidateModel):
    target_id: Literal["task-discovery-openjiuwen-runtime-v1"] = (
        "task-discovery-openjiuwen-runtime-v1"
    )
    agent_core: FrameworkDependencyLock
    agent_runtime: FrameworkDependencyLock
    python_requirement: str = ">=3.12,<3.13"
    agent_entrypoint: str = "task_discovery_builder.query.openjiuwen_workflow:build_round_agent"
    runtime_entrypoint: str = "task_discovery_builder.runtime.__main__:main"
    required_capabilities: tuple[str, ...] = Field(min_length=1)

    @model_validator(mode="after")
    def exact_framework_pair(self) -> "RuntimeTargetV2":
        if self.agent_core.distribution != "openjiuwen":
            raise ValueError("agent-core distribution must be openjiuwen")
        if self.agent_runtime.distribution != "openjiuwen-runtime-service":
            raise ValueError("agent-runtime distribution is invalid")
        if (
            self.agent_core.version != "0.1.18.post1"
            or self.agent_runtime.version != "0.1.1"
        ):
            raise ValueError("unapproved openJiuwen prototype version pair")
        return self


class EvaluationEntry(CandidateModel):
    profile_id: str
    profile_version: str
    command: str

    @field_validator("profile_id")
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        return _safe_identifier(value)


class RollbackDescriptor(CandidateModel):
    target_candidate_id: str | None = Field(default=None, pattern=_SHA256)
    prerequisites: tuple[str, ...] = ()
    required_permission: str = "candidate:activate"
    automatic: Literal[False] = False


class CandidateCore(CandidateModel):
    contract_version: Literal["agent-candidate-package-v1"] = (
        "agent-candidate-package-v1"
    )
    scenario_lock: ScenarioLock
    binding_lock: BindingLock
    guardrails: GuardrailLock = Field(default_factory=GuardrailLock)
    runtime_target: RuntimeTarget
    tier: CandidateTier
    parent_candidate_id: str | None = Field(default=None, pattern=_SHA256)
    evaluation_entry: EvaluationEntry
    rollback: RollbackDescriptor = Field(default_factory=RollbackDescriptor)

    @model_validator(mode="after")
    def candidate_tier_is_buildable(self) -> "CandidateCore":
        if self.tier not in {CandidateTier.REFERENCE, CandidateTier.SANDBOX}:
            raise ValueError("Candidate build tier must be reference or sandbox")
        return self


class CandidateCoreV2(CandidateModel):
    """Separate content-addressed Runtime Candidate; v1 is never upgraded in place."""

    contract_version: Literal["agent-candidate-package-v2"] = (
        "agent-candidate-package-v2"
    )
    scenario_lock: ScenarioLock
    binding_lock: BindingLock
    guardrails: GuardrailLock = Field(default_factory=GuardrailLock)
    runtime_target: RuntimeTargetV2
    tier: CandidateTier
    source_commit: str = Field(pattern=r"^[0-9a-f]{40}$")
    wheel_filename: str = Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9._+-]*\.whl$")
    wheel_sha256: str = Field(pattern=_SHA256)
    parent_candidate_id: str | None = Field(default=None, pattern=_SHA256)
    evaluation_entry: EvaluationEntry
    rollback: RollbackDescriptor = Field(default_factory=RollbackDescriptor)
    revision_asset: AgentRevisionAsset | None = None

    @model_serializer(mode="wrap")
    def preserve_legacy_serialization(self, handler):
        # Omit ONLY this additive field: existing null fields remain identity-bound.
        result = handler(self)
        if self.revision_asset is None:
            result.pop("revision_asset", None)
        return result

    @model_validator(mode="after")
    def candidate_tier_is_buildable(self) -> "CandidateCoreV2":
        if self.tier not in {CandidateTier.REFERENCE, CandidateTier.SANDBOX}:
            raise ValueError("Candidate build tier must be reference or sandbox")
        if self.revision_asset is not None and self.parent_candidate_id is None:
            raise ValueError("revised Candidate requires a parent Candidate")
        return self


class FileDigest(CandidateModel):
    path: str
    media_type: str
    sha256: str = Field(pattern=_SHA256)
    size_bytes: int = Field(ge=0)


class GateResult(CandidateModel):
    gate: str
    status: GateStatus
    code: str
    message: str
    remediation: str | None = None
    duration_ms: int = Field(default=0, ge=0)


class BuildReport(CandidateModel):
    status: GateStatus
    gates: tuple[GateResult, ...]
    candidate_id: str | None = Field(default=None, pattern=_SHA256)

    @model_validator(mode="after")
    def status_matches_gates(self) -> "BuildReport":
        all_passed = bool(self.gates) and all(
            item.status is GateStatus.PASSED for item in self.gates
        )
        if self.status is GateStatus.PASSED and (
            not all_passed or self.candidate_id is None
        ):
            raise ValueError("passed build report requires passed gates and Candidate")
        if self.status is not GateStatus.PASSED and self.candidate_id is not None:
            raise ValueError("non-passed build report cannot identify a Candidate")
        return self


class PreviewCase(CandidateModel):
    case_id: str
    kind: str
    expected: str

    @field_validator("case_id", "kind")
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        return _safe_identifier(value)


class PreviewCaseResult(CandidateModel):
    case_id: str
    status: GateStatus
    actual: str
    stage: str
    evidence_ids: tuple[str, ...] = ()
    write_attempts: int = Field(default=0, ge=0)
    duration_ms: int = Field(default=0, ge=0)


class PreviewReport(CandidateModel):
    connection_tier: CandidateTier
    status: GateStatus
    cases: tuple[PreviewCaseResult, ...] = Field(min_length=1)
    executor: str

    @model_validator(mode="after")
    def status_matches_cases(self) -> "PreviewReport":
        case_ids = [item.case_id for item in self.cases]
        if len(case_ids) != len(set(case_ids)):
            raise ValueError("preview case_id must be unique")
        all_passed = all(item.status is GateStatus.PASSED for item in self.cases)
        if (self.status is GateStatus.PASSED) != all_passed:
            raise ValueError("preview status must match case outcomes")
        return self


class CompatibilityChange(CandidateModel):
    path: str
    severity: CompatibilitySeverity
    summary: str


class CompatibilityReport(CandidateModel):
    base_candidate_id: str | None = Field(default=None, pattern=_SHA256)
    target_candidate_id: str | None = Field(default=None, pattern=_SHA256)
    compatible: bool
    changes: tuple[CompatibilityChange, ...] = ()

    @model_validator(mode="after")
    def compatibility_matches_changes(self) -> "CompatibilityReport":
        has_blocking = any(
            item.severity is CompatibilitySeverity.BLOCKING
            for item in self.changes
        )
        if self.compatible == has_blocking:
            raise ValueError("compatible must be false exactly when blocking changes exist")
        return self


class CandidateManifest(CandidateModel):
    candidate_id: str = Field(pattern=_SHA256)
    core_manifest_sha256: str = Field(pattern=_SHA256)
    core: CandidateCore
    files: tuple[FileDigest, ...] = Field(min_length=1)
    build_status: Literal["verified"] = "verified"
    release_admission_ref: str | None = None

    @model_validator(mode="after")
    def unique_file_paths(self) -> "CandidateManifest":
        paths = [item.path for item in self.files]
        if len(paths) != len(set(paths)):
            raise ValueError("manifest file paths must be unique")
        return self


class CandidateManifestV2(CandidateModel):
    candidate_id: str = Field(pattern=_SHA256)
    core_manifest_sha256: str = Field(pattern=_SHA256)
    core: CandidateCoreV2
    files: tuple[FileDigest, ...] = Field(min_length=1)
    build_status: Literal["verified"] = "verified"
    release_admission_ref: str | None = None

    @model_validator(mode="after")
    def unique_file_paths(self) -> "CandidateManifestV2":
        paths = [item.path for item in self.files]
        if len(paths) != len(set(paths)):
            raise ValueError("manifest file paths must be unique")
        return self


class BuildReceipt(CandidateModel):
    receipt_id: str
    scenario_id: str
    scenario_revision: int = Field(ge=1)
    status: GateStatus
    candidate_id: str | None = Field(default=None, pattern=_SHA256)
    stage: str
    created_at: str
    public_error_code: str | None = None

    @model_validator(mode="after")
    def status_matches_payload(self) -> "BuildReceipt":
        if self.status is GateStatus.PASSED:
            if self.candidate_id is None or self.public_error_code is not None:
                raise ValueError("passed receipt requires only a Candidate identity")
        elif self.candidate_id is not None:
            raise ValueError("failed or blocked receipt cannot identify a Candidate")
        if self.status is GateStatus.FAILED and not self.public_error_code:
            raise ValueError("failed receipt requires a public error code")
        return self


class CandidateArtifact(CandidateModel):
    candidate_id: str = Field(pattern=_SHA256)
    package_locator: str
    archive_locator: str
    manifest: CandidateManifest


class CandidateArtifactV2(CandidateModel):
    candidate_id: str = Field(pattern=_SHA256)
    package_locator: str
    archive_locator: str
    manifest: CandidateManifestV2


class ResolvedBinding(CandidateModel):
    binding_id: str
    connection_tier: CandidateTier
    granted_scopes: tuple[str, ...]
    capabilities: tuple[str, ...]
    provider_version: str
    provider_sha256: str = Field(pattern=_SHA256)


class ReleaseAdmission(CandidateModel):
    admission_id: str
    candidate_id: str = Field(pattern=_SHA256)
    target_tier: CandidateTier
    status: Literal["approved", "revoked", "expired"]
    expires_at: str
    policy_version: str


class LoadResult(CandidateModel):
    candidate_id: str = Field(pattern=_SHA256)
    target_tier: CandidateTier
    status: Literal["loaded"] = "loaded"
    previous_candidate_id: str | None = Field(default=None, pattern=_SHA256)
