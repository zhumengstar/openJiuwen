"""Source-owned models for rebuildable hybrid-search projections."""

from __future__ import annotations

from datetime import datetime
from enum import StrEnum
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, field_validator

from ..models import EvidenceLocator


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class RetrievalMode(StrEnum):
    KEYWORD = "keyword"
    VECTOR = "vector"
    HYBRID = "hybrid"


class RawDocument(StrictModel):
    """Authorized source material before deterministic projection building."""

    tenant_id: str
    connector_id: str
    source_kind: str
    document_id: str
    source_version: str
    title: str
    content: str
    locator: EvidenceLocator
    observed_at: str
    allowed_principals: tuple[str, ...]
    allowed_purposes: tuple[str, ...] = ("task-discovery",)
    required_scopes: tuple[str, ...] = ("workcase:read",)
    metadata: dict[str, Any] = Field(default_factory=dict)
    withdrawn: bool = False

    @field_validator(
        "tenant_id",
        "connector_id",
        "source_kind",
        "document_id",
        "source_version",
        "title",
        "content",
    )
    @classmethod
    def require_text(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("non-empty source metadata is required")
        return value

    @field_validator("observed_at")
    @classmethod
    def require_observed_at(cls, value: str) -> str:
        value = value.strip()
        try:
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError as exc:
            raise ValueError("observed_at must be an ISO 8601 timestamp") from exc
        if parsed.utcoffset() is None:
            raise ValueError("observed_at must include a UTC offset")
        return value

    @field_validator("allowed_principals")
    @classmethod
    def require_explicit_acl(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        principals = tuple(item.strip() for item in value)
        if not principals or any(not item for item in principals):
            raise ValueError("allowed_principals must be explicitly provided")
        return principals

    @field_validator("locator")
    @classmethod
    def require_locator(cls, value: EvidenceLocator) -> EvidenceLocator:
        locator_fields = (
            value.source_system,
            value.record_id,
            value.location,
            value.source_version,
        )
        for item in locator_fields:
            if not item.strip():
                raise ValueError("complete evidence locator metadata is required")
        return value


class IndexedChunk(StrictModel):
    """One stable, independently authorized search projection record."""

    chunk_id: str
    tenant_id: str
    connector_id: str
    source_kind: str
    document_id: str
    source_version: str
    chunk_ordinal: int = Field(ge=0)
    title: str
    text: str
    content_digest: str
    locator: EvidenceLocator
    observed_at: str
    vector: tuple[float, ...] = ()
    allowed_principals: tuple[str, ...]
    allowed_purposes: tuple[str, ...] = ("task-discovery",)
    required_scopes: tuple[str, ...] = ("workcase:read",)
    metadata: dict[str, Any] = Field(default_factory=dict)
    withdrawn: bool = False


class RetrievalHit(StrictModel):
    chunk: IndexedChunk
    score: float = 0.0
    keyword_rank: int | None = Field(default=None, ge=1)
    vector_rank: int | None = Field(default=None, ge=1)
    reranker_score: float | None = None


class HybridRetrievalProfile(StrictModel):
    profile_version: str = "hybrid-retrieval-v1"
    index_version: str = "hybrid-index-v1"
    mode: RetrievalMode = RetrievalMode.HYBRID
    embedding_dimension: int = Field(default=1024, ge=1)
    top_k: int = Field(default=20, ge=1, le=200)
    rrf_k: int = Field(default=60, ge=1)
    rerank_top_k: int = Field(default=10, ge=0, le=200)
    allow_keyword_fallback: bool = True
    vector_required: bool = False


class ProjectionPublication(StrictModel):
    index_name: str
    index_version: str
    status: str
    received: int = Field(ge=0)
    written: int = Field(ge=0)
    active_index: str | None = None
    reason_code: str = "ok"
