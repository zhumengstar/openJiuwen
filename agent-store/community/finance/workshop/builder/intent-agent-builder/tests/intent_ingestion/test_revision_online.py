from __future__ import annotations

import asyncio
import csv
from pathlib import Path

from test_review_round import CountingDiscovery, CountingReviewer

from intent_ingestion import IntentIngestionService
from intent_ingestion.runtime import IntentIngestionAgent


def _intents(path: Path, suffix: str = "") -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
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
        )
    return path


def _online(storage: Path):
    discovery = CountingDiscovery()
    reviewer = CountingReviewer()
    return (
        IntentIngestionAgent(
            IntentIngestionService(
                storage,
                candidate_discovery=discovery,
                conflict_reviewer=reviewer,
            )
        ),
        discovery,
        reviewer,
    )


def test_online_continue_revision_returns_complete_round_result(
    tmp_path: Path,
) -> None:
    online, discovery, reviewer = _online(tmp_path / "state")
    started = asyncio.run(online.handle("创建任务", [_intents(tmp_path / "v1.csv")]))

    revised = asyncio.run(
        online.handle(
            "我已修改完整清单，请重新验收",
            [_intents(tmp_path / "v2.csv", "（修订）")],
            data={"operation": "continue", "work_id": started.work_id},
        )
    )

    assert revised.ok and revised.operation == "continue"
    assert revised.result is not None
    assert revised.result["task"]["current_input_version"] == 2
    assert revised.result["structure"]["passed"]
    assert revised.result["semantic"]["finding_count"] > 0
    assert revised.result["semantic"]["finding_count"] == revised.result["feedback"]["total_count"]
    assert revised.result["semantic"]["findings"] == []
    assert revised.result["feedback"]["items"]
    assert revised.result["acceptance"]["input_version"] == 2
    assert discovery.calls == reviewer.calls == 1


def test_decision_with_material_takes_decision_path(tmp_path: Path) -> None:
    """带 decision 的调用即使同时携带清单材料也必须走裁决路径，不得重摄。

    真机走查（2026-08-27）：编排层每次调用都携带当前清单引用，旧控制流
    先判 intent_list，confirm 被静默吞成重新摄入（v002→v005 连续推进，
    旧版本上的裁决全部作废）。
    """

    online, _, _ = _online(tmp_path / "state")
    started = asyncio.run(online.handle("创建任务", [_intents(tmp_path / "v1.csv")]))
    review = asyncio.run(
        online.handle(
            "我已修改完整清单，请重新验收",
            [_intents(tmp_path / "v2.csv", "（修订）")],
            data={"operation": "continue", "work_id": started.work_id},
        )
    )
    finding_id = review.result["feedback"]["items"][0]["finding_id"]

    decided = asyncio.run(
        online.handle(
            "decision=confirm，登记该裁决",
            [_intents(tmp_path / "same.csv")],
            data={
                "operation": "continue",
                "work_id": started.work_id,
                "decision": "confirm",
                "finding_id": finding_id,
            },
        )
    )

    assert decided.ok and decided.operation == "continue"
    assert decided.result["decisions"][-1]["decision"] == "confirm"
    assert decided.result["decisions"][-1]["finding_id"] == finding_id
    assert decided.result["task"]["current_input_version"] == 2


def test_online_continue_without_revision_keeps_existing_branches(
    tmp_path: Path,
) -> None:
    online, _, _ = _online(tmp_path / "state")
    started = asyncio.run(online.handle("创建任务", [_intents(tmp_path / "v1.csv")]))

    resumed = asyncio.run(
        online.handle(
            "继续查看任务",
            data={"operation": "continue", "work_id": started.work_id},
        )
    )
    noted = asyncio.run(
        online.handle(
            "补充说明",
            data={
                "operation": "continue",
                "work_id": started.work_id,
                "decision": "note",
            },
        )
    )

    assert resumed.ok and resumed.result["task"]["current_input_version"] == 1
    assert noted.ok and noted.result["decisions"][-1]["decision"] == "note"
