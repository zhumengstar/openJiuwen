# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Natural-language ontology evidence retrieval and response contracts."""

from __future__ import annotations

import json
from typing import Any

from ontology.evidence.sqlite_index import SQLiteEvidenceIndex


MAX_QUERY_CHARS = 512
MAX_LIMIT = 10
DEFAULT_LIMIT = 5
MAX_RESPONSE_CHARS = 6000
CATALOG_BUDGET_CHARS = 3000
CATALOG_MESSAGE = (
    "以下是本知识包可枚举的候选清单。enumerated_resources 列出的资源类型已完整枚举，可据此逐项比对；"
    "partial_resources 列出的资源类型规模过大，清单内只包含本次检索的高排序候选，需要完整比对时请收窄查询。"
)


class EvidenceSearchError(ValueError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


class EvidenceSearchService:
    def __init__(
        self,
        index: SQLiteEvidenceIndex,
        *,
        workspace_id: str,
        graph_enabled: bool = False,
        candidate_catalog_enabled: bool = True,
        candidate_catalog_max_entries: int = 40,
        candidate_catalog_max_resource_subjects: int = 60,
    ) -> None:
        self.index = index
        self.workspace_id = str(workspace_id or "").strip()
        if not self.workspace_id:
            raise EvidenceSearchError("INVALID_ARGUMENTS", "workspace_id is required")
        self.graph_enabled = bool(graph_enabled)
        self.candidate_catalog_enabled = bool(candidate_catalog_enabled)
        self.candidate_catalog_max_entries = max(1, int(candidate_catalog_max_entries))
        self.candidate_catalog_max_resource_subjects = max(1, int(candidate_catalog_max_resource_subjects))

    def search(self, *, ontology_id: str, query: str, limit: int = DEFAULT_LIMIT) -> dict[str, Any]:
        normalized_query = str(query or "").strip()
        if not normalized_query or len(normalized_query) > MAX_QUERY_CHARS:
            raise EvidenceSearchError("INVALID_ARGUMENTS", "query length must be between 1 and 512")
        if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= MAX_LIMIT:
            raise EvidenceSearchError("INVALID_ARGUMENTS", "limit must be between 1 and 10")
        metadata = self.index.metadata()
        if str(metadata.get("workspace_id") or "") != self.workspace_id:
            raise EvidenceSearchError("ONTOLOGY_NOT_FOUND", "active index does not belong to workspace")
        if str(metadata["ontology_id"]) != str(ontology_id):
            raise EvidenceSearchError("ONTOLOGY_NOT_FOUND", "active index does not belong to ontology")

        raw_candidates = self.index.search(normalized_query, limit=max(limit * 4, 20))
        if self.graph_enabled and raw_candidates:
            raw_candidates = _with_graph_neighbors(
                self.index,
                raw_candidates,
                limit=max(limit * 4, 20),
            )
        for candidate in raw_candidates:
            candidate["ontology_id"] = metadata["ontology_id"]
        ranked = _rank_candidates(raw_candidates, normalized_query)
        selected = _select_diverse_hits(ranked, limit=limit)
        hits = [_public_hit(item) for item in selected]
        status, result_code = _result_status(ranked)
        response = {
            "contract": "OntologyEvidenceSearch/v1",
            "success": True,
            "status": status,
            "result_code": result_code,
            "ontology_id": metadata["ontology_id"],
            "ontology_version": metadata["ontology_version"],
            "ontology_epoch": metadata["ontology_epoch"],
            "index_generation": metadata["index_generation"],
            "query": normalized_query,
            "retrieval": {
                "mode": "lexical_graph" if self.graph_enabled else "lexical",
                "degraded": False,
                "degraded_channels": [],
                "ranker_version": "evidence-ranker-v1",
            },
            "hits": hits,
            "guidance": _guidance(status),
        }
        catalog = self._candidate_catalog(status=status, result_code=result_code, ranked=ranked, metadata=metadata)
        if catalog:
            response["candidate_catalog"] = catalog
            response["guidance"] = _guidance(status, has_catalog=True)
        _enforce_response_budget(response)
        return response

    def _candidate_catalog(
        self,
        *,
        status: str,
        result_code: str,
        ranked: list[dict[str, Any]],
        metadata: dict[str, Any],
    ) -> dict[str, Any] | None:
        """Return the enumerable answer space when the search did not resolve.

        An ambiguous or empty result means the query was not selective enough,
        not that the package has no answer. Handing the catalog back makes the
        next step evidence instead of persuasion: the caller can compare
        candidates without needing a second discovery round to find them.
        """
        if not self.candidate_catalog_enabled or status not in {"ambiguous", "no_match"}:
            return None
        census = self.index.subject_census()
        if not census:
            return None

        entries: list[dict[str, str]] = []
        enumerated: list[str] = []
        # Smallest resource types first: the budget buys the most complete lists.
        for resource in sorted(census, key=lambda name: (census[name], name)):
            subjects = census[resource]
            if subjects > self.candidate_catalog_max_resource_subjects:
                break
            if subjects > self.candidate_catalog_max_entries - len(entries):
                # A partial list reads as a complete one. Skip the whole type.
                break
            entries.extend(
                {
                    "resource": str(row["resource"]),
                    "key": str(row["resource_key"]),
                    "title": str(row["title"] or ""),
                }
                for row in self.index.subjects(resource, limit=subjects)
            )
            enumerated.append(resource)

        # Resource types too large to enumerate still contribute their best hits.
        seen = {(entry["resource"], entry["key"]) for entry in entries}
        for item in ranked:
            if len(entries) >= self.candidate_catalog_max_entries:
                break
            subject = (str(item["resource"]), str(item["resource_key"]))
            if subject[0] in enumerated or subject in seen:
                continue
            seen.add(subject)
            entries.append(
                {
                    "resource": subject[0],
                    "key": subject[1],
                    "title": str(item.get("title") or ""),
                }
            )

        if not entries:
            return None
        return {
            "reason": result_code,
            "message": CATALOG_MESSAGE,
            "census": dict(sorted(census.items())),
            "enumerated_resources": enumerated,
            "partial_resources": [resource for resource in sorted(census) if resource not in enumerated],
            "entries": entries,
            "truncated": False,
            "next_action": {
                "tool": "ontology_context",
                "arguments_template": {
                    "ontology_id": metadata["ontology_id"],
                    "resource": "<entry.resource>",
                    "key": "<entry.key>",
                    "max_chars": 8000,
                    "response_format": "structured",
                },
            },
        }


def _rank_candidates(items: list[dict[str, Any]], query: str) -> list[dict[str, Any]]:
    ranked: list[dict[str, Any]] = []
    exact_query = query.strip()
    for item in items:
        exact_rank = item.get("exact_rank")
        lexical_rank = item.get("lexical_position")
        score = 0.0
        reasons: list[str] = []
        if exact_rank:
            score += 1.0 / (60 + int(exact_rank))
            if exact_query in {str(item.get("resource_key") or ""), str(item.get("canonical_key") or "")}:
                reasons.append("EXACT_KEY")
            if exact_query == str(item.get("title") or ""):
                reasons.append("EXACT_TITLE")
            if exact_query in {str(value) for value in decode_json_array(item.get("aliases_json"))}:
                reasons.append("EXACT_ALIAS")
        if lexical_rank:
            score += 1.0 / (60 + int(lexical_rank))
            reasons.append("LEXICAL_MATCH")
        graph_rank = item.get("graph_position")
        if graph_rank:
            score += 1.0 / (100 + int(graph_rank))
            reasons.append("GRAPH_NEIGHBOR")
        next_item = dict(item)
        next_item["relevance_score"] = round(min(1.0, score * 31), 6)
        next_item["reason_codes"] = reasons
        ranked.append(next_item)
    ranked.sort(
        key=lambda item: (
            -float(item["relevance_score"]),
            str(item["resource"]),
            str(item["resource_key"]),
            str(item["section_anchor"]),
            str(item["evidence_id"]),
        )
    )
    return ranked


def _select_diverse_hits(items: list[dict[str, Any]], *, limit: int) -> list[dict[str, Any]]:
    """Keep at most two sections for one semantic resource."""
    selected: list[dict[str, Any]] = []
    subject_counts: dict[tuple[str, str], int] = {}
    for item in items:
        subject = (str(item["resource"]), str(item["resource_key"]))
        if subject_counts.get(subject, 0) >= 2:
            continue
        selected.append(item)
        subject_counts[subject] = subject_counts.get(subject, 0) + 1
        if len(selected) >= limit:
            break
    return selected


def _result_status(items: list[dict[str, Any]]) -> tuple[str, str]:
    if not items:
        return "no_match", "NO_EVIDENCE_FOUND"
    exact_subjects = {
        (str(item["resource"]), str(item["resource_key"]))
        for item in items
        if item.get("exact_rank")
    }
    if len(exact_subjects) > 1:
        return "ambiguous", "AMBIGUOUS_EVIDENCE"
    if len(items) > 1 and float(items[0]["relevance_score"]) < float(items[1]["relevance_score"]) * 1.05:
        first = (items[0]["resource"], items[0]["resource_key"])
        second = (items[1]["resource"], items[1]["resource_key"])
        if first != second:
            return "ambiguous", "AMBIGUOUS_EVIDENCE"
    return "resolved", "EVIDENCE_FOUND"


def _public_hit(item: dict[str, Any]) -> dict[str, Any]:
    score = float(item["relevance_score"])
    next_arguments = {
        "ontology_id": item.get("ontology_id") or "",
        "resource": item["resource"],
        "key": item["resource_key"],
        "max_chars": 8000,
        "response_format": "structured",
    }
    if item["section_anchor"] != "_metadata":
        next_arguments["section"] = item["section_anchor"]
    return {
        "evidence_id": item["evidence_id"],
        "resource": item["resource"],
        "key": item["resource_key"],
        "title": item["title"],
        "section": item["section"],
        "section_anchor": item["section_anchor"],
        "chunk_type": item["chunk_type"],
        "snippet": str(item["snippet"])[:420],
        "source_path": item["source_path"],
        "content_hash": "sha256:" + item["content_hash"],
        "relevance_score": score,
        "confidence_band": "high" if score >= 0.8 else "medium" if score >= 0.45 else "low",
        "reason_codes": item["reason_codes"],
        "loaded_before": False,
        "next_action": {
            "tool": "ontology_context",
            "arguments": next_arguments,
        },
    }


def _with_graph_neighbors(
    index: SQLiteEvidenceIndex,
    candidates: list[dict[str, Any]],
    *,
    limit: int,
) -> list[dict[str, Any]]:
    result = list(candidates)
    seen = {int(item["chunk_rowid"]) for item in candidates}
    by_rowid = {int(item["chunk_rowid"]): item for item in result}
    position = 0
    subjects: set[tuple[str, str]] = set()
    for candidate in candidates[:5]:
        subject = (str(candidate["resource"]), str(candidate["resource_key"]))
        if subject in subjects:
            continue
        subjects.add(subject)
        for neighbor in index.linked_candidates(*subject, limit=10):
            rowid = int(neighbor["chunk_rowid"])
            if rowid in seen:
                position += 1
                by_rowid[rowid].setdefault("graph_position", position)
                continue
            position += 1
            item = dict(neighbor)
            item["graph_position"] = position
            result.append(item)
            seen.add(rowid)
            if len(result) >= limit:
                return result
    return result


def _guidance(status: str, *, has_catalog: bool = False) -> dict[str, Any] | None:
    if status == "no_match":
        if has_catalog:
            return {
                "action": "compare_candidate_catalog",
                "message": "检索未命中；candidate_catalog 已列出可枚举的候选，请据此加载详情后再判断是否确实无匹配。",
            }
        return {
            "action": "refine_query_or_load_root",
            "message": "未找到可靠本体证据；请收窄术语或重新加载当前知识包根上下文。",
        }
    if status == "ambiguous":
        if has_catalog:
            return {
                "action": "compare_candidate_catalog",
                "message": "存在多个接近候选；candidate_catalog 已列出可枚举的候选，请据此加载详情后再比对。",
            }
        return {
            "action": "select_candidate",
            "message": "存在多个接近候选；请结合 resource、key 和 section 选择后加载详情。",
        }
    return None


def _demote_truncated_resources(catalog: dict[str, Any], entries: list[dict[str, str]]) -> None:
    """Stop claiming a resource type is fully enumerated once entries were cut.

    ``enumerated_resources`` is what tells the caller a comparison can be
    exhaustive. Trimming for the response budget silently makes that claim
    false, which is the one failure mode the catalog exists to prevent, so any
    type that lost an entry moves to ``partial_resources``.
    """
    census = catalog.get("census") or {}
    surviving: dict[str, int] = {}
    for entry in entries:
        surviving[entry["resource"]] = surviving.get(entry["resource"], 0) + 1
    enumerated = [
        resource
        for resource in (catalog.get("enumerated_resources") or [])
        if surviving.get(resource, 0) >= int(census.get(resource, 0))
    ]
    if enumerated == catalog.get("enumerated_resources"):
        return
    catalog["enumerated_resources"] = enumerated
    catalog["partial_resources"] = [
        resource for resource in sorted(census) if resource not in enumerated
    ]


def _enforce_response_budget(response: dict[str, Any], *, max_chars: int = MAX_RESPONSE_CHARS) -> None:
    catalog = response.get("candidate_catalog")
    # The catalog is only sent when discovery failed, so it gets its own
    # allowance instead of evicting the hits that motivated it.
    limit = max_chars + CATALOG_BUDGET_CHARS if catalog else max_chars

    def size() -> int:
        return len(json.dumps(response, ensure_ascii=False, separators=(",", ":")))

    if size() <= limit:
        return
    if catalog:
        entries = catalog.get("entries") or []
        while size() > limit and entries:
            entries.pop()
            catalog["truncated"] = True
            _demote_truncated_resources(catalog, entries)
        if entries:
            return
        response.pop("candidate_catalog", None)
        limit = max_chars
        if size() <= limit:
            return
    for hit in response.get("hits") or []:
        hit["snippet"] = str(hit.get("snippet") or "")[:240]
    while size() > limit and len(response.get("hits") or []) > 1:
        response["hits"].pop()
    if size() > limit and response.get("hits"):
        response["hits"][0]["snippet"] = str(response["hits"][0].get("snippet") or "")[:120]


def decode_json_array(value: Any) -> list[Any]:
    try:
        parsed = json.loads(str(value or "[]"))
    except json.JSONDecodeError:
        return []
    return parsed if isinstance(parsed, list) else []
