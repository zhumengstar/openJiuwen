"""OpenSearch implementation of the rebuildable search projection port."""

from __future__ import annotations

import hashlib
import json
from typing import Any

from ..models import AccessContext, NewsQueryFilters, QueryConnectionLevel
from .index_schema import authorization_filter, index_definition
from .models import IndexedChunk, ProjectionPublication, RetrievalHit
from .ports import PublicationReadFence


class OpenSearchProjectionStore(PublicationReadFence):
    """Use only public client APIs and keep client objects inside M1."""

    def __init__(
        self,
        client: Any,
        *,
        alias: str,
        dimension: int,
        connection_level: QueryConnectionLevel | str,
        index_prefix: str = "task-discovery",
    ) -> None:
        super().__init__()
        self.client = client
        self.alias = alias
        self.dimension = dimension
        self.connection_level = QueryConnectionLevel(connection_level)
        self.index_prefix = index_prefix

    @property
    def active_index(self) -> str | None:
        try:
            aliases = self.client.indices.get_alias(name=self.alias)
        except Exception:
            return None
        return sorted(aliases)[0] if aliases else None

    def publish(
        self,
        index_version: str,
        chunks: tuple[IndexedChunk, ...],
    ) -> ProjectionPublication:
        projection_digest = hashlib.sha256(
            json.dumps(
                [
                    chunk.model_dump(mode="json")
                    for chunk in sorted(chunks, key=lambda item: item.chunk_id)
                ],
                ensure_ascii=False,
                separators=(",", ":"),
                sort_keys=True,
            ).encode("utf-8")
        ).hexdigest()[:12]
        index_name = f"{self.index_prefix}-{index_version}-{projection_digest}"
        previous = self.active_index
        try:
            if previous == index_name:
                count = int(self.client.count(index=index_name).get("count", -1))
                if count != len(chunks):
                    raise RuntimeError("published-count-mismatch")
                return ProjectionPublication(
                    index_name=index_name,
                    index_version=index_version,
                    status="published",
                    received=len(chunks),
                    written=len(chunks),
                    active_index=index_name,
                )
            if not self.client.indices.exists(index=index_name):
                self.client.indices.create(
                    index=index_name,
                    body=index_definition(self.dimension),
                )
            operations: list[dict[str, Any]] = []
            for chunk in chunks:
                if len(chunk.vector) != self.dimension:
                    raise ValueError("embedding dimension mismatch")
                operations.extend(
                    (
                        {"index": {"_index": index_name, "_id": chunk.chunk_id}},
                        self._document(chunk),
                    )
                )
            if operations:
                response = self.client.bulk(body=operations, refresh=False)
                if response.get("errors"):
                    raise RuntimeError("bulk-partial-failure")
            self.client.indices.refresh(index=index_name)
            count = int(self.client.count(index=index_name).get("count", -1))
            if count != len(chunks):
                raise RuntimeError("published-count-mismatch")
            with self._publication_lock:
                self.client.indices.update_aliases(
                    body={
                        "actions": [
                            {
                                "remove": {
                                    "index": "*",
                                    "alias": self.alias,
                                    "must_exist": False,
                                }
                            },
                            {"add": {"index": index_name, "alias": self.alias}},
                        ]
                    }
                )
                self._publication_epoch += 1
        except Exception as exc:
            return ProjectionPublication(
                index_name=index_name,
                index_version=index_version,
                status="blocked",
                received=len(chunks),
                written=0,
                active_index=previous,
                reason_code=self._reason(exc),
            )
        return ProjectionPublication(
            index_name=index_name,
            index_version=index_version,
            status="published",
            received=len(chunks),
            written=len(chunks),
            active_index=index_name,
        )

    def keyword_search(
        self,
        query: str,
        context: AccessContext,
        limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        self._check_readable()
        body = {
            "size": limit,
            "query": {
                "bool": {
                    "must": [
                        {
                            "multi_match": {
                                "query": query,
                                "fields": ["title^2", "text"],
                            }
                        }
                    ],
                    "filter": authorization_filter(context, filters)["bool"]["filter"],
                }
            },
        }
        response = self.client.search(index=self.alias, body=body)
        return self._hits(response, branch="keyword")

    def vector_search(
        self,
        vector: tuple[float, ...],
        context: AccessContext,
        limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        self._check_readable()
        if len(vector) != self.dimension:
            raise ValueError("embedding dimension mismatch")
        body = {
            "size": limit,
            "query": {
                "knn": {
                    "vector": {
                        "vector": list(vector),
                        "k": limit,
                        "filter": authorization_filter(context, filters),
                    }
                }
            },
        }
        response = self.client.search(index=self.alias, body=body)
        return self._hits(response, branch="vector")

    def latest_news_search(
        self, query: str, context: AccessContext, limit: int,
        filters: NewsQueryFilters | None = None,
    ) -> tuple[RetrievalHit, ...]:
        self._check_readable()
        body = {
            "size": limit,
            "query": {"bool": {
                "must": [{"multi_match": {"query": query, "fields": ["title^2", "text"]}}],
                "filter": [
                    *authorization_filter(context, filters)["bool"]["filter"],
                    {"term": {"source_kind": "news"}},
                    {"exists": {"field": "metadata.published_at"}},
                ],
            }},
            "sort": [
                {"metadata.published_at": {"order": "desc"}},
                {"chunk_id": {"order": "asc"}},
            ],
        }
        response = self.client.search(index=self.alias, body=body)
        return self._hits(response, branch="keyword")

    def resolve(self, chunk_id: str, context: AccessContext) -> IndexedChunk | None:
        self._check_readable()
        body = {
            "size": 1,
            "query": {
                "bool": {
                    "must": [{"term": {"chunk_id": chunk_id}}],
                    "filter": authorization_filter(context)["bool"]["filter"],
                }
            },
        }
        hits = self.client.search(index=self.alias, body=body).get("hits", {}).get("hits", [])
        self._check_readable()
        return self._chunk(hits[0]["_source"]) if hits else None

    def _hits(self, response: dict[str, Any], *, branch: str) -> tuple[RetrievalHit, ...]:
        self._check_readable()
        hits = response.get("hits", {}).get("hits", [])
        return tuple(
            RetrievalHit(
                chunk=self._chunk(hit["_source"]),
                score=float(hit.get("_score") or 0.0),
                keyword_rank=rank if branch == "keyword" else None,
                vector_rank=rank if branch == "vector" else None,
            )
            for rank, hit in enumerate(hits, start=1)
        )

    @staticmethod
    def _document(chunk: IndexedChunk) -> dict[str, Any]:
        value = chunk.model_dump(mode="json")
        value["required_scope_count"] = len(chunk.required_scopes)
        return value

    @staticmethod
    def _chunk(value: dict[str, Any]) -> IndexedChunk:
        normalized = dict(value)
        normalized.pop("required_scope_count", None)
        return IndexedChunk.model_validate(normalized)

    @staticmethod
    def _reason(exc: Exception) -> str:
        message = str(exc)
        if message in {
            "bulk-partial-failure",
            "published-count-mismatch",
            "embedding dimension mismatch",
        }:
            return message.replace(" ", "-")
        return "projection-publication-failed"
