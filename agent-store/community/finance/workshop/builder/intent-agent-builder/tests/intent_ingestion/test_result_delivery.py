from __future__ import annotations

import asyncio
import csv
import json
from pathlib import Path

from openpyxl import load_workbook

from intent_ingestion import IntentIngestionService
from intent_ingestion.validation.semantic import CoverageSummary


class EmptyDiscovery:
    async def discover(self, intents, structure):
        del structure
        scope = len(intents) * (len(intents) - 1) // 2
        return (), CoverageSummary("candidate_discovery", scope, scope)


class EmptyReviewer:
    async def review(self, candidates, intents, structure):
        del intents, structure
        return (), CoverageSummary("conflict_review", len(candidates), len(candidates))


class SwitchableDiscovery(EmptyDiscovery):
    def __init__(self) -> None:
        self.fail = False

    async def discover(self, intents, structure):
        if self.fail:
            raise TimeoutError("remote discovery failed")
        return await super().discover(intents, structure)


def _csv(path: Path) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerow(("卡业务", "银行卡相关服务", "卡业务"))
        writer.writerow(("信用卡挂失", "信用卡挂失服务", "卡业务.信用卡挂失"))
    return path


def _xlsx(path: Path) -> Path:
    from openpyxl import Workbook

    workbook = Workbook()
    worksheet = workbook.active
    worksheet.title = "意图清单"
    worksheet.append(("intent_name", "intent_description", "layer"))
    worksheet.append(("卡业务", "银行卡相关服务", "卡业务"))
    worksheet.append(("信用卡挂失", "信用卡挂失服务", "卡业务.信用卡挂失"))
    workbook.save(path)
    workbook.close()
    return path


def _agent(storage: Path) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=EmptyDiscovery(),
        conflict_reviewer=EmptyReviewer(),
    )


def _absolute(storage: Path, reference: str) -> Path:
    return storage / reference


def test_passed_csv_creates_only_list_by_default_and_optional_report(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(_csv(tmp_path / "intents.csv"))
    asyncio.run(agent.check_semantic_conflicts(task.work_id))

    without_report = agent.get_acceptance_result(task.work_id)
    with_report = agent.get_acceptance_result(task.work_id, include_report=True)

    assert without_report.conclusion == "passed"
    assert without_report.formal_result is not None
    assert without_report.formal_result.output_format == "csv"
    assert without_report.formal_result.report is None
    intent_path = _absolute(storage, without_report.formal_result.intent_list)
    assert intent_path.is_file()
    assert list(csv.DictReader(intent_path.open(encoding="utf-8-sig")))

    assert with_report.formal_result is not None
    report_path = _absolute(storage, with_report.formal_result.report or "")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    assert (report["input_version"], report["baseline"]) == (1, 1)
    assert report["conclusion"] == "passed"


def test_passed_xlsx_preserves_format_and_worksheet_name(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(_xlsx(tmp_path / "intents.xlsx"))
    asyncio.run(agent.check_semantic_conflicts(task.work_id))

    result = agent.get_acceptance_result(task.work_id)

    assert result.formal_result is not None
    assert result.formal_result.output_format == "xlsx"
    workbook = load_workbook(
        _absolute(storage, result.formal_result.intent_list),
        read_only=True,
    )
    try:
        assert workbook.sheetnames == ["意图清单"]
        assert list(workbook.active.values)[0] == (
            "intent_name",
            "intent_description",
            "layer",
        )
    finally:
        workbook.close()


def test_non_passed_result_creates_no_formal_result(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    no_intelligence = IntentIngestionService(storage)
    task = no_intelligence.create_task(_csv(tmp_path / "intents.csv"))
    asyncio.run(no_intelligence.check_semantic_conflicts(task.work_id))

    result = no_intelligence.get_acceptance_result(task.work_id)

    assert result.conclusion is None
    assert result.run_status == "failed"
    assert result.formal_result is None
    assert not (storage / "tasks" / task.work_id / "results").exists()


def test_old_passed_result_is_not_returned_for_a_failed_new_revision(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    discovery = SwitchableDiscovery()
    agent = IntentIngestionService(
        storage,
        candidate_discovery=discovery,
        conflict_reviewer=EmptyReviewer(),
    )
    task = agent.create_task(_csv(tmp_path / "v1.csv"))
    asyncio.run(agent.check_semantic_conflicts(task.work_id))
    first = agent.get_acceptance_result(task.work_id)
    assert first.formal_result is not None

    discovery.fail = True
    state = asyncio.run(agent.submit_revision(task.work_id, _csv(tmp_path / "v2.csv")))
    current = agent.get_acceptance_result(task.work_id)

    assert state.task.current_input_version == 2
    assert current.input_version == 2
    assert current.run_status == "failed"
    assert current.formal_result is None


def test_revision_output_uses_the_current_input_format(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(_csv(tmp_path / "v1.csv"))
    asyncio.run(agent.check_semantic_conflicts(task.work_id))

    asyncio.run(agent.submit_revision(task.work_id, _xlsx(tmp_path / "v2.xlsx")))
    current = agent.get_acceptance_result(task.work_id)

    assert current.input_version == 2
    assert current.formal_result is not None
    assert current.formal_result.output_format == "xlsx"
    assert current.formal_result.intent_list.endswith(".xlsx")
