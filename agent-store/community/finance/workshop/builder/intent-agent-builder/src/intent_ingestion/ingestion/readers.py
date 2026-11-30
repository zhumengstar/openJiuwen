"""CSV, Excel, and optional-material reading without a plugin registry."""

from __future__ import annotations

import csv
from collections.abc import Iterable
from pathlib import Path
from typing import Any

from openpyxl import load_workbook

from ..models import InputIssue, IntentRecord

REQUIRED_FIELDS = ("intent_name", "intent_description", "layer")


def read_intent_list(
    path: str | Path,
) -> tuple[list[IntentRecord], dict[str, Any]]:
    """Read and minimally validate an Intent CSV or Excel workbook."""

    source = Path(path)
    _require_readable_file(source, "intent_list")
    suffix = source.suffix.lower()

    if suffix == ".csv":
        header, rows = _read_csv(source)
        worksheet = None
    elif suffix == ".xlsx":
        header, rows, worksheet = _read_excel(source)
    else:
        raise InputIssue(
            material="intent_list",
            location=str(source),
            reason=f"unsupported file type: {suffix or 'no extension'}",
            action="upload a .csv or .xlsx Intent list",
        )

    records = _normalize_rows(header, rows, source)
    summary: dict[str, Any] = {
        "format": suffix.removeprefix("."),
        "row_count": len(records),
        "required_fields": list(REQUIRED_FIELDS),
    }
    if worksheet is not None:
        summary["worksheet"] = worksheet
    return records, summary


def validate_optional_material(
    path: str | Path,
    *,
    material: str,
    allowed_suffixes: Iterable[str],
) -> Path:
    """Check only the file-level contract of an optional material."""

    source = Path(path)
    _require_readable_file(source, material)
    allowed = {suffix.lower() for suffix in allowed_suffixes}
    if source.suffix.lower() not in allowed:
        expected = ", ".join(sorted(allowed))
        raise InputIssue(
            material=material,
            location=str(source),
            reason=f"unsupported file type: {source.suffix or 'no extension'}",
            action=f"upload {material} using one of: {expected}",
        )
    try:
        content = source.read_text(encoding="utf-8-sig")
    except (OSError, UnicodeError) as exc:
        raise InputIssue(
            material=material,
            location=str(source),
            reason=f"file is not readable as UTF-8 text: {exc}",
            action=f"save {material} as UTF-8 text and upload it again",
        ) from exc
    if not content.strip():
        raise InputIssue(
            material=material,
            location=str(source),
            reason="file is empty",
            action=f"add content to {material} and upload it again",
        )
    return source


def _require_readable_file(path: Path, material: str) -> None:
    if not path.is_file():
        raise InputIssue(
            material=material,
            location=str(path),
            reason="file does not exist or is not a regular file",
            action=f"upload a readable {material} file",
        )


def _read_csv(path: Path) -> tuple[list[str], list[list[Any]]]:
    try:
        with path.open("r", encoding="utf-8-sig", newline="") as handle:
            rows = list(csv.reader(handle))
    except (OSError, UnicodeError, csv.Error) as exc:
        raise InputIssue(
            material="intent_list",
            location=str(path),
            reason=f"CSV cannot be read: {exc}",
            action="save the CSV as UTF-8 and upload it again",
        ) from exc
    return _split_header(rows, path)


def _read_excel(path: Path) -> tuple[list[str], list[list[Any]], str]:
    try:
        workbook = load_workbook(path, read_only=True, data_only=True)
    # openpyxl exposes different ordinary exceptions for different forms of
    # malformed OOXML. Keep the external-file boundary stable for callers.
    except Exception as exc:
        raise InputIssue(
            material="intent_list",
            location=str(path),
            reason=f"Excel workbook cannot be read: {exc}",
            action="repair the .xlsx workbook and upload it again",
        ) from exc

    try:
        populated: list[tuple[str, list[list[Any]]]] = []
        for worksheet in workbook.worksheets:
            rows: list[list[Any]] = []
            for row in worksheet.iter_rows(values_only=True):
                row_values = list(row)
                if any(_text(value) for value in row_values):
                    rows.append(row_values)
            if rows:
                populated.append((worksheet.title, rows))
    finally:
        workbook.close()

    if not populated:
        raise InputIssue(
            material="intent_list",
            location=str(path),
            reason="Excel workbook contains no data rows",
            action="add one worksheet with an Intent header and data rows",
        )
    if len(populated) > 1:
        names = ", ".join(name for name, _ in populated)
        raise InputIssue(
            material="intent_list",
            location=str(path),
            reason=f"multiple non-empty worksheets found: {names}",
            action="keep exactly one non-empty Intent worksheet and upload again",
        )

    worksheet, rows = populated[0]
    header, data_rows = _split_header(rows, path, worksheet)
    return header, data_rows, worksheet


def _split_header(
    rows: list[list[Any]],
    path: Path,
    worksheet: str | None = None,
) -> tuple[list[str], list[list[Any]]]:
    if not rows:
        location = str(path) if worksheet is None else f"{path}#{worksheet}"
        raise InputIssue(
            material="intent_list",
            location=location,
            reason="file is empty",
            action="add the required header and at least one Intent row",
        )
    return [_text(value) for value in rows[0]], rows[1:]


def _normalize_rows(
    header: list[str],
    rows: list[list[Any]],
    path: Path,
) -> list[IntentRecord]:
    field_positions = {name: index for index, name in enumerate(header) if name}
    missing = [field for field in REQUIRED_FIELDS if field not in field_positions]
    if missing:
        raise InputIssue(
            material="intent_list",
            location=f"{path}:header",
            reason=f"missing required fields: {', '.join(missing)}",
            action="add the missing columns and upload the file again",
        )

    records: list[IntentRecord] = []
    for row_number, row in enumerate(rows, start=2):
        if not any(_text(value) for value in row):
            continue
        values = {
            field: _text(row[index] if index < len(row) else None)
            for field, index in field_positions.items()
            if field in REQUIRED_FIELDS
        }
        empty = [field for field in REQUIRED_FIELDS if not values.get(field)]
        if empty:
            raise InputIssue(
                material="intent_list",
                location=f"{path}:row {row_number}",
                reason=f"required values are empty: {', '.join(empty)}",
                action="fill in the empty values and upload the file again",
            )
        records.append(IntentRecord(**values))

    if not records:
        raise InputIssue(
            material="intent_list",
            location=str(path),
            reason="file contains a header but no Intent rows",
            action="add at least one Intent row and upload the file again",
        )
    return records


def _text(value: Any) -> str:
    return "" if value is None else str(value).strip()
