from __future__ import annotations

import asyncio
import csv
import json
from pathlib import Path

import pytest
from test_semantic_validation import Discovery, FailingReviewer, Reviewer

from intent_ingestion import IntentIngestionService
from intent_ingestion.models import InputIssue
from intent_ingestion.validation.semantic import CoverageSummary, SemanticFinding


def _write_intents(path: Path) -> Path:
    rows = [
        ("卡业务", "银行卡相关服务", "卡业务"),
        ("信用卡挂失", "信用卡挂失服务", "卡业务.信用卡挂失"),
        ("储蓄卡挂失", "储蓄卡挂失服务", "卡业务.储蓄卡挂失"),
        ("信用卡丢失", "信用卡丢失冻结服务", "卡业务.信用卡丢失"),
    ]
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["intent_name", "intent_description", "layer"])
        writer.writerows(rows)
    return path


def _write_principles(path: Path) -> Path:
    path.write_text(
        "| 层级 | 名称 | 定义 |\n"
        "| --- | --- | --- |\n"
        "| L1 | 业务主题 | 组织共同对象 |\n"
        "| L2 | 用户意图 | 可识别的用户目标 |\n",
        encoding="utf-8",
    )
    return path


def test_agent_runs_configured_two_stage_intelligence(tmp_path: Path) -> None:
    agent = IntentIngestionService(
        tmp_path / "state",
        candidate_discovery=Discovery(),
        conflict_reviewer=Reviewer(),
    )
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )

    result = asyncio.run(agent.check_semantic_conflicts(task.work_id))

    assert result.candidate_coverage.scope_size == 6
    assert len(result.findings) == 3


def test_agent_without_intelligence_configuration_fails_safely(
    tmp_path: Path,
) -> None:
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )

    result = asyncio.run(agent.check_semantic_conflicts(task.work_id))

    assert result.status == "needs_review"
    assert result.candidate_coverage.dependency_status == "unavailable"
    assert "not configured" in (result.candidate_coverage.error or "")


def test_agent_keeps_structure_when_review_service_fails(tmp_path: Path) -> None:
    agent = IntentIngestionService(
        tmp_path / "state",
        candidate_discovery=Discovery(),
        conflict_reviewer=FailingReviewer(),
    )
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )

    assert agent.check_structure(task.work_id).passed
    result = asyncio.run(agent.check_semantic_conflicts(task.work_id))

    assert result.status == "needs_review"
    assert result.review_coverage.status == "failed"
    assert result.candidate_coverage.status == "complete"


def _write_diagnostic(path: Path, intent_paths: list[str]) -> Path:
    path.write_text(
        json.dumps(
            {
                "schema": "intent-ingestion-diagnostic-evidence/v1",
                "candidates": [
                    {
                        "intent_paths": intent_paths,
                        "conflict_type": "description_boundary_overlap",
                        "evidence": ["人工复核发现目录边界重叠"],
                    }
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    return path


def test_agent_reviews_persisted_diagnostic_candidates(tmp_path: Path) -> None:
    agent = IntentIngestionService(
        tmp_path / "state",
        candidate_discovery=Discovery(),
        conflict_reviewer=Reviewer(),
    )
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
        diagnostic_evidence=_write_diagnostic(
            tmp_path / "diagnostic.json",
            ["卡业务.储蓄卡挂失", "卡业务.信用卡丢失"],
        ),
    )

    result = asyncio.run(agent.check_semantic_conflicts(task.work_id))

    assert "diagnostic_evidence" in task.materials
    assert any(set(item.intent_paths) == {"卡业务.储蓄卡挂失", "卡业务.信用卡丢失"} for item in result.candidates)


def test_agent_rejects_diagnostic_unknown_intent_path(tmp_path: Path) -> None:
    agent = IntentIngestionService(tmp_path / "state")
    with pytest.raises(InputIssue, match="unknown Intent path"):
        agent.create_task(
            _write_intents(tmp_path / "intents.csv"),
            diagnostic_evidence=_write_diagnostic(
                tmp_path / "diagnostic.json",
                ["卡业务.信用卡挂失", "不存在.意图"],
            ),
        )


class _NoCandidatesDiscovery:
    async def discover(self, intents, structure):
        del structure
        scope = len(intents) * (len(intents) - 1) // 2
        return (), CoverageSummary("candidate_discovery", scope, scope)


class _TargetConflictReviewer:
    def __init__(self) -> None:
        self.candidates = ()

    async def review(self, candidates, intents, structure):
        del structure
        self.candidates = tuple(candidates)
        indexed = {intent.layer: intent for intent in intents}
        findings = []
        for candidate in candidates:
            pair = tuple(indexed[path] for path in candidate.intent_paths)
            findings.append(
                SemanticFinding(
                    intent_paths=candidate.intent_paths,
                    conflict_type=candidate.conflict_type,
                    status="conflict",
                    intent_names=tuple(item.intent_name for item in pair),
                    descriptions=tuple(item.intent_description for item in pair),
                    evidence=candidate.evidence,
                    reason="边界规则与当前描述不一致",
                )
            )
        return tuple(findings), CoverageSummary("conflict_review", len(candidates), len(candidates))


def test_targeted_current_review_uses_boundary_as_evidence_without_new_version(
    tmp_path: Path,
) -> None:
    reviewer = _TargetConflictReviewer()
    agent = IntentIngestionService(
        tmp_path / "state",
        candidate_discovery=_NoCandidatesDiscovery(),
        conflict_reviewer=reviewer,
    )
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )

    result = asyncio.run(
        agent.run_review_round(
            task.work_id,
            review_targets=[
                {
                    "intent_names": ["信用卡挂失", "储蓄卡挂失"],
                    "boundary_rule": "卡种维度应优先，两个 Intent 都保留",
                }
            ],
        )
    )

    assert agent.resume_task(task.work_id).task.current_input_version == 1
    assert len(reviewer.candidates) == 1
    assert reviewer.candidates[0].evidence == ("Targeted review boundary evidence: 卡种维度应优先，两个 Intent 都保留",)
    assert result.semantic.findings[0].status == "conflict"
    assert result.feedback.items


def test_targeted_current_review_rejects_unknown_intent_name(tmp_path: Path) -> None:
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(_write_intents(tmp_path / "intents.csv"))

    with pytest.raises(InputIssue, match="unknown"):
        asyncio.run(
            agent.run_review_round(
                task.work_id,
                review_targets=[
                    {
                        "intent_names": ["信用卡挂失", "不存在的 Intent"],
                        "boundary_rule": "验证未知名称必须被拒绝",
                    }
                ],
            )
        )
