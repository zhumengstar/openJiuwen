from __future__ import annotations

import asyncio
import json
from pathlib import Path

import pytest

from intent_ingestion import InputIssue, IntentIngestionService
from intent_ingestion.revision import STRUCTURE_FINDING_KINDS


def _catalog(path: Path) -> Path:
    """同名冲突对 + 一条 4 层路径行：结构层 4 条 finding 的最小夹具。"""
    import csv

    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
                ("银行业务", "银行服务", "银行业务"),
                ("卡业务", "银行卡服务", "银行业务.卡业务"),
                ("信用卡", "信用卡业务域入口", "信用卡"),
                ("信用卡", "信用卡管理菜单", "信用卡.信用卡"),
                ("信用卡分期", "信用卡分期业务", "信用卡.信用卡.信用卡.分期"),
                ("信用卡挂失", "信用卡遗失后的挂失服务", "银行业务.卡业务.信用卡挂失"),
                ("储蓄卡挂失", "储蓄卡遗失后的挂失服务", "银行业务.卡业务.储蓄卡挂失"),
            ]
        )
    return path


def _service(storage: Path) -> IntentIngestionService:
    from test_review_round import CountingDiscovery, CountingReviewer

    return IntentIngestionService(
        storage,
        candidate_discovery=CountingDiscovery(),
        conflict_reviewer=CountingReviewer(),
    )


def _structure_findings(service: IntentIngestionService, work_id: str):
    review = asyncio.run(service.run_review_round(work_id))
    items = [item for item in review.feedback.items if item.finding_kind in STRUCTURE_FINDING_KINDS]
    return review, items


def test_bulk_decisions_register_in_one_atomic_call(tmp_path: Path) -> None:
    service = _service(tmp_path / "state")
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    review, structure = _structure_findings(service, task.work_id)
    assert len(structure) == 4

    bulk = [{"finding_id": item.finding_id, "decision": "confirm"} for item in structure]
    state = asyncio.run(service.record_decisions(task.work_id, decisions=bulk, fallback_note="批量确认结构性问题"))

    # 登记裁决不推进输入版本；版本推进是 revise 的职责
    assert state.task.current_input_version == 1
    registered = [d for d in state.decisions if d.decision == "confirm"]
    assert [d.finding_id for d in registered] == [item.finding_id for item in structure]
    persisted = json.loads(
        (tmp_path / "state" / "tasks" / task.work_id / "decisions" / "decisions.json").read_text(encoding="utf-8")
    )
    assert len(persisted) == 4
    assert all(item["note"] == "批量确认结构性问题" for item in persisted)


def test_bulk_decisions_invalid_item_persists_nothing(tmp_path: Path) -> None:
    service = _service(tmp_path / "state")
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    review, structure = _structure_findings(service, task.work_id)
    good = {"finding_id": structure[0].finding_id, "decision": "confirm"}
    bad = {"finding_id": "structure-0000000000000000", "decision": "confirm"}

    with pytest.raises(InputIssue, match="cannot be linked to a current finding"):
        asyncio.run(service.record_decisions(task.work_id, decisions=[good, bad], fallback_note="批量确认"))

    decisions_file = tmp_path / "state" / "tasks" / task.work_id / "decisions" / "decisions.json"
    assert not decisions_file.exists()


def test_bulk_decisions_duplicate_finding_rejected(tmp_path: Path) -> None:
    """同一 finding 在一批内 confirm + reject：整批拒绝、零落盘。"""
    service = _service(tmp_path / "state")
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    review, structure = _structure_findings(service, task.work_id)
    fid = structure[0].finding_id
    bulk = [
        {"finding_id": fid, "decision": "confirm"},
        {"finding_id": fid, "decision": "reject"},
    ]

    with pytest.raises(InputIssue, match="duplicate finding_id in one batch"):
        asyncio.run(service.record_decisions(task.work_id, decisions=bulk, fallback_note="x"))

    decisions_file = tmp_path / "state" / "tasks" / task.work_id / "decisions" / "decisions.json"
    assert not decisions_file.exists()


def test_bulk_decisions_bound_note_rejected(tmp_path: Path) -> None:
    """批量项绑定 note（note + finding_id）与单条通道对称拒绝。"""
    service = _service(tmp_path / "state")
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    review, structure = _structure_findings(service, task.work_id)
    fid = structure[0].finding_id
    bulk = [{"finding_id": fid, "decision": "note"}]

    with pytest.raises(InputIssue, match="note must not be bound to a finding_id"):
        asyncio.run(service.record_decisions(task.work_id, decisions=bulk, fallback_note="x"))


def test_bulk_decisions_mixed_with_single_fields_rejected(tmp_path: Path) -> None:
    """agent 入口层混传 decisions 与单条字段：显式拒绝而非批量静默胜出。"""
    from intent_ingestion.runtime import IntentIngestionAgent

    service = _service(tmp_path / "state")
    agent = IntentIngestionAgent(service)
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(service.run_review_round(task.work_id))
    review = asyncio.run(service.run_review_round(task.work_id))
    fid = review.feedback.items[0].finding_id

    with pytest.raises(InputIssue, match="mutually exclusive"):
        asyncio.run(
            agent.handle(
                "混传调用",
                data={
                    "operation": "continue",
                    "work_id": task.work_id,
                    "decisions": [{"finding_id": fid, "decision": "confirm"}],
                    "decision": "confirm",
                },
            )
        )

    # 零落盘：混传被入口拒绝，不产生任何裁决记录
    assert not (tmp_path / "state" / "tasks" / task.work_id / "decisions" / "decisions.json").exists()


def test_bulk_decisions_empty_batch_rejected(tmp_path: Path) -> None:
    service = _service(tmp_path / "state")
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(service.run_review_round(task.work_id))

    with pytest.raises(InputIssue, match="decisions batch is empty"):
        asyncio.run(service.record_decisions(task.work_id, decisions=[]))
