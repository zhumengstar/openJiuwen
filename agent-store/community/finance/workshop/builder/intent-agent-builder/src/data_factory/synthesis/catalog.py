"""Catalog read and candidate xlsx write for FEAT-002."""

from __future__ import annotations

import csv
import json
from pathlib import Path

from openpyxl import Workbook, load_workbook

from data_factory.synthesis.generator import Sample


def load_intent_catalog(path: str | Path) -> list[dict[str, str]]:
    path = Path(path)
    if path.suffix.lower() == ".csv":
        with path.open(newline="", encoding="utf-8-sig") as fh:
            rows = list(csv.DictReader(fh))
        out: list[dict[str, str]] = []
        for row in rows:
            name = str(row.get("intent_name", "")).strip()
            desc = str(row.get("intent_description", "")).strip()
            if not name:
                continue
            out.append({"intent_name": name, "intent_description": desc})
        return out
    if path.suffix.lower() == ".xlsx":
        wb = load_workbook(path, read_only=True, data_only=True)
        ws = wb.active
        rows_iter = ws.iter_rows(values_only=True)
        header = next(rows_iter, None)
        if not header:
            return []
        headers = [str(h).strip() if h is not None else "" for h in header]
        out = []
        for raw in rows_iter:
            if raw is None or all(c is None or str(c).strip() == "" for c in raw):
                continue
            row = {column: ("" if raw[index] is None else str(raw[index])) for index, column in enumerate(headers)}
            name = row.get("intent_name", "").strip()
            if not name:
                continue
            out.append(
                {
                    "intent_name": name,
                    "intent_description": row.get("intent_description", "").strip(),
                }
            )
        return out
    raise ValueError(f"unsupported catalog format: {path}")


def write_candidate_xlsx(path: str | Path, samples: list[Sample]) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.title = "candidates"
    ws.append(["query", "context", "intentlist"])
    for s in samples:
        ws.append([s.query, s.context, json.dumps(list(s.intentlist), ensure_ascii=False)])
    wb.save(path)
    return path


def count_by_intent(samples: list[Sample]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for s in samples:
        key = s.intentlist[0] if s.intentlist else ""
        counts[key] = counts.get(key, 0) + 1
    return counts
