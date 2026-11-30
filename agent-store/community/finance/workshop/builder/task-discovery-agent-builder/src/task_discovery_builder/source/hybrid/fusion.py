"""Deterministic reciprocal-rank fusion for authorized candidate lists."""

from __future__ import annotations

from .models import RetrievalHit


def rrf_fuse(
    keyword_hits: tuple[RetrievalHit, ...],
    vector_hits: tuple[RetrievalHit, ...],
    *,
    rrf_k: int = 60,
    limit: int = 20,
) -> tuple[RetrievalHit, ...]:
    if rrf_k < 1:
        raise ValueError("rrf_k must be positive")
    combined: dict[str, RetrievalHit] = {}
    scores: dict[str, float] = {}
    for origin, hits in (("keyword", keyword_hits), ("vector", vector_hits)):
        for rank, hit in enumerate(hits, start=1):
            chunk_id = hit.chunk.chunk_id
            current = combined.get(chunk_id, hit)
            update = {
                "keyword_rank": rank if origin == "keyword" else current.keyword_rank,
                "vector_rank": rank if origin == "vector" else current.vector_rank,
            }
            combined[chunk_id] = current.model_copy(update=update)
            scores[chunk_id] = scores.get(chunk_id, 0.0) + 1.0 / (rrf_k + rank)
    ranked = [
        hit.model_copy(update={"score": scores[chunk_id]})
        for chunk_id, hit in combined.items()
    ]
    ranked.sort(key=lambda item: (-item.score, item.chunk.chunk_id))
    return tuple(ranked[:limit])
