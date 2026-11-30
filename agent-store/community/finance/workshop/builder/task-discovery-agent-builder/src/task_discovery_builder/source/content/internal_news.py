"""Complete-batch adapter for raw internal-news records."""

from __future__ import annotations

import hashlib
from datetime import datetime
from typing import Protocol

from pydantic import field_validator, model_validator

from ..models import EvidenceLocator, QueryConnectionLevel, StrictModel, canonical_json
from .models import ContentRecordStatus, ContentSourceRecord, ContentSourceSnapshot


def _timestamp(value: str, field_name: str) -> str:
    value = value.strip()
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError(f"{field_name} must be an ISO 8601 timestamp") from exc
    if parsed.utcoffset() is None:
        raise ValueError(f"{field_name} must include a UTC offset")
    return value


class InternalNewsRecord(StrictModel):
    doc_id: str
    title: str
    body: str = ""
    published_at: str
    observed_at: str
    organization: str
    source_version: str
    allowed_principals: tuple[str, ...]
    allowed_purposes: tuple[str, ...] = ("task-discovery",)
    required_scopes: tuple[str, ...] = ("workcase:read",)
    status: ContentRecordStatus = ContentRecordStatus.ACTIVE
    source_uri: str
    category: str | None = None

    @field_validator("doc_id", "title", "organization", "source_uri")
    @classmethod
    def require_text(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("internal news metadata must be non-empty")
        return value

    @field_validator("source_version")
    @classmethod
    def require_version(cls, value: str) -> str:
        value = value.strip()
        if not value.isdecimal() or int(value) < 1 or str(int(value)) != value:
            raise ValueError("source_version must be a positive decimal integer")
        return value

    @field_validator("published_at", "observed_at")
    @classmethod
    def require_timestamp(cls, value: str, info) -> str:  # type: ignore[no-untyped-def]
        return _timestamp(value, info.field_name)

    @field_validator("allowed_principals")
    @classmethod
    def require_acl(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        principals = tuple(item.strip() for item in value)
        if not principals or any(not item for item in principals):
            raise ValueError("allowed_principals must be explicitly provided")
        return principals

    @model_validator(mode="after")
    def require_active_body(self) -> "InternalNewsRecord":
        if self.status is ContentRecordStatus.ACTIVE and not self.body.strip():
            raise ValueError("active internal news requires a body")
        return self


class InternalNewsPage(StrictModel):
    snapshot_token: str
    records: tuple[InternalNewsRecord, ...] = ()
    next_cursor: str | None = None

    @field_validator("snapshot_token")
    @classmethod
    def require_token(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("snapshot_token is required")
        return value


class InternalNewsPageProvider(Protocol):
    connection_level: QueryConnectionLevel | str

    def fetch_page(self, cursor: str | None, limit: int) -> InternalNewsPage:
        ...


class InternalNewsContentSource:
    def __init__(
        self,
        *,
        tenant_id: str,
        source_id: str,
        provider: InternalNewsPageProvider,
        source_kind: str = "news",
        page_size: int = 100,
        max_pages: int = 100,
        max_records: int = 10_000,
    ) -> None:
        if page_size < 1 or max_pages < 1 or max_records < 1:
            raise ValueError("internal news resource limits must be positive")
        self.tenant_id = tenant_id
        self.source_id = source_id
        self.source_kind = source_kind
        self.provider = provider
        self.connection_level = provider.connection_level
        self.page_size = page_size
        self.max_pages = max_pages
        self.max_records = max_records

    def load_snapshot(self) -> ContentSourceSnapshot:
        cursor: str | None = None
        seen_cursors: set[str] = set()
        snapshot_token: str | None = None
        by_id: dict[str, InternalNewsRecord] = {}
        for _page_number in range(1, self.max_pages + 1):
            page = self.provider.fetch_page(cursor, self.page_size)
            if snapshot_token is None:
                snapshot_token = page.snapshot_token
            elif page.snapshot_token != snapshot_token:
                raise ValueError("internal-news-snapshot-token-changed")
            for item in page.records:
                existing = by_id.get(item.doc_id)
                if existing is not None and existing != item:
                    raise ValueError("internal-news-conflicting-duplicate")
                by_id[item.doc_id] = item
                if len(by_id) > self.max_records:
                    raise ValueError("internal-news-record-limit-exceeded")
            if page.next_cursor is None:
                break
            if page.next_cursor in seen_cursors or page.next_cursor == cursor:
                raise ValueError("internal-news-cursor-cycle")
            seen_cursors.add(page.next_cursor)
            cursor = page.next_cursor
        else:
            raise ValueError("internal-news-page-limit-exceeded")

        if snapshot_token is None:
            raise ValueError("internal-news-empty-pagination")
        records = tuple(self._convert(item) for _, item in sorted(by_id.items()))
        observed_at = max(
            (
                datetime.fromisoformat(item.observed_at.replace("Z", "+00:00"))
                for item in by_id.values()
            ),
            default=datetime.fromisoformat("1970-01-01T00:00:00+00:00"),
        ).isoformat()
        digest = hashlib.sha256(
            canonical_json(
                [
                    (doc_id, item.model_dump(mode="json"))
                    for doc_id, item in sorted(by_id.items())
                ]
            ).encode("utf-8")
        ).hexdigest()
        token_digest = hashlib.sha256(snapshot_token.encode("utf-8")).hexdigest()
        return ContentSourceSnapshot(
            tenant_id=self.tenant_id,
            source_id=self.source_id,
            source_kind=self.source_kind,
            snapshot_id=f"news-{token_digest[:12]}-{digest[:16]}",
            observed_at=observed_at,
            records=records,
        )

    def _convert(self, item: InternalNewsRecord) -> ContentSourceRecord:
        metadata = {
            "published_at": item.published_at,
            "organization": item.organization,
            "source_uri": item.source_uri,
            "category": item.category,
        }
        present_metadata = {key: value for key, value in metadata.items() if value is not None}
        return ContentSourceRecord(
            tenant_id=self.tenant_id,
            source_id=self.source_id,
            source_kind=self.source_kind,
            group_id=item.doc_id,
            record_id=item.doc_id,
            source_version=item.source_version,
            title=item.title,
            content=item.body,
            locator=EvidenceLocator(
                source_system=self.source_id,
                record_id=item.doc_id,
                location=item.source_uri,
                source_version=item.source_version,
            ),
            observed_at=item.observed_at,
            allowed_principals=item.allowed_principals,
            allowed_purposes=item.allowed_purposes,
            required_scopes=item.required_scopes,
            metadata=present_metadata,
            status=item.status,
        )
