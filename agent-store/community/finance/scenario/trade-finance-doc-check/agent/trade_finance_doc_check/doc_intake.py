"""贸融单据入库/抽取（本场景独立实现）。"""

from __future__ import annotations

from typing import Any

from trade_finance_doc_check.doc_intake_core import build_query_with_attachments, extract_bytes


def ingest_files(filename: str, raw: bytes) -> dict[str, Any]:
    item = extract_bytes(filename, raw)
    item["scene"] = "trade-finance-doc-check"
    return item


def compose_review_query(query: str, items: list[dict[str, Any]]) -> str:
    return build_query_with_attachments(query, items)
