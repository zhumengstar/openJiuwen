"""Deterministic de-duplication, relevance filtering, and fusion."""

from __future__ import annotations

import hashlib
import re

from .models import SearchCandidate


WEAK_RELEVANCE_TERMS = {
    "人员",
    "研发",
    "开发",
    "服务",
    "安排",
    "时间",
    "会议",
    "活动",
    "工作",
    "要求",
    "通知",
    "查询",
}


def _is_strong_term(keyword: str) -> bool:
    return keyword not in WEAK_RELEVANCE_TERMS and (
        len(keyword) >= 2 or bool(re.search(r"[A-Za-z0-9]", keyword))
    )


def _fingerprint(candidate: SearchCandidate) -> str:
    normalized = re.sub(r"[^0-9A-Za-z\u4e00-\u9fff]", "", candidate.title + candidate.summary).lower()
    return hashlib.sha256(normalized.encode("utf-8")).hexdigest()


def deduplicate(candidates: list[SearchCandidate]) -> tuple[list[SearchCandidate], int, int]:
    by_doc: dict[str, SearchCandidate] = {}
    for candidate in candidates:
        current = by_doc.get(candidate.doc_id)
        if current is None or candidate.score > current.score:
            by_doc[candidate.doc_id] = candidate
    by_content: dict[str, SearchCandidate] = {}
    for candidate in by_doc.values():
        fingerprint = _fingerprint(candidate)
        current = by_content.get(fingerprint)
        if current is None or candidate.score > current.score:
            by_content[fingerprint] = candidate
    return list(by_content.values()), len(by_doc), len(by_content)


def score_relevance(candidate: SearchCandidate, keywords: tuple[str, ...]) -> float:
    search_terms = candidate.attributes.get("search_terms", ())
    text = " ".join(
        (candidate.title, candidate.summary, *(str(item) for item in search_terms))
    )
    normalized = tuple(dict.fromkeys(keyword.strip() for keyword in keywords if keyword.strip()))
    hits = tuple(keyword for keyword in normalized if keyword in text)
    if not hits:
        return 0.0
    strong_terms = tuple(keyword for keyword in normalized if _is_strong_term(keyword))
    strong_hits = tuple(keyword for keyword in hits if _is_strong_term(keyword))
    if strong_terms and not strong_hits:
        return 0.0
    if not strong_terms and len(hits) < 2:
        return 0.0
    return min(
        1.0,
        (len(hits) / max(1, len(normalized))) * 0.7 + candidate.score * 0.3,
    )


def filter_and_rank(
    candidates: list[SearchCandidate],
    keywords: tuple[str, ...],
    *,
    threshold: float = 0.18,
    limit: int = 10,
) -> list[SearchCandidate]:
    scored = [
        item.model_copy(update={"score": score_relevance(item, keywords)})
        for item in candidates
    ]
    retained = [item for item in scored if item.score >= threshold]
    return sorted(retained, key=lambda item: (-item.score, item.observed_at or "", item.doc_id))[:limit]
