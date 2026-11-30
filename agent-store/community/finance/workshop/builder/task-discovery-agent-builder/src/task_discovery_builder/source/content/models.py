"""Strict models for complete content-source snapshots and sync receipts."""

from __future__ import annotations

import hashlib
from datetime import datetime
from enum import StrEnum
from typing import Any

from pydantic import Field, field_validator, model_validator

from ..models import EvidenceLocator, QueryConnectionLevel, StrictModel, canonical_json
from ..hybrid.models import RawDocument


def _aware_timestamp(value: str, field_name: str) -> str:
    value = value.strip()
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError(f"{field_name} must be an ISO 8601 timestamp") from exc
    if parsed.utcoffset() is None:
        raise ValueError(f"{field_name} must include a UTC offset")
    return value


class ContentRecordStatus(StrEnum):
    ACTIVE = "active"
    WITHDRAWN = "withdrawn"


class LedgerPhase(StrEnum):
    PENDING = "pending"
    FINALIZED = "finalized"


class ContentSourceRecord(StrictModel):
    """One independently locatable record from a source-owned document."""

    tenant_id: str
    source_id: str
    source_kind: str
    group_id: str
    record_id: str
    source_version: str
    title: str
    content: str = ""
    locator: EvidenceLocator
    observed_at: str
    allowed_principals: tuple[str, ...]
    allowed_purposes: tuple[str, ...] = ("task-discovery",)
    required_scopes: tuple[str, ...] = ("workcase:read",)
    metadata: dict[str, Any] = Field(default_factory=dict)
    status: ContentRecordStatus = ContentRecordStatus.ACTIVE

    @field_validator(
        "tenant_id",
        "source_id",
        "source_kind",
        "group_id",
        "record_id",
        "title",
    )
    @classmethod
    def require_text(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("non-empty content source metadata is required")
        return value

    @field_validator("source_version")
    @classmethod
    def require_monotonic_version(cls, value: str) -> str:
        value = value.strip()
        if not value.isdecimal() or int(value) < 1 or str(int(value)) != value:
            raise ValueError("source_version must be a positive decimal integer")
        return value

    @field_validator("observed_at")
    @classmethod
    def require_observed_at(cls, value: str) -> str:
        return _aware_timestamp(value, "observed_at")

    @field_validator("allowed_principals")
    @classmethod
    def require_explicit_acl(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        principals = tuple(item.strip() for item in value)
        if not principals or any(not item for item in principals):
            raise ValueError("allowed_principals must be explicitly provided")
        return principals

    @model_validator(mode="after")
    def require_active_content_and_locator(self) -> "ContentSourceRecord":
        if self.status is ContentRecordStatus.ACTIVE and not self.content.strip():
            raise ValueError("active content records require non-empty content")
        locator_fields = (
            self.locator.source_system,
            self.locator.record_id,
            self.locator.location,
            self.locator.source_version,
        )
        for value in locator_fields:
            if not value.strip():
                raise ValueError("complete evidence locator metadata is required")
        if self.locator.source_version != self.source_version:
            raise ValueError("locator source_version must match source_version")
        return self

    @property
    def content_digest(self) -> str:
        payload = {
            "group_id": self.group_id,
            "record_id": self.record_id,
            "source_version": self.source_version,
            "title": self.title,
            "content": self.content,
            "locator": self.locator.model_dump(mode="json"),
            "observed_at": self.observed_at,
            "allowed_principals": self.allowed_principals,
            "allowed_purposes": self.allowed_purposes,
            "required_scopes": self.required_scopes,
            "metadata": self.metadata,
            "status": self.status.value,
        }
        return hashlib.sha256(canonical_json(payload).encode("utf-8")).hexdigest()

    def to_raw_document(self) -> RawDocument:
        if self.status is not ContentRecordStatus.ACTIVE:
            raise ValueError("withdrawn records cannot become active RawDocument objects")
        return RawDocument(
            tenant_id=self.tenant_id,
            connector_id=self.source_id,
            source_kind=self.source_kind,
            document_id=self.record_id,
            source_version=self.source_version,
            title=self.title,
            content=self.content,
            locator=self.locator,
            observed_at=self.observed_at,
            allowed_principals=self.allowed_principals,
            allowed_purposes=self.allowed_purposes,
            required_scopes=self.required_scopes,
            metadata={**self.metadata, "content_group_id": self.group_id},
        )


class ContentSourceSnapshot(StrictModel):
    tenant_id: str
    source_id: str
    source_kind: str
    snapshot_id: str
    observed_at: str
    records: tuple[ContentSourceRecord, ...] = ()

    @field_validator("tenant_id", "source_id", "source_kind", "snapshot_id")
    @classmethod
    def require_text(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("snapshot metadata must be non-empty")
        return value

    @field_validator("observed_at")
    @classmethod
    def require_observed_at(cls, value: str) -> str:
        return _aware_timestamp(value, "observed_at")

    @model_validator(mode="after")
    def validate_records(self) -> "ContentSourceSnapshot":
        seen: set[str] = set()
        for record in self.records:
            if (
                record.tenant_id != self.tenant_id
                or record.source_id != self.source_id
                or record.source_kind != self.source_kind
            ):
                raise ValueError("snapshot records must share tenant/source/source_kind")
            if record.record_id in seen:
                raise ValueError("snapshot record_id values must be unique")
            seen.add(record.record_id)
        return self


class LedgerEntry(StrictModel):
    group_id: str
    source_version: str
    content_digest: str
    status: ContentRecordStatus
    record_ids: tuple[str, ...] = ()


class LedgerState(StrictModel):
    tenant_id: str
    source_id: str
    snapshot_id: str
    snapshot_digest: str
    projection_version: str
    committed_at: str
    phase: LedgerPhase = LedgerPhase.FINALIZED
    entries: tuple[LedgerEntry, ...] = ()


class SourceSyncReceipt(StrictModel):
    source_id: str
    snapshot_id: str
    status: str
    reason_code: str = "ok"
    read_count: int = Field(default=0, ge=0)
    published_count: int = Field(default=0, ge=0)
    withdrawn_count: int = Field(default=0, ge=0)
    unchanged_count: int = Field(default=0, ge=0)
    projection_version: str | None = None
    connection_level: QueryConnectionLevel
    elapsed_ms: int = Field(default=0, ge=0)
