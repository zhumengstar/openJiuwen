"""Replaceable provider and projection ports for hybrid retrieval."""

from __future__ import annotations

import hashlib
import math
from datetime import datetime
from collections.abc import Callable, Sequence
from threading import RLock
from typing import Protocol

from ..models import AccessContext, NewsQueryFilters, QueryConnectionLevel
from .models import IndexedChunk, ProjectionPublication, RetrievalHit


class EmbeddingProvider(Protocol):
    provider: str
    model: str
    dimension: int
    connection_level: str

    def embed(self, texts: Sequence[str]) -> tuple[tuple[float, ...], ...]:
        ...


class RetrievalReranker(Protocol):
    provider: str
    model: str
    connection_level: QueryConnectionLevel | str

    def rerank(
        self,
        query: str,
        hits: tuple[RetrievalHit, ...],
    ) -> tuple[RetrievalHit, ...]:
        ...


class SearchProjectionStore(Protocol):
    connection_level: QueryConnectionLevel | str

    def bind_read_guard(self, key: tuple[str, str], guard: Callable[[], bool]) -> None:
        ...

    def check_readable(self) -> None:
        ...

    @property
    def read_generation(self) -> tuple[str | None, int]:
        ...

    @property
    def active_index(self) -> str | None:
        ...

    def publish(
        self,
        index_version: str,
        chunks: tuple[IndexedChunk, ...],
    ) -> ProjectionPublication:
        ...

    def keyword_search(
        self,
        query: str,
        context: AccessContext,
        limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        ...

    def vector_search(
        self,
        vector: tuple[float, ...],
        context: AccessContext,
        limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        ...

    def latest_news_search(
        self, query: str, context: AccessContext, limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        ...

    def resolve(
        self,
        chunk_id: str,
        context: AccessContext,
    ) -> IndexedChunk | None:
        ...


def is_authorized(chunk: IndexedChunk, context: AccessContext) -> bool:
    """Apply the same fail-closed ACL semantics in every retrieval branch."""

    if chunk.withdrawn or chunk.tenant_id != context.tenant_id:
        return False
    if "*" not in chunk.allowed_principals and context.principal_id not in chunk.allowed_principals:
        return False
    if context.purpose not in chunk.allowed_purposes:
        return False
    return set(chunk.required_scopes) <= set(context.scopes)


def matches_news_filters(chunk: IndexedChunk, filters: NewsQueryFilters | None) -> bool:
    """Match required news fields before scoring or top-k truncation."""

    if filters is None:
        return True
    values = filters.active()
    if "published_from" in values:
        published = chunk.metadata.get("published_at")
        if not isinstance(published, str):
            return False
        try:
            timestamp = datetime.fromisoformat(published.replace("Z", "+00:00"))
            start = datetime.fromisoformat(values["published_from"].replace("Z", "+00:00"))
            before = datetime.fromisoformat(values["published_before"].replace("Z", "+00:00"))
        except ValueError:
            return False
        if timestamp.utcoffset() is None or not start <= timestamp < before:
            return False
    if "organization" in values and chunk.metadata.get("organization") != values["organization"]:
        return False
    haystack = f"{chunk.title} {chunk.text}"
    return all(values[key] in haystack for key in ("person", "topic") if key in values)


class DeterministicEmbeddingProvider:
    """Dependency-free embedding fake for unit tests and offline development."""

    provider = "deterministic-local"
    model = "hash-embedding-v1"
    connection_level = QueryConnectionLevel.REFERENCE

    def __init__(self, dimension: int = 16) -> None:
        if dimension < 1:
            raise ValueError("dimension must be positive")
        self.dimension = dimension

    def embed(self, texts: Sequence[str]) -> tuple[tuple[float, ...], ...]:
        vectors: list[tuple[float, ...]] = []
        for text in texts:
            values = [0.0] * self.dimension
            for token in text.lower().split():
                digest = hashlib.sha256(token.encode("utf-8")).digest()
                index = int.from_bytes(digest[:4], "big") % self.dimension
                values[index] += -1.0 if digest[4] & 1 else 1.0
            norm = math.sqrt(sum(value * value for value in values)) or 1.0
            vectors.append(tuple(value / norm for value in values))
        return tuple(vectors)


class ProjectionReadBlocked(RuntimeError):
    """The synchronization ledger cannot authorize this projection generation."""


def index_has_version(index: str | None, version: str) -> bool:
    return bool(index and (index.endswith("-" + version) or "-" + version + "-" in index))


class PublicationReadFence:
    """Internal composition hook; consult the durable ledger on every read."""

    def __init__(self) -> None:
        self._read_guards: dict[tuple[str, str], Callable[[], bool]] = {}
        self._publication_lock = RLock()
        self._publication_epoch = 0

    @property
    def read_generation(self) -> tuple[str | None, int]:
        """Physical index plus local epoch; republishing an old index is a new generation."""
        with self._publication_lock:
            return self.active_index, self._publication_epoch

    def bind_read_guard(self, key: tuple[str, str], guard: Callable[[], bool]) -> None:
        self._read_guards[key] = guard

    def _check_readable(self) -> None:
        try:
            readable = all(guard() for guard in tuple(self._read_guards.values()))
        except Exception:
            readable = False
        if not readable:
            raise ProjectionReadBlocked("projection-sync-pending")

    def check_readable(self) -> None:
        self._check_readable()


class InMemorySearchProjection(PublicationReadFence):
    """Authorized deterministic fake with versioned atomic publication."""

    connection_level = QueryConnectionLevel.REFERENCE

    def __init__(self) -> None:
        super().__init__()
        self._indexes: dict[str, dict[str, IndexedChunk]] = {}
        self._active_index: str | None = None

    @property
    def active_index(self) -> str | None:
        return self._active_index

    def publish(
        self,
        index_version: str,
        chunks: tuple[IndexedChunk, ...],
    ) -> ProjectionPublication:
        index_name = f"task-discovery-{index_version}"
        by_id = {chunk.chunk_id: chunk for chunk in chunks}
        if len(by_id) != len(chunks):
            return ProjectionPublication(
                index_name=index_name,
                index_version=index_version,
                status="blocked",
                received=len(chunks),
                written=0,
                active_index=self._active_index,
                reason_code="duplicate-chunk-id",
            )
        with self._publication_lock:
            self._indexes[index_name] = by_id
            self._active_index = index_name
            self._publication_epoch += 1
        return ProjectionPublication(
            index_name=index_name,
            index_version=index_version,
            status="published",
            received=len(chunks),
            written=len(by_id),
            active_index=index_name,
        )

    def keyword_search(
        self,
        query: str,
        context: AccessContext,
        limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        terms = tuple(term.lower() for term in query.replace("+", " ").split() if term)
        scored: list[RetrievalHit] = []
        for chunk in self._authorized(context):
            if not matches_news_filters(chunk, filters):
                continue
            haystack = f"{chunk.title} {chunk.text}".lower()
            score = float(sum(haystack.count(term) for term in terms))
            if score:
                scored.append(RetrievalHit(chunk=chunk, score=score))
        scored.sort(key=lambda item: (-item.score, item.chunk.chunk_id))
        return tuple(
            item.model_copy(update={"keyword_rank": rank})
            for rank, item in enumerate(scored[:limit], start=1)
        )

    def vector_search(
        self,
        vector: tuple[float, ...],
        context: AccessContext,
        limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        scored: list[RetrievalHit] = []
        for chunk in self._authorized(context):
            if not matches_news_filters(chunk, filters):
                continue
            if len(chunk.vector) != len(vector) or not vector:
                continue
            score = sum(left * right for left, right in zip(vector, chunk.vector, strict=True))
            scored.append(RetrievalHit(chunk=chunk, score=score))
        scored.sort(key=lambda item: (-item.score, item.chunk.chunk_id))
        return tuple(
            item.model_copy(update={"vector_rank": rank})
            for rank, item in enumerate(scored[:limit], start=1)
        )

    def latest_news_search(
        self, query: str, context: AccessContext, limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        terms = tuple(term.lower() for term in query.replace("+", " ").split() if term)
        dated: list[tuple[float, IndexedChunk]] = []
        for chunk in self._authorized(context):
            if chunk.source_kind != "news" or not matches_news_filters(chunk, filters):
                continue
            haystack = f"{chunk.title} {chunk.text}".lower()
            if terms and not all(term in haystack for term in terms):
                continue
            published = chunk.metadata.get("published_at")
            if not isinstance(published, str):
                continue
            try:
                stamp = datetime.fromisoformat(published.replace("Z", "+00:00"))
            except ValueError:
                continue
            if stamp.utcoffset() is not None:
                dated.append((stamp.timestamp(), chunk))
        dated.sort(key=lambda pair: (-pair[0], pair[1].chunk_id))
        return tuple(
            RetrievalHit(chunk=chunk, score=1.0 / rank, keyword_rank=rank)
            for rank, (_, chunk) in enumerate(dated[:limit], start=1)
        )

    def resolve(self, chunk_id: str, context: AccessContext) -> IndexedChunk | None:
        self._check_readable()
        if self._active_index is None:
            return None
        chunk = self._indexes[self._active_index].get(chunk_id)
        return chunk if chunk is not None and is_authorized(chunk, context) else None

    def _authorized(self, context: AccessContext) -> tuple[IndexedChunk, ...]:
        self._check_readable()
        if self._active_index is None:
            return ()
        return tuple(
            chunk
            for _, chunk in sorted(self._indexes[self._active_index].items())
            if is_authorized(chunk, context)
        )
