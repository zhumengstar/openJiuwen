from __future__ import annotations

import csv
from pathlib import Path
from zipfile import ZipFile

import pytest
from openpyxl import Workbook

from intent_ingestion import InputIssue
from intent_ingestion.ingestion import read_intent_list, validate_optional_material

HEADERS = ["intent_name", "intent_description", "layer"]
ROWS = [
    ["银行卡业务", "办理或咨询银行卡相关业务", "金融服务.银行卡业务"],
    ["信用卡挂失", "办理信用卡挂失", "金融服务.银行卡业务.信用卡挂失"],
]


def _write_csv(path: Path, rows: list[list[str]] | None = None) -> Path:
    rows = ROWS if rows is None else rows
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(HEADERS)
        writer.writerows(rows)
    return path


def _write_xlsx(
    path: Path,
    rows: list[list[str]] | None = None,
    *,
    second_sheet: bool = False,
) -> Path:
    rows = ROWS if rows is None else rows
    workbook = Workbook()
    try:
        worksheet = workbook.active
        worksheet.title = "Intents"
        worksheet.append(HEADERS)
        for row in rows:
            worksheet.append(row)
        if second_sheet:
            other = workbook.create_sheet("Other")
            other.append(HEADERS)
            other.append(["贷款业务", "办理贷款相关业务", "金融服务.贷款业务"])
        workbook.save(path)
    finally:
        workbook.close()
    return path


def test_csv_and_excel_produce_equivalent_intents(tmp_path: Path) -> None:
    csv_records, csv_summary = read_intent_list(_write_csv(tmp_path / "intents.csv"))
    xlsx_records, xlsx_summary = read_intent_list(_write_xlsx(tmp_path / "intents.xlsx"))

    assert csv_records == xlsx_records
    assert csv_summary["row_count"] == xlsx_summary["row_count"] == 2
    assert csv_summary["format"] == "csv"
    assert xlsx_summary == {
        "format": "xlsx",
        "row_count": 2,
        "required_fields": HEADERS,
        "worksheet": "Intents",
    }


@pytest.mark.parametrize(
    ("filename", "content", "reason"),
    [
        ("empty.csv", "", "file is empty"),
        (
            "missing.csv",
            "intent_name,intent_description\n信用卡挂失,办理信用卡挂失\n",
            "missing required fields: layer",
        ),
        (
            "empty-value.csv",
            "intent_name,intent_description,layer\n信用卡挂失,,金融服务.银行卡业务\n",
            "required values are empty: intent_description",
        ),
    ],
)
def test_invalid_csv_reports_location_and_repair(
    tmp_path: Path,
    filename: str,
    content: str,
    reason: str,
) -> None:
    source = tmp_path / filename
    source.write_text(content, encoding="utf-8")

    with pytest.raises(InputIssue) as caught:
        read_intent_list(source)

    issue = caught.value
    assert reason in issue.reason
    assert str(source) in issue.location
    assert issue.action


def test_unsupported_and_broken_files_are_actionable(tmp_path: Path) -> None:
    unsupported = tmp_path / "intents.txt"
    unsupported.write_text("not a supported list", encoding="utf-8")
    with pytest.raises(InputIssue, match="unsupported file type") as unsupported_error:
        read_intent_list(unsupported)
    assert ".csv or .xlsx" in unsupported_error.value.action

    broken = tmp_path / "broken.xlsx"
    broken.write_text("not an Excel archive", encoding="utf-8")
    with pytest.raises(InputIssue, match="Excel workbook cannot be read") as broken_error:
        read_intent_list(broken)
    assert "repair" in broken_error.value.action

    malformed_ooxml = tmp_path / "malformed-ooxml.xlsx"
    with ZipFile(malformed_ooxml, "w") as archive:
        archive.writestr("dummy.txt", "not an OOXML workbook")
    with pytest.raises(InputIssue, match="Excel workbook cannot be read") as ooxml_error:
        read_intent_list(malformed_ooxml)
    assert "repair" in ooxml_error.value.action


def test_excel_with_multiple_nonempty_worksheets_is_rejected(
    tmp_path: Path,
) -> None:
    source = _write_xlsx(tmp_path / "ambiguous.xlsx", second_sheet=True)

    with pytest.raises(InputIssue, match="multiple non-empty worksheets") as caught:
        read_intent_list(source)

    assert "Intents" in caught.value.reason
    assert "Other" in caught.value.reason
    assert "exactly one" in caught.value.action


def test_optional_materials_require_expected_nonempty_utf8_files(
    tmp_path: Path,
) -> None:
    principles = tmp_path / "layer-principles.md"
    principles.write_text("# Layer principles\n", encoding="utf-8")
    config = tmp_path / "agent-config.yaml"
    config.write_text("output_format: same_as_input\n", encoding="utf-8")

    assert (
        validate_optional_material(
            principles,
            material="layer_principles",
            allowed_suffixes={".md"},
        )
        == principles
    )
    assert (
        validate_optional_material(
            config,
            material="agent_config",
            allowed_suffixes={".yaml", ".yml"},
        )
        == config
    )

    empty = tmp_path / "empty.md"
    empty.write_text(" \n", encoding="utf-8")
    with pytest.raises(InputIssue, match="file is empty"):
        validate_optional_material(
            empty,
            material="layer_principles",
            allowed_suffixes={".md"},
        )

    wrong_type = tmp_path / "agent-config.json"
    wrong_type.write_text("{}", encoding="utf-8")
    with pytest.raises(InputIssue, match="unsupported file type"):
        validate_optional_material(
            wrong_type,
            material="agent_config",
            allowed_suffixes={".yaml", ".yml"},
        )
