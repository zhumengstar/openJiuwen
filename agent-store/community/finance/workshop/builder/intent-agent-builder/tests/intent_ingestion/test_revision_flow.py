from __future__ import annotations

import asyncio
import csv
from pathlib import Path

import pytest
from test_review_round import CountingDiscovery, CountingReviewer

from intent_ingestion import InputIssue, IntentIngestionService, ReviewRoundResult
from intent_ingestion.models import TaskState


def _intents(path: Path, suffix: str = "") -> Path:
    rows = [
        ("银行业务", "银行服务", "银行业务"),
        ("卡业务", "银行卡服务", "银行业务.卡业务"),
        (
            "信用卡挂失",
            f"信用卡遗失后的挂失服务{suffix}",
            "银行业务.卡业务.信用卡挂失",
        ),
        (
            "储蓄卡挂失",
            "储蓄卡遗失后的挂失服务",
            "银行业务.卡业务.储蓄卡挂失",
        ),
    ]
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(rows)
    return path


def _principles(path: Path) -> Path:
    path.write_text(
        "| 层级 | 名称 | 定义 |\n"
        "| --- | --- | --- |\n"
        "| L1 | 业务领域 | 稳定业务范围 |\n"
        "| L2 | 业务主题 | 共同业务对象 |\n"
        "| L3 | 用户目标 | 可独立处理的目标 |\n",
        encoding="utf-8",
    )
    return path


def _agent(storage: Path):
    discovery = CountingDiscovery()
    reviewer = CountingReviewer()
    return (
        IntentIngestionService(
            storage,
            candidate_discovery=discovery,
            conflict_reviewer=reviewer,
        ),
        discovery,
        reviewer,
    )


def test_revision_round_returns_one_coherent_result_and_runs_intelligence_once(
    tmp_path: Path,
) -> None:
    agent, discovery, reviewer = _agent(tmp_path / "state")
    task = agent.create_task(_intents(tmp_path / "v1.csv"))

    result = asyncio.run(
        agent.run_revision_round(
            task.work_id,
            _intents(tmp_path / "v2.csv", "（修订）"),
        )
    )
    restored = agent.resume_task(task.work_id)

    assert isinstance(result, ReviewRoundResult)
    assert result.task.current_input_version == 2
    assert result.acceptance.input_version == 2
    assert result.feedback.items
    assert discovery.calls == reviewer.calls == 1
    assert len(restored.review_rounds) == 1
    assert restored.review_rounds[0].result["feedback"]


def test_existing_submit_revision_keeps_task_state_contract(
    tmp_path: Path,
) -> None:
    agent, discovery, reviewer = _agent(tmp_path / "state")
    task = agent.create_task(_intents(tmp_path / "v1.csv"))

    state = asyncio.run(
        agent.submit_revision(
            task.work_id,
            _intents(tmp_path / "v2.csv", "（修订）"),
        )
    )

    assert isinstance(state, TaskState)
    assert state.task.current_input_version == 2
    assert len(state.review_rounds) == 1
    assert discovery.calls == reviewer.calls == 1


def test_invalid_or_unconfirmed_baseline_does_not_advance_revision(
    tmp_path: Path,
) -> None:
    agent, discovery, reviewer = _agent(tmp_path / "state")
    task = agent.create_task(_intents(tmp_path / "v1.csv"))

    with pytest.raises(InputIssue, match="requires confirmation"):
        asyncio.run(
            agent.run_revision_round(
                task.work_id,
                _intents(tmp_path / "v2.csv"),
                layer_principles=_principles(tmp_path / "principles.md"),
            )
        )

    state = agent.resume_task(task.work_id)
    assert (state.task.current_input_version, state.task.current_baseline) == (1, 1)
    assert not state.review_rounds
    assert discovery.calls == reviewer.calls == 0


def test_stopped_task_rejects_revision_before_running_intelligence(
    tmp_path: Path,
) -> None:
    agent, discovery, reviewer = _agent(tmp_path / "state")
    task = agent.create_task(_intents(tmp_path / "v1.csv"))
    agent.stop_task(task.work_id, "用户停止")

    with pytest.raises(InputIssue, match="stopped task"):
        asyncio.run(
            agent.run_revision_round(
                task.work_id,
                _intents(tmp_path / "v2.csv"),
            )
        )

    assert discovery.calls == reviewer.calls == 0
