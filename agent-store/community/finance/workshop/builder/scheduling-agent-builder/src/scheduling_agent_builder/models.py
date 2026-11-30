"""Stable contracts shared by the Orchestrator and Developer providers."""

from __future__ import annotations

from enum import StrEnum
from pathlib import Path
from typing import Annotated, Literal

from finance_builder_base.contracts import (
    ContractModel,
    ExtensionModel,
    ResourceKind,
)
from finance_builder_base.contracts import ResourceRef as BaseResourceRef
from pydantic import AnyHttpUrl, Field, field_validator, model_validator


class ResourceRef(ContractModel):
    """Scheduling Builder 内部的运行时路径句柄。

    承载构建过程中实际读写的本地文件路径（可以是绝对路径），仅用于包内文件操作。
    它不是面向公共模型的可移植引用：进入 base 契约（Artifact/Manifest/公共消息）前，
    必须通过 :meth:`to_base_resource` 转换为工作区相对引用。
    """

    kind: Literal["filesystem"] = "filesystem"
    uri: str = Field(min_length=1)

    @property
    def path(self) -> Path:
        return Path(self.uri)

    def to_base_resource(self, workspace_root: Path | str) -> BaseResourceRef:
        """转换为 base 的可移植 ResourceRef（工作区相对路径）。

        路径无法约束在 workspace_root 内时抛出 ValueError。
        """
        root = Path(workspace_root).resolve()
        target = self.path.resolve()
        try:
            relative = target.relative_to(root)
        except ValueError:
            msg = f"resource path is outside the workspace root: {self.uri!r}"
            raise ValueError(msg) from None
        return BaseResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator=relative.as_posix(),
        )


class ContractMode(StrEnum):
    STANDARD = "STANDARD"
    ADAPTER_REQUIRED = "ADAPTER_REQUIRED"


class ValidationCheck(StrEnum):
    COMPILE = "COMPILE"
    UNIT_TEST = "UNIT_TEST"
    EXTENSION_PACKAGE = "EXTENSION_PACKAGE"


class SessionStatus(StrEnum):
    CREATED = "CREATED"
    INPUT_REQUIRED = "INPUT_REQUIRED"
    DEVELOPING = "DEVELOPING"
    VALIDATING = "VALIDATING"
    READY_FOR_EVALUATION = "READY_FOR_EVALUATION"
    COMPLETED = "COMPLETED"
    PARTIAL = "PARTIAL"
    FAILED = "FAILED"
    CANCELLED = "CANCELLED"


class NextAction(StrEnum):
    RUN_EVALUATION = "RUN_EVALUATION"
    FIX_INPUT = "FIX_INPUT"
    ARCHITECTURE_REVIEW = "ARCHITECTURE_REVIEW"
    RETRY_DEVELOPER = "RETRY_DEVELOPER"
    NONE = "NONE"


class RelationshipGraphDescriptor(ContractModel):
    base_url: AnyHttpUrl
    schema_ref: str = Field(min_length=1)
    scope_keys: list[str] = Field(min_length=1)
    capabilities: list[str] = Field(default_factory=lambda: ["search", "profile"])


REQUIRED_SCHEDULE_OPERATIONS = frozenset(
    {"query_schedules", "get_schedule", "create_schedule", "update_schedule", "delete_schedule"}
)


class ScheduleSystemDescriptor(ContractModel):
    base_url: AnyHttpUrl
    contract_mode: ContractMode = ContractMode.STANDARD
    operations: list[str]
    adapter_factory: str | None = None

    @field_validator("operations")
    @classmethod
    def operations_are_complete(cls, value: list[str]) -> list[str]:
        missing = REQUIRED_SCHEDULE_OPERATIONS.difference(value)
        if missing:
            raise ValueError(f"missing standard operations: {', '.join(sorted(missing))}")
        return value

    @model_validator(mode="after")
    def custom_contract_has_adapter(self) -> ScheduleSystemDescriptor:
        if self.contract_mode == ContractMode.ADAPTER_REQUIRED and not self.adapter_factory:
            raise ValueError("adapter_factory is required for ADAPTER_REQUIRED")
        return self


class BusinessRules(ContractModel):
    rules: list[str] = Field(default_factory=list)


class SchedulingBuilderExtension(ExtensionModel):
    """Typed Scheduling-owned data carried through the shared extension boundary."""

    extension_type: Literal["scheduling.builder"] = "scheduling.builder"
    relationship_graph_descriptor: RelationshipGraphDescriptor
    schedule_system_descriptor: ScheduleSystemDescriptor
    business_rules: BusinessRules | None = None


class EvaluationFinding(ContractModel):
    finding_id: str = Field(min_length=1, max_length=100)
    category: Literal[
        "PROMPT",
        "SKILL",
        "KNOWLEDGE_USAGE",
        "TOOL_USAGE",
        "ADAPTER",
        "CONFIGURATION",
        "EXTERNAL_INPUT",
        "SOLUTION_GAP",
    ]
    summary: str = Field(min_length=1, max_length=2000)
    evidence_refs: list[ResourceRef] = Field(default_factory=list, max_length=20)


class DeveloperPlan(ContractModel):
    target_areas: list[Literal["configuration", "adapter", "skills", "prompt"]] = Field(
        default_factory=list, max_length=4
    )
    prompt_addendum: str | None = Field(default=None, max_length=4000)
    skill_instructions: list[str] = Field(default_factory=list, max_length=20)
    rationale_summary: str = Field(default="", max_length=1000)


class EditableScope(ContractModel):
    areas: list[Literal["configuration", "adapter", "skills", "prompt"]] = Field(
        default_factory=lambda: ["configuration", "adapter", "skills"]
    )


class LocalValidationCapability(ContractModel):
    checks: list[ValidationCheck] = Field(default_factory=lambda: [ValidationCheck.COMPILE])
    timeout_seconds: Annotated[int, Field(ge=1, le=600)] = 120


class BuilderRequest(ContractModel):
    build_goal: str = Field(min_length=1)
    built_in_solution_ref: ResourceRef
    workspace_root: str = Field(min_length=1)
    relationship_graph_descriptor: RelationshipGraphDescriptor
    schedule_system_descriptor: ScheduleSystemDescriptor
    schedule_contract_ref: str = "standard-schedule-tool-contract/v1"
    identity_contract_ref: str = "tool-identity-context-contract/v1"
    editable_scope: EditableScope = Field(default_factory=EditableScope)
    local_validation_capability: LocalValidationCapability = Field(default_factory=LocalValidationCapability)
    business_rules: BusinessRules | None = None
    evaluation_findings: list[EvaluationFinding] = Field(default_factory=list, max_length=100)
    current_solution_ref: ResourceRef | None = None
    verify_service_connectivity: bool = False

    def to_base_extension(self) -> SchedulingBuilderExtension:
        """Expose domain data through the versioned Base extension contract."""

        return SchedulingBuilderExtension(
            relationship_graph_descriptor=self.relationship_graph_descriptor,
            schedule_system_descriptor=self.schedule_system_descriptor,
            business_rules=self.business_rules,
        )


class InputIssue(ContractModel):
    code: str
    message: str
    field: str | None = None


class SolutionGap(ContractModel):
    code: str
    message: str


class ValidationResult(ContractModel):
    check: ValidationCheck
    passed: bool
    duration_ms: int = Field(ge=0)
    summary: str
    log_ref: ResourceRef | None = None


class DeveloperDelegation(ContractModel):
    builder_session_id: str
    delegation_id: str
    task_goal: str
    built_in_solution_ref: ResourceRef
    current_solution_ref: ResourceRef | None = None
    output_solution_ref: ResourceRef
    authorized_output_root_ref: ResourceRef
    schedule_contract_ref: str = Field(min_length=1)
    identity_contract_ref: str = Field(min_length=1)
    editable_scope: EditableScope
    relationship_graph_descriptor: RelationshipGraphDescriptor
    schedule_system_descriptor: ScheduleSystemDescriptor
    business_rules: BusinessRules | None = None
    evaluation_findings: list[EvaluationFinding] = Field(default_factory=list, max_length=100)
    developer_plan: DeveloperPlan | None = None
    local_validation_capability: LocalValidationCapability


class DeveloperResult(ContractModel):
    delegation_id: str
    updated_solution_ref: ResourceRef | None = None
    change_summary: list[str] = Field(default_factory=list)
    validation_summary: list[ValidationResult] = Field(default_factory=list)
    unverified_items: list[str] = Field(default_factory=list)
    input_issues: list[InputIssue] = Field(default_factory=list)
    solution_gaps: list[SolutionGap] = Field(default_factory=list)
    recommended_next_action: NextAction


class ExtensionBundle(ContractModel):
    package_ref: ResourceRef
    deployment_manifest_ref: ResourceRef
    extension_id: str = Field(min_length=1)
    provider_id: str = Field(min_length=1)
    profiles: list[str] = Field(min_length=1)
    archive_format: Literal["zip"] = "zip"


class DelegationSummary(ContractModel):
    delegation_id: str
    result_ref: ResourceRef
    changes: list[str] = Field(default_factory=list)


class BuildResult(ContractModel):
    builder_session_id: str
    status: SessionStatus
    adapted_solution_ref: ResourceRef | None = None
    extension_bundle: ExtensionBundle | None = None
    delegations: list[DelegationSummary] = Field(default_factory=list)
    validations: list[ValidationResult] = Field(default_factory=list)
    input_issues: list[InputIssue] = Field(default_factory=list)
    solution_gaps: list[SolutionGap] = Field(default_factory=list)
    unverified_items: list[str] = Field(default_factory=list)
    risks: list[str] = Field(default_factory=list)
    recommended_next_action: NextAction
    report_ref: ResourceRef | None = None
