"""OpenSearch mapping and fail-closed ACL query fragments."""

from __future__ import annotations

from typing import Any

from ..models import AccessContext, NewsQueryFilters


def index_definition(dimension: int) -> dict[str, Any]:
    if dimension < 1:
        raise ValueError("embedding dimension must be positive")
    return {
        "settings": {
            "index": {
                "knn": True,
                "number_of_shards": 1,
                "number_of_replicas": 0,
            }
        },
        "mappings": {
            "dynamic": "strict",
            "properties": {
                "chunk_id": {"type": "keyword"},
                "tenant_id": {"type": "keyword"},
                "connector_id": {"type": "keyword"},
                "source_kind": {"type": "keyword"},
                "document_id": {"type": "keyword"},
                "source_version": {"type": "keyword"},
                "chunk_ordinal": {"type": "integer"},
                "title": {"type": "text"},
                "text": {"type": "text"},
                "content_digest": {"type": "keyword"},
                "locator": {
                    "type": "object",
                    "dynamic": "strict",
                    "properties": {
                        "source_system": {"type": "keyword"},
                        "record_id": {"type": "keyword"},
                        "location": {"type": "keyword", "ignore_above": 2048},
                        "source_version": {"type": "keyword"},
                    },
                },
                "observed_at": {"type": "date", "ignore_malformed": False},
                "vector": {
                    "type": "knn_vector",
                    "dimension": dimension,
                    "method": {
                        "name": "hnsw",
                        "space_type": "cosinesimil",
                        "engine": "lucene",
                    },
                },
                "allowed_principals": {"type": "keyword"},
                "allowed_purposes": {"type": "keyword"},
                "required_scopes": {"type": "keyword"},
                "required_scope_count": {"type": "integer"},
                "metadata": {
                    "type": "object",
                    "dynamic": False,
                    "properties": {
                        "published_at": {"type": "date", "ignore_malformed": False},
                        "organization": {"type": "keyword"},
                        "category": {"type": "keyword"},
                    },
                },
                "withdrawn": {"type": "boolean"},
            },
        },
    }


def authorization_filter(
    context: AccessContext, filters: NewsQueryFilters | None = None
) -> dict[str, Any]:
    """Filter tenant, principal, purpose, scope and withdrawal before recall."""

    clauses: list[dict[str, Any]] = [
        {"term": {"tenant_id": context.tenant_id}},
        {"terms": {"allowed_principals": [context.principal_id, "*"]}},
        {"term": {"allowed_purposes": context.purpose}},
        {
            "terms_set": {
                "required_scopes": {
                    "terms": list(context.scopes),
                    "minimum_should_match_field": "required_scope_count",
                }
            }
        },
        {"term": {"withdrawn": False}},
    ]
    if filters is not None:
        values = filters.active()
        if "published_from" in values:
            clauses.append(
                {"range": {"metadata.published_at": {
                    "gte": values["published_from"], "lt": values["published_before"]
                }}}
            )
        if "organization" in values:
            clauses.append({"term": {"metadata.organization": values["organization"]}})
        for key in ("person", "topic"):
            if key in values:
                clauses.append(
                    {"multi_match": {"query": values[key], "fields": ["title", "text"], "type": "phrase"}}
                )
    return {
        "bool": {
            "filter": clauses
        }
    }
