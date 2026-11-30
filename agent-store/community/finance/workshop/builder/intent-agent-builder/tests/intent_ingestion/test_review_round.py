from __future__ import annotations

import asyncio
import csv
from pathlib import Path

from test_semantic_validation import Discovery, Reviewer

from intent_ingestion import IntentIngestionService, ReviewRoundResult


def _intent_list(path: Path) -> Path:
    rows = [
        ("银行业务", "银行服务", "银行业务"),
        ("卡业务", "银行卡服务", "银行业务.卡业务"),
        (
            "信用卡挂失",
            "信用卡遗失后的挂失服务",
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


class CountingDiscovery(Discovery):
    def __init__(self) -> None:
        self.calls = 0

    async def discover(self, intents, structure):
        self.calls += 1
        return await super().discover(intents, structure)


class CountingReviewer(Reviewer):
    def __init__(self) -> None:
        self.calls = 0

    async def review(self, candidates, intents, structure):
        self.calls += 1
        return await super().review(candidates, intents, structure)


def test_review_round_reuses_one_semantic_result_for_feedback_and_conclusion(
    tmp_path: Path,
) -> None:
    discovery = CountingDiscovery()
    reviewer = CountingReviewer()
    agent = IntentIngestionService(
        tmp_path / "state",
        candidate_discovery=discovery,
        conflict_reviewer=reviewer,
    )
    task = agent.create_task(_intent_list(tmp_path / "intents.csv"))

    result = asyncio.run(agent.run_review_round(task.work_id))
    restored = agent.resume_task(task.work_id)

    assert isinstance(result, ReviewRoundResult)
    assert result.task.status == "active"
    assert result.structure.passed
    assert result.semantic.findings
    assert result.feedback.items
    assert result.acceptance.conclusion == "not_accepted"
    assert discovery.calls == reviewer.calls == 1
    assert len(restored.review_rounds) == 1
    saved_feedback = restored.review_rounds[0].result["feedback"]
    assert [item["finding_id"] for item in saved_feedback["items"]] == [
        item.finding_id for item in result.feedback.items
    ]
    assert result.to_dict()["acceptance"]["conclusion"] == "not_accepted"


def test_review_round_preserves_structure_and_never_passes_without_intelligence(
    tmp_path: Path,
) -> None:
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(_intent_list(tmp_path / "intents.csv"))

    result = asyncio.run(agent.run_review_round(task.work_id))

    assert result.structure.passed
    assert result.semantic.status == "needs_review"
    assert result.acceptance.run_status == "failed"
    assert result.acceptance.conclusion is None
    assert result.acceptance.formal_result is None
