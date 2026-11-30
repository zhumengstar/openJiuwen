"""IO helpers for inspection samples and reports."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from openpyxl import Workbook, load_workbook

from data_factory.inspection.rules import SampleRecord
from data_factory.synthesis.generator import Sample


def intentlist_to_cell(intentlist: list[str]) -> str:
    """Serialize intentlist as a JSON array string (L1 §2.2.1)."""
    return json.dumps(list(intentlist), ensure_ascii=False)


def _parse_intentlist(value: Any) -> list[str]:
    """Parse intentlist cell as a JSON array string only (L1 §2.2.1).

    Non-JSON values yield [] so rule check can reject them; they are not
    silently reinterpreted via Python literals.
    """
    if value is None:
        return []
    if isinstance(value, list):
        return [str(x) for x in value]
    text = str(value).strip()
    if not text:
        return []
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        return []
    if not isinstance(data, list):
        return []
    return [str(x) for x in data]


def load_samples_xlsx(path: str | Path) -> list[SampleRecord]:
    path = Path(path)
    wb = load_workbook(path, read_only=True, data_only=True)
    ws = wb.active
    rows = list(ws.iter_rows(values_only=True))
    if not rows:
        return []
    headers = [str(h).strip() if h is not None else "" for h in rows[0]]
    out: list[SampleRecord] = []
    for idx, raw in enumerate(rows[1:], start=1):
        if raw is None or all(c is None or str(c).strip() == "" for c in raw):
            continue
        row = {header: ("" if raw[index] is None else raw[index]) for index, header in enumerate(headers)}
        out.append(
            SampleRecord(
                row_id=str(idx),
                query=str(row.get("query", "")),
                context="" if row.get("context") is None else str(row.get("context")),
                intentlist=_parse_intentlist(row.get("intentlist")),
                raw={k: ("" if v is None else v) for k, v in row.items()},
            )
        )
    return out


def write_qualified_xlsx(path: str | Path, samples: list[SampleRecord]) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.title = "qualified"
    ws.append(["query", "context", "intentlist"])
    for s in samples:
        ws.append([s.query, s.context, intentlist_to_cell(s.intentlist)])
    wb.save(path)
    return path


def write_inspection_report_xlsx(
    path: str | Path,
    failures: list[dict[str, Any]],
    summary: dict[str, int],
    *,
    qualified_count: int = 0,
    failed_count: int | None = None,
) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    detail = wb.active
    detail.title = "failures"
    detail.append(["row_id", "query", "intentlist", "stage", "reason_code"])
    for f in failures:
        intents = f.get("intentlist") or []
        if not isinstance(intents, list):
            intents = list(intents)
        detail.append(
            [
                f.get("row_id"),
                f.get("query"),
                intentlist_to_cell([str(x) for x in intents]),
                f.get("stage"),
                f.get("reason_code"),
            ]
        )
    summary_ws = wb.create_sheet("summary")
    summary_ws.append(["field", "value"])
    fc = failed_count if failed_count is not None else len(failures)
    summary_ws.append(["qualified_count", qualified_count])
    summary_ws.append(["failed_count", fc])
    for code, count in sorted(summary.items()):
        summary_ws.append([f"reason:{code}", count])
    # also keep reason_code rows readable as category counts
    reason_ws = wb.create_sheet("reason_counts")
    reason_ws.append(["reason_code", "count"])
    for code, count in sorted(summary.items()):
        reason_ws.append([code, count])
    wb.save(path)
    return path


def to_synthesis_samples(records: list[SampleRecord]) -> list[Sample]:
    return [Sample(query=r.query, context=r.context, intentlist=list(r.intentlist)) for r in records]
