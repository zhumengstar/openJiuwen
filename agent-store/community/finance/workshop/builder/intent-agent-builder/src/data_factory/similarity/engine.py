"""Near-duplicate grouping via embedding cosine similarity."""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from typing import Any

from data_factory.similarity.embedding import Embedder, build_embedder

DEFAULT_THRESHOLD = 0.85


@dataclass
class NearDupGroup:
    group_id: str
    sample_ids: list[str]


def _cosine(a: list[float], b: list[float]) -> float:
    return sum(x * y for x, y in zip(a, b, strict=True))


def _fingerprint(payload: dict[str, Any]) -> str:
    raw = json.dumps(payload, ensure_ascii=False, sort_keys=True)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]


def compute_fingerprints(
    *,
    sample_ids: list[str],
    queries: list[str],
    similarity_cfg: dict[str, Any],
) -> tuple[str, str]:
    threshold = float(similarity_cfg.get("threshold", DEFAULT_THRESHOLD))
    emb_cfg = similarity_cfg.get("embedding") or {}
    provider = str(emb_cfg.get("provider", similarity_cfg.get("provider", "mock")))
    input_fp = _fingerprint({"ids": sample_ids, "queries": queries})
    config_fp = _fingerprint(
        {
            "threshold": threshold,
            "provider": provider,
            "model": emb_cfg.get("model"),
        }
    )
    return input_fp, config_fp


def run_similarity(
    *,
    sample_ids: list[str],
    queries: list[str],
    similarity_cfg: dict[str, Any],
    embedder: Embedder | None = None,
    produced_by: str = "dedupe",
) -> dict[str, Any]:
    """Return similarity_result dict and groups."""
    if len(sample_ids) != len(queries):
        raise ValueError("sample_ids and queries length mismatch")

    threshold = float(similarity_cfg.get("threshold", DEFAULT_THRESHOLD))
    embedder = embedder or build_embedder(similarity_cfg)
    vectors = embedder.embed(queries) if queries else []

    n = len(sample_ids)
    parent = list(range(n))

    def find(i: int) -> int:
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    def union(i: int, j: int) -> None:
        ri, rj = find(i), find(j)
        if ri != rj:
            parent[max(ri, rj)] = min(ri, rj)

    for i in range(n):
        for j in range(i + 1, n):
            if _cosine(vectors[i], vectors[j]) >= threshold:
                union(i, j)

    buckets: dict[int, list[str]] = {}
    for i, sid in enumerate(sample_ids):
        buckets.setdefault(find(i), []).append(sid)

    groups: list[dict[str, Any]] = []
    for idx, (_, members) in enumerate(sorted(buckets.items()), start=1):
        if len(members) < 2:
            continue
        groups.append({"group_id": f"G{idx}", "sample_ids": sorted(members)})

    input_fp, config_fp = compute_fingerprints(
        sample_ids=sample_ids,
        queries=queries,
        similarity_cfg=similarity_cfg,
    )
    result = {
        "status": "computed",
        "groups": groups,
        "vectors": vectors,
        "input_fingerprint": input_fp,
        "config_fingerprint": config_fp,
        "produced_by": produced_by,
    }
    return result
