from __future__ import annotations

import asyncio
import csv
import json
from hashlib import sha256
from pathlib import Path

from intent_ingestion import IntentIngestionService
from intent_ingestion.validation.semantic import (
    CoverageSummary,
    SemanticCandidate,
    SemanticFinding,
)


class EvidenceDiscovery:
    async def discover(self, intents, structure):
        del structure
        candidate = SemanticCandidate(
            intent_paths=(intents[1].layer, intents[2].layer),
            conflict_type="description_overlap",
            evidence=("两个描述都包含挂失服务",),
        )
        scope = len(intents) * (len(intents) - 1) // 2
        return (candidate,), CoverageSummary(
            "candidate_discovery",
            scope,
            scope,
        )


class EvidenceReviewer:
    async def review(self, candidates, intents, structure):
        del structure
        by_path = {item.layer: item for item in intents}
        candidate = candidates[0]
        first, second = (by_path[path] for path in candidate.intent_paths)
        finding = SemanticFinding(
            intent_paths=candidate.intent_paths,
            conflict_type=candidate.conflict_type,
            status="not_conflict",
            intent_names=(first.intent_name, second.intent_name),
            descriptions=(
                first.intent_description,
                second.intent_description,
            ),
            evidence=candidate.evidence,
            reason="共同动作由不同卡种对象形成清晰边界",
        )
        return (finding,), CoverageSummary(
            "conflict_review",
            len(candidates),
            len(candidates),
        )


def _intents(path: Path) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
                ("卡业务", "银行卡相关服务", "卡业务"),
                (
                    "信用卡挂失",
                    "信用卡遗失后的挂失服务",
                    "卡业务.信用卡挂失",
                ),
                (
                    "储蓄卡挂失",
                    "储蓄卡遗失后的挂失服务",
                    "卡业务.储蓄卡挂失",
                ),
            ]
        )
    return path


def _agent(storage: Path) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=EvidenceDiscovery(),
        conflict_reviewer=EvidenceReviewer(),
    )


def test_optional_report_contains_current_scope_findings_and_evidence(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(_intents(tmp_path / "intents.csv"))
    asyncio.run(agent.run_review_round(task.work_id))

    result = agent.get_acceptance_result(
        task.work_id,
        include_report=True,
    )

    assert result.conclusion == "passed"
    assert result.formal_result is not None
    report_path = storage / (result.formal_result.report or "")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    assert (report["input_version"], report["baseline"]) == (1, 1)
    assert report["conclusion"] == "passed"
    assert report["check_scope"]["structure"] == {
        "passed": True,
        "finding_count": 0,
        "intent_count": 3,
    }
    assert report["check_scope"]["candidate_coverage"]["scope_size"] == 3
    assert report["check_scope"]["candidate_coverage"]["evaluated_size"] == 3
    assert report["check_scope"]["review_coverage"]["scope_size"] == 1
    assert report["check_scope"]["review_coverage"]["evaluated_size"] == 1
    assert report["resolved_findings"][0]["evidence"] == ["两个描述都包含挂失服务"]
    intent_path = storage / result.formal_result.intent_list
    assert result.formal_result.sha256 == sha256(intent_path.read_bytes()).hexdigest()


def test_report_is_not_created_by_default(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(_intents(tmp_path / "intents.csv"))
    asyncio.run(agent.run_review_round(task.work_id))

    result = agent.get_acceptance_result(task.work_id)

    assert result.conclusion == "passed"
    assert result.formal_result is not None
    assert result.formal_result.report is None
    result_dir = storage / "tasks" / task.work_id / "results" / "v001-b001"
    assert not (result_dir / "acceptance-report.json").exists()
