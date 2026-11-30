"""Shared similarity recognition (FEAT-004 first delivery)."""

from data_factory.similarity.embedding import HttpEmbedding, MockEmbedding, build_embedder
from data_factory.similarity.engine import (
    NearDupGroup,
    compute_fingerprints,
    run_similarity,
)

__all__ = [
    "HttpEmbedding",
    "MockEmbedding",
    "NearDupGroup",
    "build_embedder",
    "compute_fingerprints",
    "run_similarity",
]
