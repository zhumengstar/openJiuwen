from __future__ import annotations

import asyncio
import csv
import json
from hashlib import sha256
from pathlib import Path

import pytest
from openpyxl import Workbook, load_workbook

from intent_ingestion import InputIssue, IntentIngestionService
from intent_ingestion.validation.semantic import (
    CoverageSummary,
    SemanticCandidate,
    SemanticFinding,
)

EXAMPLES = Path(__file__).parents[2] / "examples" / "intent_ingestion" / "delivery"


class OneCandidateDiscovery:
    async def discover(self, intents, structure):
        del structure
        candidate = SemanticCandidate(
            intent_paths=(intents[1].layer, intents[2].layer),
            conflict_type="description_overlap",
            evidence=("两个意图描述包含相同的保险服务措辞",),
        )
        scope = len(intents) * (len(intents) - 1) // 2
        return (candidate,), CoverageSummary(
            "candidate_discovery",
            scope,
            scope,
        )


class StatusReviewer:
    def __init__(self, *statuses: str) -> None:
        self._statuses = list(statuses)

    async def review(self, candidates, intents, structure):
        del structure
        status = self._statuses.pop(0) if self._statuses else "not_conflict"
        by_path = {item.layer: item for item in intents}
        candidate = candidates[0]
        first, second = (by_path[path] for path in candidate.intent_paths)
        finding = SemanticFinding(
            intent_paths=candidate.intent_paths,
            conflict_type=candidate.conflict_type,
            status=status,
            intent_names=(first.intent_name, second.intent_name),
            descriptions=(
                first.intent_description,
                second.intent_description,
            ),
            evidence=candidate.evidence,
            reason="根据当前描述边界完成严格复核",
        )
        return (finding,), CoverageSummary(
            "conflict_review",
            len(candidates),
            len(candidates),
        )


def _agent(storage: Path, *statuses: str) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=OneCandidateDiscovery(),
        conflict_reviewer=StatusReviewer(*statuses),
    )


def _xlsx_from_csv(source: Path, target: Path) -> Path:
    with source.open(encoding="utf-8-sig", newline="") as handle:
        rows = list(csv.DictReader(handle))
    workbook = Workbook()
    worksheet = workbook.active
    worksheet.title = "标准意图"
    worksheet.append(("intent_name", "intent_description", "layer"))
    for row in rows:
        worksheet.append(
            (
                row["intent_name"],
                row["intent_description"],
                row["layer"],
            )
        )
    workbook.save(target)
    workbook.close()
    return target


def _absolute(storage: Path, reference: str) -> Path:
    return storage / reference


def test_example_files_are_readable_and_cover_csv_xlsx_and_invalid_input(
    tmp_path: Path,
) -> None:
    for name in ("direct-pass.csv", "revision-pass.csv", "needs-review.csv"):
        task = _agent(tmp_path / name).create_task(EXAMPLES / name)
        assert task.current_input_version == 1

    xlsx = _xlsx_from_csv(
        EXAMPLES / "revision-pass.csv",
        tmp_path / "revision-pass.xlsx",
    )
    xlsx_task = _agent(tmp_path / "xlsx").create_task(xlsx)
    assert xlsx_task.completeness_summary["format"] == "xlsx"

    with pytest.raises(InputIssue, match="missing required fields"):
        _agent(tmp_path / "invalid").create_task(EXAMPLES / "invalid-missing-layer.csv")


def test_first_pass_delivers_current_csv_without_report_by_default(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage, "not_conflict")
    task = agent.create_task(EXAMPLES / "direct-pass.csv")
    asyncio.run(agent.run_review_round(task.work_id))

    result = agent.get_acceptance_result(task.work_id)

    assert result.conclusion == "passed"
    assert (result.input_version, result.baseline) == (1, 1)
    assert result.formal_result is not None
    assert result.formal_result.output_format == "csv"
    assert result.formal_result.report is None
    output = _absolute(storage, result.formal_result.intent_list)
    assert result.formal_result.sha256 == sha256(output.read_bytes()).hexdigest()
    with output.open(encoding="utf-8-sig", newline="") as handle:
        rows = list(csv.DictReader(handle))
    assert rows[1]["intent_name"] == "车辆出险报案"


def test_revision_pass_delivers_only_current_xlsx_and_optional_report(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage, "needs_review", "not_conflict")
    task = agent.create_task(EXAMPLES / "needs-review.csv")
    first = asyncio.run(agent.run_review_round(task.work_id))
    assert first.acceptance.conclusion == "needs_review"
    assert agent.get_acceptance_result(task.work_id).formal_result is None

    revision = _xlsx_from_csv(
        EXAMPLES / "revision-pass.csv",
        tmp_path / "revision-pass.xlsx",
    )
    second = asyncio.run(agent.run_revision_round(task.work_id, revision))
    result = agent.get_acceptance_result(
        task.work_id,
        include_report=True,
    )

    assert second.acceptance.conclusion == "passed"
    assert (result.input_version, result.baseline) == (2, 1)
    assert result.formal_result is not None
    assert result.formal_result.output_format == "xlsx"
    assert "v002-b001" in result.formal_result.intent_list
    assert "v001-b001" not in result.formal_result.intent_list
    workbook = load_workbook(
        _absolute(storage, result.formal_result.intent_list),
        read_only=True,
    )
    try:
        assert workbook.sheetnames == ["标准意图"]
        assert list(workbook.active.values)[2][1] == "仅登记车辆事故并发起理赔流程"
    finally:
        workbook.close()
    report = json.loads(
        _absolute(
            storage,
            result.formal_result.report or "",
        ).read_text(encoding="utf-8")
    )
    assert report["input_version"] == 2
    assert report["check_scope"]["candidate_coverage"]["status"] == "complete"
    assert report["resolved_findings"][0]["evidence"]


@pytest.mark.parametrize(
    ("mode", "expected_conclusion", "expected_status"),
    [
        ("incomplete", "needs_review", "incomplete"),
        ("needs_review", "needs_review", "complete"),
        ("conflict", "not_accepted", "complete"),
        ("failed", None, "failed"),
    ],
)
def test_non_passed_states_never_create_formal_files(
    tmp_path: Path,
    mode: str,
    expected_conclusion: str | None,
    expected_status: str,
) -> None:
    storage = tmp_path / mode
    if mode == "failed":
        agent = IntentIngestionService(storage)
    else:
        agent = _agent(storage, mode)
    task = agent.create_task(EXAMPLES / "needs-review.csv")
    if mode != "incomplete":
        asyncio.run(agent.run_review_round(task.work_id))

    result = agent.get_acceptance_result(
        task.work_id,
        include_report=True,
    )

    assert result.conclusion == expected_conclusion
    assert result.run_status == expected_status
    assert result.formal_result is None
    assert not (storage / "tasks" / task.work_id / "results").exists()
