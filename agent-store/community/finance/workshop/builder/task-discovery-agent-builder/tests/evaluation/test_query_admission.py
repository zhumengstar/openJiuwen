from __future__ import annotations

import hashlib
import json
import zipfile
from pathlib import Path

import pytest

from task_discovery_builder.evaluation import query_admission
from task_discovery_builder.evaluation import (
    AdmissionExpectation,
    evaluate_cases,
    load_private_xlsx_column,
    load_public_matrix,
)
from task_discovery_builder.query import build_reference_query_service


ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "src/task_discovery_builder/webui/data/task_query_scenarios.json"


def test_private_xlsx_rejects_oversized_compressed_xml(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "oversized.xlsx"
    with zipfile.ZipFile(workbook, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("xl/worksheets/sheet1.xml", "x" * 1024)
    monkeypatch.setattr(query_admission, "_MAX_XML_BYTES", 512)
    with pytest.raises(ValueError, match="XML exceeds size limit"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_private_xlsx_rejects_document_type_declaration(tmp_path) -> None:
    workbook = tmp_path / "declaration.xlsx"
    xml = "<?xml version='1.0'?><!DOCTYPE worksheet [<!ENTITY x 'value'>]><worksheet>&x;</worksheet>"
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/worksheets/sheet1.xml", xml.encode("utf-16"))
    with pytest.raises(ValueError, match="forbidden declarations"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_private_xlsx_rejects_duplicate_selected_entries(tmp_path) -> None:
    workbook = tmp_path / "duplicates.xlsx"
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/worksheets/sheet1.xml", "<worksheet/>")
        with pytest.warns(UserWarning, match="Duplicate name"):
            archive.writestr("xl/worksheets/sheet1.xml", "<worksheet/>")
    with pytest.raises(ValueError, match="duplicate XML entries"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_private_xlsx_rejects_archive_limits(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "entries.xlsx"
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("a", "one")
        archive.writestr("b", "two")
    monkeypatch.setattr(query_admission, "_MAX_ARCHIVE_ENTRIES", 1)
    with pytest.raises(ValueError, match="too many entries"):
        load_private_xlsx_column(workbook, expected_count=None)
    monkeypatch.setattr(query_admission, "_MAX_ARCHIVE_ENTRIES", 2)
    monkeypatch.setattr(query_admission, "_MAX_ARCHIVE_EXPANDED_BYTES", 5)
    with pytest.raises(ValueError, match="expanded size"):
        load_private_xlsx_column(workbook, expected_count=None)
    monkeypatch.setattr(query_admission, "_MAX_WORKBOOK_BYTES", 1)
    with pytest.raises(ValueError, match="workbook exceeds size limit"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_archive_entry_limit_precedes_zipfile_even_if_footer_lies(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "many-entries.xlsx"
    with zipfile.ZipFile(workbook, "w") as archive:
        for index in range(3):
            archive.writestr(f"entry-{index}", b"")
    raw = bytearray(workbook.read_bytes())
    # Underreport both entry counts; the actual directory still has three.
    raw[-14:-10] = b"\x01\x00\x01\x00"
    workbook.write_bytes(raw)
    monkeypatch.setattr(query_admission, "_MAX_ARCHIVE_ENTRIES", 2)
    monkeypatch.setattr(query_admission.zipfile, "ZipFile", lambda *_: pytest.fail("opened ZIP too early"))
    with pytest.raises(ValueError, match="too many entries"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_private_xlsx_rejects_xml_element_exhaustion(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "elements.xlsx"
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/worksheets/sheet1.xml", "<worksheet>" + "<c/>" * 11 + "</worksheet>")
    monkeypatch.setattr(query_admission, "_MAX_XML_ELEMENTS", 10)
    with pytest.raises(ValueError, match="too many elements"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_shared_strings_cannot_amplify_workbook_memory(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "repeated.xlsx"
    ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    with zipfile.ZipFile(workbook, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("xl/sharedStrings.xml", f"<sst xmlns='{ns}'><si><t>text  with spaces</t></si></sst>")
        archive.writestr("xl/worksheets/sheet1.xml", f"<worksheet xmlns='{ns}'>" +
                         "".join(f"<c r='D{i}' t='s'><v>0</v></c>" for i in range(2, 6)) +
                         "</worksheet>")
    assert len(load_private_xlsx_column(workbook, expected_count=1)) == 1
    monkeypatch.setattr(query_admission, "_MAX_EXAMINED_CHARACTERS", 40)
    with pytest.raises(ValueError, match="values exceed size limit"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_private_xlsx_rejects_large_cell_and_excess_cells(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "cells.xlsx"
    ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/worksheets/sheet1.xml", f"<worksheet xmlns='{ns}'>" +
                         "<c r='D2' t='inlineStr'><is><t>long text</t></is></c>" +
                         "<c r='D3' t='inlineStr'><is><t>other</t></is></c></worksheet>")
    monkeypatch.setattr(query_admission, "_MAX_CELL_CHARACTERS", 4)
    with pytest.raises(ValueError, match="cell exceeds size limit"):
        load_private_xlsx_column(workbook, expected_count=None)
    monkeypatch.setattr(query_admission, "_MAX_CELL_CHARACTERS", 100)
    monkeypatch.setattr(query_admission, "_MAX_WORKSHEET_CELLS", 1)
    with pytest.raises(ValueError, match="too many cells"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_zip64_directory_and_archive_comment_are_supported(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "zip64.xlsx"
    ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    with monkeypatch.context() as patch:
        patch.setattr(zipfile, "ZIP64_LIMIT", 1)
        with zipfile.ZipFile(workbook, "w") as archive:
            archive.writestr("xl/worksheets/sheet1.xml", f"<worksheet xmlns='{ns}'>" +
                             "<c r='D2' t='inlineStr'><is><t>example</t></is></c></worksheet>")
            archive.comment = b"synthetic archive comment"
    cases = load_private_xlsx_column(workbook, expected_count=1)
    assert cases[0].question == "example"


@pytest.mark.parametrize("force_zip64", [False, True])
def test_directory_check_supports_prefixed_archives_and_long_comments(tmp_path, monkeypatch, force_zip64) -> None:
    workbook = tmp_path / "prefixed.xlsx"
    ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    with monkeypatch.context() as patch:
        if force_zip64:
            patch.setattr(zipfile, "ZIP64_LIMIT", 1)
        with zipfile.ZipFile(workbook, "w") as archive:
            archive.writestr(
                "xl/worksheets/sheet1.xml",
                f"<worksheet xmlns='{ns}'><c r='D2' t='inlineStr'><is><t>example</t></is></c></worksheet>",
            )
            archive.comment = b"c" * 65535
    workbook.write_bytes(b"prefix" + workbook.read_bytes())
    cases = load_private_xlsx_column(workbook, expected_count=1)
    assert cases[0].question == "example"


def test_zip64_entry_limit_is_checked_before_zip_open(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "many-zip64.xlsx"
    with monkeypatch.context() as patch:
        patch.setattr(zipfile, "ZIP64_LIMIT", 1)
        with zipfile.ZipFile(workbook, "w") as archive:
            for index in range(3):
                archive.writestr(f"entry-{index}", b"")
    monkeypatch.setattr(query_admission, "_MAX_ARCHIVE_ENTRIES", 2)
    monkeypatch.setattr(query_admission.zipfile, "ZipFile", lambda *_: pytest.fail("opened ZIP too early"))
    with pytest.raises(ValueError, match="too many entries"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_corrupt_zip64_locator_is_rejected_before_zip_open(tmp_path, monkeypatch) -> None:
    workbook = tmp_path / "bad-locator.xlsx"
    with monkeypatch.context() as patch:
        patch.setattr(zipfile, "ZIP64_LIMIT", 1)
        with zipfile.ZipFile(workbook, "w") as archive:
            archive.writestr("example", b"data")
    data = bytearray(workbook.read_bytes())
    locator = data.rfind(b"PK\x06\x07")
    assert locator >= 0
    data[locator + 8:locator + 16] = (len(data) + 1).to_bytes(8, "little")
    workbook.write_bytes(data)
    monkeypatch.setattr(query_admission.zipfile, "ZipFile", lambda *_: pytest.fail("opened ZIP too early"))
    with pytest.raises(zipfile.BadZipFile, match="ZIP64 directory offset"):
        load_private_xlsx_column(workbook, expected_count=None)


def test_public_matrix_is_versioned_and_contains_simple_complex_and_action_cases() -> None:
    version, cases = load_public_matrix()
    assert version == "public-query-admission-v1"
    assert len(cases) >= 6
    assert any(item.expectation.min_rounds >= 3 for item in cases)
    assert any("controlled-action" in item.expectation.capabilities for item in cases)
    assert all(item.source_department == "公开脱敏样例" for item in cases)


def test_report_does_not_contain_question_text_and_reference_is_not_production_pass(tmp_path) -> None:
    version, cases = load_public_matrix()
    selected = tuple(item for item in cases if item.case_id in {"public-logistics-001", "public-deep-search-001"})
    report = evaluate_cases(
        selected,
        matrix_version=version,
        service_factory=lambda case: build_reference_query_service(tmp_path / case.case_id, FIXTURE),
        tenant_id="bank-demo",
        principal_id="user-001",
    )
    serialized = json.dumps(report, default=lambda value: value.__dict__, ensure_ascii=False)
    assert all(item.question not in serialized for item in selected)
    assert report.production_passed == 0
    assert report.connection_level_counts == {"reference": len(selected)}


def test_private_xlsx_loader_reads_only_requested_column_and_enforces_count(tmp_path) -> None:
    workbook = tmp_path / "private.xlsx"
    shared = (
        "<?xml version='1.0' encoding='UTF-8'?>"
        "<sst xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'><si><t>问题</t>"
        '</si><si><t>第一个私有问题</t></si><si><t>第二个私有问题</t></si></sst>'
    )
    sheet = (
        "<?xml version='1.0' encoding='UTF-8'?>"
        "<worksheet xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'>"
        "<sheetData><row r='1'><c r='D1' t='s'><v>0</v></c></row><row r='2'><c r='A2' t='s'>"
        "<v>1</v></c><c r='D2' t='s'><v>1</v></c></row><row r='3'><c r='D3' t='s'><v>2</v></c>"
        '</row></sheetData></worksheet>'
    )
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/sharedStrings.xml", shared)
        archive.writestr("xl/worksheets/sheet1.xml", sheet)
    cases = load_private_xlsx_column(workbook, expected_count=2)
    assert [item.case_id for item in cases] == ["private-001", "private-002"]
    assert all(item.source_department == "私有来源" for item in cases)
    assert all(item.expectation.capabilities == () for item in cases)
    assert "私有问题" not in repr(cases)
    with pytest.raises(ValueError, match="count mismatch"):
        load_private_xlsx_column(workbook, expected_count=76)


def test_private_xlsx_loader_skips_real_header_by_row_and_loads_76_questions(tmp_path) -> None:
    workbook = tmp_path / "private-76.xlsx"
    values = ["需求详述", *(f"脱敏私有需求 {index:03d}" for index in range(1, 76)), "问题"]
    shared_items = "".join(f"<si><t>{value}</t></si>" for value in values)
    cells = "".join(
        f"<row r='{row}'><c r='D{row}' t='s'><v>{row - 1}</v></c></row>"
        for row in range(1, 78)
    )
    shared = (
        "<?xml version='1.0' encoding='UTF-8'?>"
        "<sst xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'>"
        f"{shared_items}</sst>"
    )
    sheet = (
        "<?xml version='1.0' encoding='UTF-8'?>"
        "<worksheet xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'>"
        f"<sheetData>{cells}</sheetData></worksheet>"
    )
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/sharedStrings.xml", shared)
        archive.writestr("xl/worksheets/sheet1.xml", sheet)

    cases = load_private_xlsx_column(workbook)

    assert len(cases) == 76
    assert cases[0].case_id == "private-001"
    assert cases[-1].case_id == "private-076"
    assert cases[-1].question == "问题"
    assert all(item.source_department == "私有来源" for item in cases)


def test_private_xlsx_loader_supports_inline_strings_and_digest_keyed_expectations(tmp_path) -> None:
    workbook = tmp_path / "private-inline.xlsx"
    question = "需要跨来源核验的私有问题"
    digest = "sha256:" + hashlib.sha256(question.encode("utf-8")).hexdigest()
    sheet = (
        f"<?xml version='1.0' encoding='UTF-8'?>"
        f"<worksheet xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'>"
        f"<sheetData><row r='1'><c r='D1' t='inlineStr'><is><t>问题</t></is></c></row><row r='2'>"
        f"<c r='D2' t='inlineStr'><is><t>{question}</t></is></c></row></sheetData></worksheet>"
    )
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/worksheets/sheet1.xml", sheet)
    cases = load_private_xlsx_column(
        workbook,
        expected_count=1,
        expectations_by_digest={digest: AdmissionExpectation(("information-retrieval",))},
    )
    assert cases[0].question_digest == digest
    assert cases[0].expectation.capabilities == ("information-retrieval",)


def test_unlabelled_private_case_is_blocked_instead_of_fake_pass(tmp_path) -> None:
    workbook = tmp_path / "private.xlsx"
    shared = (
        "<?xml version='1.0' encoding='UTF-8'?>"
        "<sst xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'><si><t>问题</t>"
        '</si><si><t>需要判断的问题</t></si></sst>'
    )
    sheet = (
        "<?xml version='1.0' encoding='UTF-8'?>"
        "<worksheet xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'>"
        "<sheetData><row r='1'><c r='D1' t='s'><v>0</v></c></row><row r='2'><c r='D2' t='s'>"
        '<v>1</v></c></row></sheetData></worksheet>'
    )
    with zipfile.ZipFile(workbook, "w") as archive:
        archive.writestr("xl/sharedStrings.xml", shared)
        archive.writestr("xl/worksheets/sheet1.xml", sheet)
    case = load_private_xlsx_column(workbook, expected_count=1)[0]
    report = evaluate_cases(
        (case,),
        matrix_version="private-v1",
        service_factory=lambda _: build_reference_query_service(tmp_path / "run", FIXTURE),
        tenant_id="bank-demo",
        principal_id="user-001",
    )
    assert report.counts == {"blocked": 1}
    assert report.results[0].reasons[0] == "expectation-missing"
