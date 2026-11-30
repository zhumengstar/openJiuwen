from __future__ import annotations

import asyncio
import csv
import json
from pathlib import Path
from uuid import uuid4

import pytest
from test_review_round import CountingDiscovery, CountingReviewer

from intent_ingestion import InputIssue, IntentIngestionService, IntentRecord
from intent_ingestion.revision import CatalogChange, CatalogRevisionProposal
from intent_ingestion.runtime import IntentIngestionAgent  # noqa: F401  (契约导入防回退)

NAMES = [
    "甲类",
    "乙类",
    "丙类",
    "丁类",
    "戊类",
    "己类",
    "庚类",
    "辛类",
    "壬类",
    "癸类",
    "子类",
    "丑类",
    "寅类",
    "卯类",
    "辰类",
]


def _catalog(path: Path, names: list[str]) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows([(names[i], f"描述{i}", names[i]) for i in range(len(names))])
    return path


def _row_single_write_changes(intents, findings, *, effective: bool):
    """每条 finding 绑定一个尚未被认领的证据行；行单写由认领集合保证。"""
    by_layer = {item.layer: item for item in intents}
    used: set[str] = set()
    changes = []
    for finding in findings:
        row = next(
            (by_layer[loc] for loc in finding.locations if loc not in used),
            None,
        )
        if row is None:
            continue
        used.add(row.layer)
        after = row
        if effective:
            after = IntentRecord(
                row.intent_name,
                row.intent_description + "；边界已消歧",
                row.layer,
            )
        changes.append(
            CatalogChange(
                finding_id=finding.finding_id,
                action="replace",
                reason="按裁决修改",
                before=row,
                after=after,
            )
        )
    return changes


class _Reviser:
    """假修订器：每次调用出一批行单写安全的有效 replace change。"""

    def __init__(self) -> None:
        self.calls = 0

    async def propose(self, intents, findings, *, source_version, source_baseline):
        self.calls += 1
        return CatalogRevisionProposal(
            proposal_id=uuid4().hex,
            source_version=source_version,
            source_baseline=source_baseline,
            changes=_row_single_write_changes(intents, findings, effective=True),
            created_at="2026-08-27T00:00:00+00:00",
        )


def _service(storage: Path, reviser) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=CountingDiscovery(),
        conflict_reviewer=CountingReviewer(),
        catalog_reviser=reviser,
    )


def _audit_records(task_dir: Path) -> list[dict]:
    revisions = task_dir / "revisions"
    if not revisions.exists():
        return []
    return [json.loads(path.read_text(encoding="utf-8")) for path in sorted(revisions.glob("*.json"))]


def test_bulk_confirm_then_revise_produces_valid_version(tmp_path: Path) -> None:
    """端到端：批量确认 → revise → 版本推进 → 审计 accepted。"""
    reviser = _Reviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog(tmp_path / "catalog.csv", NAMES[:7]))
    review = asyncio.run(service.run_review_round(task.work_id))
    all_fids = [i.finding_id for i in review.feedback.items if i.status != "not_conflict"]
    bulk = [{"finding_id": fid, "decision": "confirm"} for fid in all_fids]
    asyncio.run(service.record_decisions(task.work_id, decisions=bulk, fallback_note="批量确认语义边界冲突"))
    state = service.resume_task(task.work_id)
    confirmed = [d for d in state.decisions if d.decision == "confirm"]
    assert len(confirmed) == len(all_fids)

    asyncio.run(service.revise_confirmed_findings(task.work_id))
    new_state = service.resume_task(task.work_id)
    assert new_state.task.current_input_version == 2
    assert reviser.calls == 1
    audits = _audit_records(tmp_path / "state" / "tasks" / task.work_id)
    assert [a["status"] for a in audits] == ["accepted"]


def test_no_effect_proposal_fails_closed_without_retry(tmp_path: Path) -> None:
    """全无效果提案：service 层拒绝并落 rejected 审计，不做重试、不推进版本。

    重试（含拒绝原因回灌）是修订器内部职责；service 对无效果提案
    fail-closed，一次 revise = 至多一次修订器调用。
    """
    calls = []

    class NoEffectReviser:
        async def propose(self, intents, findings, *, source_version, source_baseline):
            calls.append(1)
            return CatalogRevisionProposal(
                proposal_id=uuid4().hex,
                source_version=source_version,
                source_baseline=source_baseline,
                changes=_row_single_write_changes(intents, findings, effective=False),
                created_at="2026-08-27T00:00:00+00:00",
            )

    service = _service(tmp_path / "state", NoEffectReviser())
    task = service.create_task(_catalog(tmp_path / "catalog.csv", NAMES[:7]))
    review = asyncio.run(service.run_review_round(task.work_id))
    all_fids = [i.finding_id for i in review.feedback.items if i.status != "not_conflict"]
    bulk = [{"finding_id": fid, "decision": "confirm"} for fid in all_fids]
    asyncio.run(service.record_decisions(task.work_id, decisions=bulk, fallback_note="批量确认语义边界冲突"))

    with pytest.raises(InputIssue):
        asyncio.run(service.revise_confirmed_findings(task.work_id))
    assert len(calls) == 1
    state = service.resume_task(task.work_id)
    assert state.task.current_input_version == 1
    audits = _audit_records(tmp_path / "state" / "tasks" / task.work_id)
    assert [a["status"] for a in audits] == ["rejected"]
