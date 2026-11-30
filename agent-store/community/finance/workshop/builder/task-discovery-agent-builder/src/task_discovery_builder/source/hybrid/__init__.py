"""Hybrid keyword/vector retrieval behind the authorized source boundary."""

from .fusion import rrf_fuse
from .adapter import HybridSourceQueryAdapter
from .ingestion import build_chunks, normalize_content, split_text
from .index_schema import authorization_filter, index_definition
from .models import (
    HybridRetrievalProfile,
    IndexedChunk,
    ProjectionPublication,
    RawDocument,
    RetrievalHit,
    RetrievalMode,
)
from .ports import (
    DeterministicEmbeddingProvider,
    EmbeddingProvider,
    InMemorySearchProjection,
    RetrievalReranker,
    SearchProjectionStore,
    is_authorized,
)
from .opensearch_store import OpenSearchProjectionStore

__all__ = [
    "DeterministicEmbeddingProvider",
    "EmbeddingProvider",
    "HybridRetrievalProfile",
    "HybridSourceQueryAdapter",
    "InMemorySearchProjection",
    "IndexedChunk",
    "OpenSearchProjectionStore",
    "ProjectionPublication",
    "RawDocument",
    "RetrievalHit",
    "RetrievalMode",
    "RetrievalReranker",
    "SearchProjectionStore",
    "build_chunks",
    "authorization_filter",
    "index_definition",
    "is_authorized",
    "normalize_content",
    "rrf_fuse",
    "split_text",
]
