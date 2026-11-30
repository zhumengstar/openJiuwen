"""Strict public models for authorized source ingestion."""

from __future__ import annotations

import hashlib
import json
import re
from datetime import datetime
from enum import StrEnum
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator


_IDENTIFIER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")


def canonical_json(value: Any) -> str:
    """Return a stable JSON representation used by public identities."""

    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def stable_id(prefix: str, *parts: object) -> str:
    """Create a deterministic, non-reversible identifier."""

    material = "\x1f".join(str(part) for part in parts)
    digest = hashlib.sha256(material.encode("utf-8")).hexdigest()[:24]
    return f"{prefix}-{digest}"


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class SourceKind(StrEnum):
    MAIL = "mail"
    DOCUMENT = "document"
    NEWS = "news"
    CALENDAR = "calendar"
    TODO = "todo"
    PEOPLE = "people"


class ConnectionLevel(StrEnum):
    REFERENCE = "reference"
    PRODUCTION = "production"


class QueryConnectionLevel(StrEnum):
    """Query bindings include an isolated sandbox level without changing v1 ingestion."""

    REFERENCE = "reference"
    SANDBOX = "sandbox"
    PRODUCTION = "production"


class SourceDatasetMetadata(StrictModel):
    """Safe, non-sensitive overview published with one source capability."""

    snapshot_record_count: int = Field(ge=0)
    record_unit: str
    primary_fields: tuple[str, ...]
    time_coverage_start: str | None = None
    time_coverage_end: str | None = None
    update_cadence: str
    snapshot_version: str
    count_semantics: str


class AccessContext(StrictModel):
    tenant_id: str
    principal_id: str
    purpose: str
    scopes: tuple[str, ...] = ()
    policy_version: str
    request_id: str

    @field_validator(
        "tenant_id", "principal_id", "purpose", "policy_version", "request_id"
    )
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        value = value.strip()
        if not value or value == "*" or not _IDENTIFIER.fullmatch(value):
            raise ValueError("a concrete safe identifier is required")
        return value


def access_scope_id(context: AccessContext) -> str:
    """Hash the authorization context used to isolate cursors and evidence."""

    return stable_id(
        "access",
        context.tenant_id,
        context.principal_id,
        context.purpose,
        context.policy_version,
    )


class FieldMapping(StrictModel):
    standard_field: str
    source_field: str
    required: bool = True

    @field_validator("standard_field", "source_field")
    @classmethod
    def validate_field_name(cls, value: str) -> str:
        value = value.strip()
        if not value or not _IDENTIFIER.fullmatch(value):
            raise ValueError("invalid field name")
        return value


class ConnectorDefinition(StrictModel):
    connector_id: str
    source_kind: SourceKind
    connection_level: ConnectionLevel
    schema_version: str
    mapping_version: str
    authorization_mode: str
    cursor_semantics: str
    mappings: tuple[FieldMapping, ...]
    locator_field: str = "location"
    version_field: str = "version"
    principals_field: str = "allowed_principals"
    purposes_field: str = "allowed_purposes"
    health: str = "ready"
    business_description: str = "未提供业务描述"
    data_scope: str = "未声明数据范围"
    governance_mode: str = "source-owned"
    retrieval_modes: tuple[str, ...] = ("structured",)
    authority_tier: str = "supporting"
    freshness_semantics: str = "source-observed"
    query_profile_version: str = "source-query-v1"

    @field_validator(
        "connector_id",
        "schema_version",
        "mapping_version",
        "authorization_mode",
        "cursor_semantics",
        "locator_field",
        "version_field",
        "principals_field",
        "purposes_field",
    )
    @classmethod
    def validate_safe_text(cls, value: str) -> str:
        value = value.strip()
        if not value or not _IDENTIFIER.fullmatch(value):
            raise ValueError("invalid connector metadata")
        return value

    def validation_errors(self) -> tuple[str, ...]:
        errors: list[str] = []
        required = {item.standard_field for item in self.mappings if item.required}
        if not {"record_id", "workcase_key", "observed_at"}.issubset(required):
            errors.append("required_mapping_missing")
        if not self.authorization_mode:
            errors.append("authorization_semantics_missing")
        if self.health != "ready":
            errors.append("connector_unhealthy")
        if self.connection_level is ConnectionLevel.PRODUCTION:
            if self.authorization_mode != "source-enforced":
                errors.append("production_authorization_unverified")
            if self.cursor_semantics == "none":
                errors.append("production_cursor_unverified")
        return tuple(errors)

    @property
    def publish_status(self) -> str:
        if self.validation_errors():
            return "blocked"
        return self.connection_level.value


class SourceCapability(StrictModel):
    """Credential-free, access-filtered description of one query source."""

    connector_id: str
    source_kind: str
    business_description: str
    data_scope: str
    governance_mode: str
    retrieval_modes: tuple[str, ...]
    authority_tier: str
    freshness_semantics: str
    authorization_mode: str
    connection_level: QueryConnectionLevel
    health: str = "ready"
    schema_version: str = "source-query-provider-v1"
    index_version: str = "reference-index-v1"
    profile_version: str = "source-query-v1"
    required_scopes: tuple[str, ...] = ("workcase:read",)
    supported_filter_keys: tuple[str, ...] = ()
    supported_sort_modes: tuple[str, ...] = ()
    dataset_metadata: SourceDatasetMetadata | None = None

    @property
    def queryable(self) -> bool:
        return self.health == "ready"

    def visible_to(self, context: "AccessContext") -> bool:
        return self.queryable and set(self.required_scopes) <= set(context.scopes)


class AuthorizedSourceQuery(StrictModel):
    """One authorized, bounded source call created by the server runtime."""

    request_id: str
    query_id: str
    subquestion_id: str
    round_id: str
    attempt_key: str
    connector_id: str
    context: AccessContext
    query_expression: str
    filters: dict[str, Any] = Field(default_factory=dict)
    sort_mode: str | None = None
    limit: int = Field(default=10, ge=1, le=100)
    deadline_ms: int = Field(default=3000, ge=500, le=120000)
    budget_ref: str = "query-budget-v1"


NEWS_FILTER_KEYS = (
    "published_from",
    "published_before",
    "organization",
    "person",
    "topic",
)


class NewsQueryFilters(StrictModel):
    """Required news filters; the time window is [from, before)."""

    published_from: str | None = None
    published_before: str | None = None
    organization: str | None = None
    person: str | None = None
    topic: str | None = None

    @field_validator("published_from", "published_before")
    @classmethod
    def require_aware_timestamp(cls, value: str | None) -> str | None:
        if value is None:
            return None
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if parsed.utcoffset() is None:
            raise ValueError("news filter timestamp requires UTC offset")
        return value

    @field_validator("organization", "person", "topic")
    @classmethod
    def require_bounded_text(cls, value: str | None) -> str | None:
        if value is None:
            return None
        value = value.strip()
        if not value or len(value) > 128:
            raise ValueError("news filter text must be non-empty and bounded")
        return value

    @model_validator(mode="after")
    def require_valid_window(self) -> "NewsQueryFilters":
        if (self.published_from is None) != (self.published_before is None):
            raise ValueError("news filter interval requires both bounds")
        if self.published_from and self.published_before:
            start = datetime.fromisoformat(self.published_from.replace("Z", "+00:00"))
            end = datetime.fromisoformat(self.published_before.replace("Z", "+00:00"))
            if start >= end:
                raise ValueError("news filter interval must be increasing")
        return self

    def active(self) -> dict[str, str]:
        return self.model_dump(exclude_none=True)


class SourceQueryCandidate(StrictModel):
    candidate_id: str
    doc_id: str
    connector_id: str
    source_kind: str
    title: str
    summary: str
    locator: EvidenceLocator
    source_version: str
    score: float = 0.0
    observed_at: str | None = None
    valid_from: str | None = None
    valid_to: str | None = None
    content_digest: str
    entities: tuple[str, ...] = ()
    attributes: dict[str, Any] = Field(default_factory=dict)


class RetrievalStageReceipt(StrictModel):
    """Public-safe facts for one retrieval stage; never contains source text."""

    stage: str
    status: str
    elapsed_ms: int = Field(default=0, ge=0)
    input_count: int = Field(default=0, ge=0)
    output_count: int = Field(default=0, ge=0)
    provider: str | None = None
    model: str | None = None
    index_version: str | None = None
    profile_version: str | None = None
    reason_code: str = "ok"


class SourceQueryReceipt(StrictModel):
    receipt_id: str
    request_id: str
    subquestion_id: str
    round_id: str
    connector_id: str
    source_kind: str
    status: str
    connection_level: QueryConnectionLevel
    health: str
    authorized_recalled: int = 0
    returned_candidates: int = 0
    elapsed_ms: int = 0
    source_version: str
    index_version: str
    retryable: bool = False
    reason_code: str = "ok"
    retrieval_stages: tuple[RetrievalStageReceipt, ...] = ()
    applied_filters: dict[str, str] = Field(default_factory=dict)
    applied_sort_mode: str | None = None
    query_time_context: dict[str, str] = Field(default_factory=dict)


class SourceQueryResult(StrictModel):
    candidates: tuple[SourceQueryCandidate, ...] = ()
    receipt: SourceQueryReceipt


class AuthorizationDecision(StrictModel):
    granted: bool
    decision_source: str
    policy_version: str
    visible_fields: tuple[str, ...] = ()
    reason_code: str


class EvidenceLocator(StrictModel):
    source_system: str
    record_id: str
    location: str
    source_version: str


class MappedField(StrictModel):
    value: Any
    source_field: str
    source_location: str


class MappingPreview(StrictModel):
    connector_id: str
    granted: bool
    mapped_fields: dict[str, MappedField] = Field(default_factory=dict)
    missing_required: tuple[str, ...] = ()
    status: str
    reason_code: str


class AuthorizedRecordEnvelope(StrictModel):
    envelope_id: str
    tenant_id: str
    access_scope: str
    connector_id: str
    source_record_id: str
    source_kind: SourceKind
    source_version: str
    business_key: str
    locator: EvidenceLocator
    effective_from: str | None = None
    effective_to: str | None = None
    observed_at: str
    authorization: AuthorizationDecision
    mapped_fields: dict[str, MappedField]
    payload: dict[str, Any]
    content_digest: str
    supersedes: str | None = None
    withdrawn: bool = False


class RejectedRecord(StrictModel):
    record_digest: str
    reason_code: str


class AuthorizedChangeSet(StrictModel):
    connector_id: str
    cursor_before: int
    cursor_after: int
    envelopes: tuple[AuthorizedRecordEnvelope, ...]
    rejected: tuple[RejectedRecord, ...]
    status: str
    reason_code: str = "ok"


class IngestionBatchResult(StrictModel):
    batch_id: str
    operation_key: str
    connector_id: str
    mapping_version: str
    cursor_before: int
    cursor_after: int
    status: str
    read_count: int
    authorized_count: int
    rejected_count: int
    written_count: int
    conflict_count: int
    failure_scope: tuple[str, ...] = ()
    recovery_actions: tuple[str, ...] = ()
    started_at: str
    completed_at: str
    replayed: bool = False
