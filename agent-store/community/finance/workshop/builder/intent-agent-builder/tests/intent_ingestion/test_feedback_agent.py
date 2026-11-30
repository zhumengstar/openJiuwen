from __future__ import annotations

import asyncio
import csv
from pathlib import Path

import pytest
from test_semantic_validation import Discovery, Reviewer

from intent_ingestion import InputIssue, IntentIngestionService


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


def test_agent_returns_all_or_selected_feedback_without_writing(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = IntentIngestionService(
        storage,
        candidate_discovery=Discovery(),
        conflict_reviewer=Reviewer(),
    )
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    snapshot = storage / "tasks" / task.work_id / "intents.jsonl"
    before = snapshot.read_bytes()
    asyncio.run(agent.run_review_round(task.work_id))

    all_feedback = asyncio.run(agent.explain_findings(task.work_id))
    selected = asyncio.run(
        agent.explain_findings(
            task.work_id,
            [all_feedback.items[0].finding_id],
        )
    )

    assert len(all_feedback.items) == 3
    assert selected.items == (all_feedback.items[0],)
    assert snapshot.read_bytes() == before
    assert not (storage / "tasks" / task.work_id / "decisions").exists()


def test_unknown_feedback_id_is_actionable(tmp_path: Path) -> None:
    agent = IntentIngestionService(
        tmp_path / "state",
        candidate_discovery=Discovery(),
        conflict_reviewer=Reviewer(),
    )
    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    asyncio.run(agent.run_review_round(task.work_id))

    with pytest.raises(InputIssue, match="unknown finding IDs") as caught:
        asyncio.run(agent.explain_findings(task.work_id, ["semantic-unknown"]))

    assert "returned by explain_findings" in caught.value.action
