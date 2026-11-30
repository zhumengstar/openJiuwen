"""Versioned, connection-aware admission checks without persisting private prompts."""

from __future__ import annotations

import hashlib
import io
import json
import os
import re
import statistics
import struct
import time
import zipfile
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from typing import BinaryIO, Callable, Iterable, Mapping

from defusedxml import ElementTree
from defusedxml.common import DefusedXmlException

from task_discovery_builder.query import QueryRequest, QueryService


_MAX_WORKBOOK_BYTES = 64 * 1024 * 1024
_MAX_ARCHIVE_ENTRIES = 2048
_MAX_ARCHIVE_EXPANDED_BYTES = 128 * 1024 * 1024
_MAX_XML_BYTES = 16 * 1024 * 1024
_MAX_SELECTED_XML_BYTES = 64 * 1024 * 1024
_MAX_CENTRAL_DIRECTORY_BYTES = 2 * 1024 * 1024
_MAX_XML_ELEMENTS = 100_000
_MAX_WORKSHEET_CELLS = 20_000
_MAX_CELL_CHARACTERS = 65_536
_MAX_EXAMINED_CHARACTERS = 8 * 1024 * 1024
_CENTRAL_DIRECTORY_HEADER = struct.Struct("<4s6H3I5H2I")
_ZIP_END_RECORD = struct.Struct("<4s4H2IH")
_ZIP64_LOCATOR = struct.Struct("<4sIQI")
_ZIP64_END_RECORD = struct.Struct("<4sQ2H2I4Q")
_MAX_ZIP_COMMENT_BYTES = 65535


@contextmanager
def _open_workbook(path: Path):
    with path.open("rb") as source:
        if os.fstat(source.fileno()).st_size > _MAX_WORKBOOK_BYTES:
            raise ValueError("private admission workbook exceeds size limit")
        yield source


def _check_archive_directory(source: BinaryIO) -> None:
    # ZipFile materializes every central directory entry at construction time.
    # Inspect the bounded directory first, including its actual entry count.
    source.seek(0, os.SEEK_END)
    file_size = source.tell()
    tail_size = min(file_size, _ZIP_END_RECORD.size + _MAX_ZIP_COMMENT_BYTES)
    source.seek(file_size - tail_size)
    tail = source.read(tail_size)
    end_index = tail.rfind(b"PK\x05\x06")
    if end_index < 0 or len(tail) - end_index < _ZIP_END_RECORD.size:
        raise zipfile.BadZipFile("File is not a zip file")
    end_position = file_size - tail_size + end_index
    end_record = _ZIP_END_RECORD.unpack_from(tail, end_index)
    directory_size = end_record[5]
    directory_end = end_position

    locator_position = end_position - _ZIP64_LOCATOR.size
    if locator_position >= 0:
        source.seek(locator_position)
        locator = source.read(_ZIP64_LOCATOR.size)
        if locator[:4] == b"PK\x06\x07":
            _, disk, declared_offset, disk_count = _ZIP64_LOCATOR.unpack(locator)
            if disk != 0 or disk_count > 1:
                raise zipfile.BadZipFile("Multi-disk ZIP archives are unsupported")
            fixed_position = locator_position - _ZIP64_END_RECORD.size
            if declared_offset > fixed_position:
                raise zipfile.BadZipFile("Bad ZIP64 directory offset")
            source.seek(declared_offset)
            record_data = source.read(_ZIP64_END_RECORD.size)
            record_position = declared_offset
            if record_data[:4] != b"PK\x06\x06" and declared_offset != fixed_position:
                source.seek(fixed_position)
                record_data = source.read(_ZIP64_END_RECORD.size)
                record_position = fixed_position
            if len(record_data) != _ZIP64_END_RECORD.size or record_data[:4] != b"PK\x06\x06":
                raise zipfile.BadZipFile("ZIP64 directory record not found")
            record = _ZIP64_END_RECORD.unpack(record_data)
            directory_size = record[8]
            declared_directory_offset = record[9]
            extension_size = fixed_position - record_position
            if declared_directory_offset + directory_size != declared_offset:
                raise zipfile.BadZipFile("Bad ZIP64 directory location")
            if record[1] + 12 != _ZIP64_END_RECORD.size + extension_size:
                raise zipfile.BadZipFile("Bad ZIP64 directory record size")
            directory_end = record_position

    start = directory_end - directory_size
    if directory_size > _MAX_CENTRAL_DIRECTORY_BYTES:
        raise ValueError("private admission workbook directory exceeds size limit")
    if start < 0:
        raise zipfile.BadZipFile("Bad central directory offset")
    source.seek(start)
    remaining = directory_size
    count = 0
    while remaining:
        if remaining < _CENTRAL_DIRECTORY_HEADER.size:
            raise zipfile.BadZipFile("Truncated central directory")
        raw = source.read(_CENTRAL_DIRECTORY_HEADER.size)
        if len(raw) != _CENTRAL_DIRECTORY_HEADER.size:
            raise zipfile.BadZipFile("Truncated central directory")
        fields = _CENTRAL_DIRECTORY_HEADER.unpack(raw)
        if fields[0] != b"PK\x01\x02":
            raise zipfile.BadZipFile("Bad central directory signature")
        length = _CENTRAL_DIRECTORY_HEADER.size + sum(fields[10:13])
        if length > remaining:
            raise zipfile.BadZipFile("Truncated central directory entry")
        count += 1
        if count > _MAX_ARCHIVE_ENTRIES:
            raise ValueError("private admission workbook has too many entries")
        source.seek(length - _CENTRAL_DIRECTORY_HEADER.size, os.SEEK_CUR)
        remaining -= length
    source.seek(0)


def _read_workbook_xml(archive: zipfile.ZipFile, info: zipfile.ZipInfo):
    if info.file_size > _MAX_XML_BYTES:
        raise ValueError("private admission XML exceeds size limit")
    with archive.open(info) as source:
        payload = source.read(_MAX_XML_BYTES + 1)
    if len(payload) > _MAX_XML_BYTES:
        raise ValueError("private admission XML exceeds size limit")
    try:
        events = ElementTree.iterparse(io.BytesIO(payload), events=("start",), forbid_dtd=True)
        for index, _ in enumerate(events, start=1):
            if index > _MAX_XML_ELEMENTS:
                raise ValueError("private admission XML has too many elements")
        return events.root
    except DefusedXmlException as exc:
        raise ValueError("private admission XML contains forbidden declarations") from exc


@dataclass(frozen=True)
class AdmissionExpectation:
    capabilities: tuple[str, ...]
    source_kinds: tuple[str, ...] = ()
    terminal_statuses: tuple[str, ...] = ("complete", "degraded", "insufficient", "needs-input")
    min_rounds: int = 1


@dataclass(frozen=True)
class AdmissionCase:
    case_id: str
    question: str = field(repr=False)
    expectation: AdmissionExpectation = field(default_factory=lambda: AdmissionExpectation(()))
    source_department: str = "公开脱敏样例"

    @property
    def question_digest(self) -> str:
        return "sha256:" + hashlib.sha256(self.question.encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class AdmissionResult:
    case_id: str
    status: str
    question_digest: str
    observed_capabilities: tuple[str, ...]
    observed_sources: tuple[str, ...]
    terminal_status: str
    connection_levels: tuple[str, ...]
    rounds: int
    elapsed_ms: int
    reasons: tuple[str, ...] = ()


@dataclass(frozen=True)
class AdmissionReport:
    matrix_version: str
    results: tuple[AdmissionResult, ...]
    counts: dict[str, int]
    connection_level_counts: dict[str, int]
    p95_ms: int
    production_passed: int


def load_public_matrix(path: str | Path | None = None) -> tuple[str, tuple[AdmissionCase, ...]]:
    matrix_path = Path(path) if path else Path(__file__).with_name("public_query_matrix.json")
    payload = json.loads(matrix_path.read_text(encoding="utf-8"))
    cases = tuple(
        AdmissionCase(
            case_id=item["case_id"],
            question=item["question"],
            expectation=AdmissionExpectation(
                capabilities=tuple(item["expectation"]["capabilities"]),
                source_kinds=tuple(item["expectation"].get("source_kinds", ())),
                terminal_statuses=tuple(item["expectation"].get("terminal_statuses", ("complete",))),
                min_rounds=int(item["expectation"].get("min_rounds", 1)),
            ),
            source_department=item.get("source_department", "公开脱敏样例"),
        )
        for item in payload["cases"]
    )
    return str(payload["matrix_version"]), cases


def _column_number(cell_ref: str) -> int:
    letters = re.match(r"[A-Z]+", cell_ref.upper())
    if letters is None:
        return 0
    value = 0
    for character in letters.group(0):
        value = value * 26 + ord(character) - 64
    return value


def _row_number(cell_ref: str) -> int:
    digits = re.search(r"\d+$", cell_ref)
    return int(digits.group(0)) if digits is not None else 0


def load_private_xlsx_column(
    path: str | Path,
    *,
    column: int = 4,
    expected_count: int | None = 76,
    source_department: str = "私有来源",
    expectations_by_digest: Mapping[str, AdmissionExpectation] | None = None,
) -> tuple[AdmissionCase, ...]:
    """Read an approved external XLSX column with bounded XML, cells and text.

    Reject workbooks exceeding the archive, XML and value limits rather than
    consuming unbounded resources. Input contents are never copied to the repo.
    """

    workbook = Path(path).resolve(strict=True)
    if workbook.suffix.lower() != ".xlsx":
        raise ValueError("private admission input must be an .xlsx file")
    with _open_workbook(workbook) as source:
        _check_archive_directory(source)
        with zipfile.ZipFile(source) as archive:
            return _read_private_workbook(
                archive, column, expected_count, source_department, expectations_by_digest
            )


def _read_private_workbook(
    archive: zipfile.ZipFile,
    column: int,
    expected_count: int | None,
    source_department: str,
    expectations_by_digest: Mapping[str, AdmissionExpectation] | None,
) -> tuple[AdmissionCase, ...]:
    entries = archive.infolist()
    if len(entries) > _MAX_ARCHIVE_ENTRIES:
        raise ValueError("private admission workbook has too many entries")
    if sum(info.file_size for info in entries) > _MAX_ARCHIVE_EXPANDED_BYTES:
        raise ValueError("private admission workbook expanded size exceeds limit")
    selected = []
    for info in entries:
        if info.filename == "xl/sharedStrings.xml":
            selected.append(info)
        elif re.fullmatch(r"xl/worksheets/sheet\d+\.xml", info.filename):
            selected.append(info)
    if len({info.filename for info in selected}) != len(selected):
        raise ValueError("private admission workbook has duplicate XML entries")
    if sum(info.file_size for info in selected) > _MAX_SELECTED_XML_BYTES:
        raise ValueError("private admission workbook selected XML exceeds size limit")
    shared_info = next((info for info in selected if info.filename == "xl/sharedStrings.xml"), None)
    shared: list[str] = []
    if shared_info is not None:
        root = _read_workbook_xml(archive, shared_info)
        shared = ["".join(node.itertext()) for node in root]
    values: list[str] = []
    seen: set[str] = set()
    examined_characters = 0
    cell_count = 0
    sheets = sorted((info for info in selected if info is not shared_info), key=lambda info: info.filename)
    for sheet in sheets:
        root = _read_workbook_xml(archive, sheet)
        for cell in root.iter():
            if not cell.tag.endswith("}c") or _column_number(cell.attrib.get("r", "")) != column:
                continue
            cell_count += 1
            if cell_count > _MAX_WORKSHEET_CELLS:
                raise ValueError("private admission workbook has too many cells")
            if _row_number(cell.attrib.get("r", "")) == 1:
                continue
            cell_type = cell.attrib.get("t")
            value_node = next((node for node in cell if node.tag.endswith("}v")), None)
            if cell_type == "inlineStr":
                value = "".join(
                    node.text or ""
                    for node in cell.iter()
                    if node.tag.endswith("}t")
                )
            elif value_node is None or value_node.text is None:
                continue
            else:
                value = value_node.text
            if cell_type == "s":
                value = shared[int(value)]
            if len(value) > _MAX_CELL_CHARACTERS:
                raise ValueError("private admission cell exceeds size limit")
            examined_characters += len(value)
            if examined_characters > _MAX_EXAMINED_CHARACTERS:
                raise ValueError("private admission workbook values exceed size limit")
            value = re.sub(r"\s+", " ", value).strip()
            if value and value not in seen:
                seen.add(value)
                values.append(value)
    if expected_count is not None and len(values) != expected_count:
        raise ValueError(f"private admission manifest count mismatch: expected {expected_count}, got {len(values)}")
    cases: list[AdmissionCase] = []
    for index, question in enumerate(values, start=1):
        digest = "sha256:" + hashlib.sha256(question.encode("utf-8")).hexdigest()
        cases.append(
            AdmissionCase(
                case_id=f"private-{index:03d}",
                question=question,
                expectation=(expectations_by_digest or {}).get(digest, AdmissionExpectation(())),
                source_department=source_department,
            )
        )
    return tuple(cases)


def evaluate_cases(
    cases: Iterable[AdmissionCase],
    *,
    service_factory: Callable[[AdmissionCase], QueryService],
    matrix_version: str,
    tenant_id: str = "admission-tenant",
    principal_id: str = "admission-user",
    scopes: tuple[str, ...] = ("workcase:read",),
) -> AdmissionReport:
    results: list[AdmissionResult] = []
    for case in cases:
        started = time.perf_counter()
        answer = service_factory(case).execute(
            QueryRequest(
                query_id=f"admission-{case.case_id}",
                idempotency_key=f"admission-{matrix_version}-{case.case_id}",
                question=case.question,
                tenant_id=tenant_id,
                principal_id=principal_id,
                purpose="task-discovery",
                scopes=scopes,
            )
        )
        elapsed_ms = max(0, int((time.perf_counter() - started) * 1000))
        capabilities = tuple(sorted({item.capability.value for item in answer.capability_assessments}))
        sources = tuple(sorted({item.source_kind for item in answer.attempts}))
        levels = tuple(sorted({item.connection_level for item in answer.attempts})) or ("none",)
        reasons: list[str] = []
        expectation_missing = not case.expectation.capabilities
        if expectation_missing:
            reasons.append("expectation-missing")
        if not set(case.expectation.capabilities) <= set(capabilities):
            reasons.append("capability-mismatch")
        if not set(case.expectation.source_kinds) <= set(sources):
            reasons.append("source-mismatch")
        if answer.status.value not in case.expectation.terminal_statuses:
            reasons.append("terminal-status-mismatch")
        rounds = max((item.round_number for item in answer.rounds), default=0)
        if rounds < case.expectation.min_rounds:
            reasons.append("round-count-mismatch")
        if expectation_missing:
            result_status = "blocked"
        else:
            result_status = "passed" if not reasons else "failed"
        results.append(
            AdmissionResult(
                case_id=case.case_id,
                status=result_status,
                question_digest=case.question_digest,
                observed_capabilities=capabilities,
                observed_sources=sources,
                terminal_status=answer.status.value,
                connection_levels=levels,
                rounds=rounds,
                elapsed_ms=elapsed_ms,
                reasons=tuple(reasons),
            )
        )
    counts: dict[str, int] = {}
    levels: dict[str, int] = {}
    for result in results:
        counts[result.status] = counts.get(result.status, 0) + 1
        for level in result.connection_levels:
            levels[level] = levels.get(level, 0) + 1
    durations = sorted(item.elapsed_ms for item in results)
    if len(durations) > 1:
        p95_ms = int(statistics.quantiles(durations, n=100, method="inclusive")[94])
    elif durations:
        p95_ms = durations[0]
    else:
        p95_ms = 0
    production_passed = sum(
        item.status == "passed" and "production" in item.connection_levels
        for item in results
    )
    return AdmissionReport(
        matrix_version=matrix_version,
        results=tuple(results),
        counts=counts,
        connection_level_counts=levels,
        p95_ms=p95_ms,
        production_passed=production_passed,
    )
