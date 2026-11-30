"""Entry schema checks for user-provided catalog / sample / dataset (L1 §8.1, L2 §6.1 step 4).

Row-level defects found later in inspection are filtered, not failed here.
"""

from __future__ import annotations

import csv
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from openpyxl import load_workbook

_CATALOG_EXTS = {".csv", ".xlsx"}
_TABLE_EXTS = {".xlsx"}


@dataclass(frozen=True)
class EntrySchemaIssue:
    code: str
    message: str


class EntrySchemaError(ValueError):
    def __init__(self, issue: EntrySchemaIssue) -> None:
        super().__init__(issue.message)
        self.issue = issue


def _blank_row(values: list[Any]) -> bool:
    return all(v is None or str(v).strip() == "" for v in values)


def _parse_intentlist_cell(value: Any) -> list[str] | None:
    """Return a list if the cell is a JSON array; None if unparseable."""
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
        return None
    if not isinstance(data, list):
        return None
    return [str(x) for x in data]


def _xlsx_rows(path: Path) -> tuple[list[str], list[list[Any]]]:
    wb = load_workbook(path, read_only=True, data_only=True)
    ws = wb.active
    rows = list(ws.iter_rows(values_only=True))
    if not rows:
        return [], []
    headers = [str(h).strip() if h is not None else "" for h in rows[0]]
    body: list[list[Any]] = []
    for raw in rows[1:]:
        values = list(raw) if raw is not None else []
        if _blank_row(values):
            continue
        body.append(values)
    return headers, body


def _row_map(headers: list[str], values: list[Any]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for index, header in enumerate(headers):
        if not header:
            continue
        out[header] = values[index] if index < len(values) else None
    return out


def check_catalog(path: Path) -> None:
    suffix = path.suffix.lower()
    if suffix not in _CATALOG_EXTS:
        raise EntrySchemaError(
            EntrySchemaIssue(
                "UNSUPPORTED_FORMAT",
                f"Intent catalog extension {suffix or '(none)'} is not supported",
            )
        )
    try:
        if suffix == ".csv":
            with path.open(newline="", encoding="utf-8-sig") as fh:
                reader = csv.DictReader(fh)
                if not reader.fieldnames:
                    raise EntrySchemaError(EntrySchemaIssue("MISSING_FIELD", "Intent catalog is missing a header row"))
                headers = [str(h).strip() for h in reader.fieldnames]
                rows = [dict(row) for row in reader]
        else:
            headers, body = _xlsx_rows(path)
            rows = [_row_map(headers, values) for values in body]
    except EntrySchemaError:
        raise
    except Exception as exc:  # noqa: BLE001 — surface parse errors as failed
        raise EntrySchemaError(
            EntrySchemaIssue("UNPARSEABLE_INPUT", f"Intent catalog could not be parsed: {exc}")
        ) from exc

    needed = {"intent_name", "intent_description"}
    if not needed.issubset(set(headers)):
        raise EntrySchemaError(
            EntrySchemaIssue(
                "MISSING_FIELD",
                "Intent catalog must include intent_name and intent_description columns",
            )
        )
    data_rows = [row for row in rows if any(str(v or "").strip() for v in row.values())]
    if not data_rows:
        raise EntrySchemaError(EntrySchemaIssue("EMPTY_TABLE", "Intent catalog has no data rows"))
    for row in data_rows:
        name = str(row.get("intent_name") or "").strip()
        desc = str(row.get("intent_description") or "").strip()
        if not name or not desc:
            raise EntrySchemaError(
                EntrySchemaIssue(
                    "CONSTRAINT_VIOLATION",
                    "Intent catalog rows must have non-empty intent_name and intent_description",
                )
            )


def check_sample_table(path: Path, *, kind: str) -> None:
    suffix = path.suffix.lower()
    if suffix not in _TABLE_EXTS:
        raise EntrySchemaError(
            EntrySchemaIssue(
                "UNSUPPORTED_FORMAT",
                f"{kind} extension {suffix or '(none)'} is not supported; expected .xlsx",
            )
        )
    try:
        headers, body = _xlsx_rows(path)
    except Exception as exc:  # noqa: BLE001
        raise EntrySchemaError(EntrySchemaIssue("UNPARSEABLE_INPUT", f"{kind} could not be parsed: {exc}")) from exc

    needed = {"query", "context", "intentlist"}
    if not needed.issubset(set(headers)):
        raise EntrySchemaError(
            EntrySchemaIssue(
                "MISSING_FIELD",
                f"{kind} must include query, context, and intentlist columns",
            )
        )
    if not body:
        raise EntrySchemaError(EntrySchemaIssue("EMPTY_TABLE", f"{kind} has no data rows"))
    for values in body:
        row = _row_map(headers, values)
        query = str(row.get("query") or "").strip()
        intentlist = _parse_intentlist_cell(row.get("intentlist"))
        if not query:
            raise EntrySchemaError(
                EntrySchemaIssue(
                    "CONSTRAINT_VIOLATION",
                    f"{kind} has a row with empty query",
                )
            )
        if intentlist is None or len(intentlist) == 0:
            raise EntrySchemaError(
                EntrySchemaIssue(
                    "CONSTRAINT_VIOLATION",
                    f"{kind} has a row with empty or unparseable intentlist",
                )
            )


def validate_user_entry(
    *,
    catalog: Path | None = None,
    sample: Path | None = None,
    dataset: Path | None = None,
) -> None:
    if catalog is not None:
        check_catalog(catalog)
    if sample is not None:
        check_sample_table(sample, kind="Sample set")
    if dataset is not None:
        check_sample_table(dataset, kind="Dataset")
