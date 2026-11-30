"""Scheduling-owned Data Factory contracts.

The domain-neutral generation and evaluation models remain in
``finance_builder_base``.  This module only defines the typed Scheduling
extension required by ``scheduling-data-factory/v1``.
"""

from __future__ import annotations

import json
import re
from datetime import datetime
from enum import StrEnum
from hashlib import sha256
from typing import Any, Literal

from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ExtensionModel,
    ResourceRef,
)
from finance_builder_base.data_factory import (
    DeliveryPackage,
    GenerationSpec,
    ProcessingStatus,
)
from finance_builder_base.evaluation import EvaluationCase
from pydantic import Field, model_validator

from .models import BusinessRules, RelationshipGraphDescriptor, ScheduleSystemDescriptor

DATA_FACTORY_CONTRACT_VERSION = "scheduling-data-factory/v1"

_FORBIDDEN_KEY = re.compile(r"(?i)(authorization|cookie|api[_-]?key|access[_-]?token|password|secret)")
_WINDOWS_ABSOLUTE = re.compile(r"^[a-zA-Z]:[\\/]")


def _reject_sensitive_or_host_values(value: Any, *, location: str = "value") -> None:
    """Reject credentials and host absolute paths from persisted case data."""

    if isinstance(value, dict):
        for key, child in value.items():
            if _FORBIDDEN_KEY.search(str(key)):
                raise ValueError(f"{location} contains a credential-like field")
            _reject_sensitive_or_host_values(child, location=f"{location}.{key}")
        return
    if isinstance(value, (list, tuple)):
        for index, child in enumerate(value):
            _reject_sensitive_or_host_values(child, location=f"{location}[{index}]")
        return
    is_text = isinstance(value, str)
    has_posix_or_unc_prefix = is_text and value.startswith(("/", "\\\\"))
    has_windows_absolute_path = is_text and _WINDOWS_ABSOLUTE.match(value) is not None
    if is_text and any((has_posix_or_unc_prefix, has_windows_absolute_path)):
        raise ValueError(f"{location} contains a host absolute path")


class SchedulingScenario(StrEnum):
    QUERY = "query"
    GET = "get"
    CREATE = "create"
    UPDATE = "update"
    DELETE = "delete"
    TIMED = "timed"
    ALL_DAY = "all-day"
    TIMEZONE = "timezone"
    OVERLAP = "overlap"
    MULTITURN = "multiturn"
    AMBIGUITY = "ambiguity"
    CONFLICT = "conflict"
    VERSION_CONFLICT = "version-conflict"
    KNOWLEDGE = "knowledge"
    PERMISSION = "permission"
    DOWNSTREAM_FAILURE = "downstream-failure"
    UNKNOWN_RESULT = "unknown-result"
    MULTI_OPERATION = "multi-operation"
    IDENTITY_ISOLATION = "identity-isolation"
    COLLABORATION = "collaboration"


class FixtureActionKind(StrEnum):
    CREATE_SCHEDULE = "create-schedule"
    CREATE_FOREIGN_SCHEDULE = "create-foreign-schedule"
    CONFIGURE_SCHEDULE_FAULT = "configure-schedule-fault"
    ADVANCE_SCHEDULE_VERSION = "advance-schedule-version"
    DELETE_SCHEDULE = "delete-schedule"
    RESET_SCOPE = "reset-scope"
    SET_FROZEN_CLOCK = "set-frozen-clock"
    VERIFY_SCHEDULE_STATE = "verify-schedule-state"
    VERIFY_TOOL_TRACE = "verify-tool-trace"
    VERIFY_KNOWLEDGE_TRACE = "verify-knowledge-trace"
    VERIFY_COLLABORATION = "verify-collaboration"
    VERIFY_SCENARIO = "verify-scenario"


class DatasetPartition(StrEnum):
    TUNING = "tuning"
    BLIND_VALIDATION = "blind-validation"
    CANARY = "canary"


class FixtureAction(ContractModel):
    action: FixtureActionKind
    data: dict[str, Any] = Field(default_factory=dict)

    @model_validator(mode="after")
    def reject_sensitive_data(self) -> FixtureAction:
        _reject_sensitive_or_host_values(self.data, location="fixture.data")
        return self


class SchedulingCaseInput(ContractModel):
    turns: tuple[str, ...] = Field(min_length=1)
    locale: str = Field(default="zh-CN", min_length=2, max_length=20)
    timezone: str = Field(default="Asia/Shanghai", min_length=1, max_length=100)

    @model_validator(mode="after")
    def reject_sensitive_turns(self) -> SchedulingCaseInput:
        _reject_sensitive_or_host_values(self.model_dump(mode="json"), location="input")
        return self


class SchedulingExpected(ContractModel):
    result_code: str | None = Field(default=None, min_length=1, max_length=100)
    facts: dict[str, Any] = Field(default_factory=dict)
    evaluator: Literal[
        "exact",
        "schedule-state",
        "tool-trace",
        "knowledge-trace",
        "collaboration",
        "open-rubric",
    ] = "exact"

    @model_validator(mode="after")
    def reject_sensitive_facts(self) -> SchedulingExpected:
        _reject_sensitive_or_host_values(self.facts, location="expected.facts")
        return self


_WRITE_SCENARIOS = frozenset(
    {
        SchedulingScenario.CREATE,
        SchedulingScenario.UPDATE,
        SchedulingScenario.DELETE,
        SchedulingScenario.TIMED,
        SchedulingScenario.ALL_DAY,
        SchedulingScenario.TIMEZONE,
        SchedulingScenario.MULTITURN,
        SchedulingScenario.CONFLICT,
        SchedulingScenario.VERSION_CONFLICT,
        SchedulingScenario.UNKNOWN_RESULT,
        SchedulingScenario.MULTI_OPERATION,
    }
)


class SchedulingCaseExtension(ExtensionModel):
    extension_type: Literal["scheduling.evaluation-case"] = "scheduling.evaluation-case"
    scenario: SchedulingScenario
    identity_ref: str = Field(min_length=1, max_length=200)
    reference_time: datetime | None = None
    write_allowed: bool = False
    preconditions: tuple[FixtureAction, ...] = ()
    verification: tuple[FixtureAction, ...] = Field(min_length=1)
    cleanup: tuple[FixtureAction, ...] = ()
    tags: tuple[str, ...] = ()
    fixture_scope: str = Field(min_length=1, max_length=100)
    partition: DatasetPartition = DatasetPartition.BLIND_VALIDATION
    semantic_family_id: str = Field(default="legacy", min_length=1, max_length=200)

    @model_validator(mode="after")
    def validate_write_case(self) -> SchedulingCaseExtension:
        if _FORBIDDEN_KEY.search(self.identity_ref):
            raise ValueError("identity_ref may not contain credential material")
        if self.scenario in _WRITE_SCENARIOS:
            if not self.write_allowed:
                raise ValueError("write scenario requires write_allowed=true")
            if not self.cleanup:
                raise ValueError("write scenario requires cleanup actions")
        if self.reference_time is not None and self.reference_time.utcoffset() is None:
            raise ValueError("reference_time must include a UTC offset")
        return self


class SchedulingEvaluationCase(EvaluationCase):
    input: SchedulingCaseInput
    expected: SchedulingExpected
    extension: SchedulingCaseExtension


class SchedulingKnowledgeProbe(ContractModel):
    """A trusted, customer-supplied knowledge question and closed evidence terms."""

    question: str = Field(min_length=1, max_length=1000)
    required_terms: tuple[str, ...] = Field(min_length=1, max_length=20)


class SchedulingGenerationExtension(ExtensionModel):
    extension_type: Literal["scheduling.generation"] = "scheduling.generation"
    coverage_targets: tuple[SchedulingScenario, ...] = Field(min_length=1)
    identity_refs: tuple[str, ...] = Field(min_length=1)
    fixture_capabilities: tuple[FixtureActionKind, ...] = Field(min_length=1)
    knowledge_probes: tuple[SchedulingKnowledgeProbe, ...] = ()

    @model_validator(mode="after")
    def validate_identity_refs(self) -> SchedulingGenerationExtension:
        for identity_ref in self.identity_refs:
            if not identity_ref.strip() or _FORBIDDEN_KEY.search(identity_ref):
                raise ValueError("identity_refs must be opaque non-credential identifiers")
        return self


class SchedulingGenerationRequest(ContractModel):
    contract_version: Literal[DATA_FACTORY_CONTRACT_VERSION] = DATA_FACTORY_CONTRACT_VERSION
    builder_task_id: str = Field(min_length=1, max_length=200)
    generation_id: str = Field(min_length=1, max_length=200)
    goal: str = Field(min_length=1, max_length=2000)
    reference_time: datetime
    spec: GenerationSpec
    relationship_graph: RelationshipGraphDescriptor
    schedule_system: ScheduleSystemDescriptor
    business_rules: BusinessRules | None = None
    extension: SchedulingGenerationExtension
    source_delivery_refs: tuple[ResourceRef, ...] = ()

    @model_validator(mode="before")
    @classmethod
    def restore_typed_spec_extension(cls, value: Any) -> Any:
        if not isinstance(value, dict):
            return value
        spec = value.get("spec")
        if not isinstance(spec, dict):
            return value
        extension = spec.get("extension")
        if isinstance(extension, dict) and extension.get("extension_type") == "scheduling.generation":
            copied = dict(value)
            copied_spec = dict(spec)
            copied_spec["extension"] = SchedulingGenerationExtension.model_validate(extension)
            copied["spec"] = copied_spec
            return copied
        return value

    @model_validator(mode="after")
    def task_ids_match(self) -> SchedulingGenerationRequest:
        if self.spec.task_id != self.builder_task_id:
            raise ValueError("spec.task_id must equal builder_task_id")
        if self.reference_time.utcoffset() is None:
            raise ValueError("reference_time must include a UTC offset")
        return self


class SchedulingDataDelivery(ContractModel):
    contract_version: Literal[DATA_FACTORY_CONTRACT_VERSION] = DATA_FACTORY_CONTRACT_VERSION
    delivery_id: str = Field(min_length=1, max_length=200)
    builder_task_id: str = Field(min_length=1, max_length=200)
    generation_id: str = Field(min_length=1, max_length=200)
    status: ProcessingStatus | Literal["cancelled"]
    package: DeliveryPackage | None = None
    tuning_cases_ref: ResourceRef | None = None
    validation_cases_ref: ResourceRef | None = None
    canary_cases_ref: ResourceRef | None = None
    quality_report_ref: ResourceRef | None = None
    manifest_ref: ResourceRef | None = None
    case_count: int = Field(default=0, ge=0)
    coverage: dict[str, int] = Field(default_factory=dict)
    seed: int | None = None
    generator_version: str = Field(default="verification-rules-v2", min_length=1, max_length=100)
    input_sha256: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")
    content_sha256: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")
    issues: tuple[ErrorDetail, ...] = ()

    @model_validator(mode="after")
    def completed_delivery_is_complete(self) -> SchedulingDataDelivery:
        if self.status is ProcessingStatus.COMPLETED:
            required = (
                self.package,
                self.tuning_cases_ref,
                self.validation_cases_ref,
                self.canary_cases_ref,
                self.quality_report_ref,
                self.manifest_ref,
                self.content_sha256,
            )
            if any(item is None for item in required):
                raise ValueError("completed delivery requires all resources and content hash")
            if self.package is not None and self.package.task_id != self.builder_task_id:
                raise ValueError("package.task_id must equal builder_task_id")
            if self.package is not None and self.package.item_count != self.case_count:
                raise ValueError("package.item_count must equal case_count")
        return self


class SchedulingDataProgress(ContractModel):
    builder_task_id: str = Field(min_length=1, max_length=200)
    generation_id: str = Field(min_length=1, max_length=200)
    stage: Literal[
        "scenario-plan",
        "case-generate",
        "expected-build",
        "safety-validate",
        "quality",
        "dedupe",
        "split",
        "package",
        "completed",
        "cancelled",
    ]
    completed: int = Field(ge=0)
    total: int = Field(ge=0)


def stable_case_id(payload: Any, *, seed: int | None = None) -> str:
    """Create a stable, content-derived Scheduling case identifier."""

    if hasattr(payload, "model_dump"):
        payload = payload.model_dump(mode="json")
    _reject_sensitive_or_host_values(payload, location="case")
    canonical = json.dumps(
        {"contract": DATA_FACTORY_CONTRACT_VERSION, "seed": seed, "payload": payload},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    return f"schedule-{sha256(canonical).hexdigest()[:24]}"


__all__ = [
    "DATA_FACTORY_CONTRACT_VERSION",
    "DatasetPartition",
    "FixtureAction",
    "FixtureActionKind",
    "SchedulingCaseExtension",
    "SchedulingCaseInput",
    "SchedulingDataDelivery",
    "SchedulingDataProgress",
    "SchedulingEvaluationCase",
    "SchedulingExpected",
    "SchedulingGenerationExtension",
    "SchedulingGenerationRequest",
    "SchedulingScenario",
    "stable_case_id",
]
