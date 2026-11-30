from __future__ import annotations

import asyncio
import csv
from pathlib import Path

from test_review_round import CountingDiscovery, CountingReviewer

from intent_ingestion import IntentIngestionService
from intent_ingestion.runtime import IntentIngestionAgent


def _intent_list(path: Path) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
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
        )
    return path


def test_one_natural_language_request_completes_first_acceptance(
    tmp_path: Path,
) -> None:
    discovery = CountingDiscovery()
    reviewer = CountingReviewer()
    online = IntentIngestionAgent(
        IntentIngestionService(
            tmp_path / "state",
            candidate_discovery=discovery,
            conflict_reviewer=reviewer,
        )
    )

    response = asyncio.run(
        online.handle(
            "请帮我验收这份 Intent 清单",
            [_intent_list(tmp_path / "intents.csv")],
        )
    )

    assert response.ok
    assert response.operation == "accept"
    assert response.status == "not_accepted"
    assert response.work_id
    assert response.result is not None
    assert response.result["structure"]["passed"]
    assert response.result["semantic"]["finding_count"] > 0
    assert response.result["semantic"]["finding_count"] == response.result["feedback"]["total_count"]
    assert response.result["semantic"]["findings"] == []
    assert response.result["feedback"]["items"]
    assert response.result["acceptance"]["conclusion"] == "not_accepted"
    assert discovery.calls == reviewer.calls == 1


def test_structured_accept_supports_custom_materials(tmp_path: Path) -> None:
    principles = tmp_path / "principles.md"
    principles.write_text(
        "| 层级 | 名称 | 定义 |\n"
        "| --- | --- | --- |\n"
        "| L1 | 业务范围 | 业务范围根节点 |\n"
        "| L2 | 业务主题 | 共同业务对象 |\n"
        "| L3 | 用户目标 | 可独立处理的目标 |\n",
        encoding="utf-8",
    )
    config = tmp_path / "agent-config.yml"
    config.write_text("output_format: same_as_input\n", encoding="utf-8")
    online = IntentIngestionAgent(
        IntentIngestionService(
            tmp_path / "state",
            candidate_discovery=CountingDiscovery(),
            conflict_reviewer=CountingReviewer(),
        )
    )

    response = asyncio.run(
        online.handle(
            "执行任务",
            data={
                "operation": "accept",
                "intent_list": str(_intent_list(tmp_path / "intents.csv")),
                "layer_principles": str(principles),
                "agent_config": str(config),
            },
        )
    )

    assert response.ok and response.operation == "accept"
    assert response.result is not None
    materials = response.result["task"]["materials"]
    assert materials["layer_principles"]["source"] == "user_provided"
    assert materials["agent_config"]["source"] == "user_provided"
    assert response.result["structure"]["principles"]["source"].endswith("layer-principles.md")


def test_existing_start_still_only_creates_a_task(tmp_path: Path) -> None:
    discovery = CountingDiscovery()
    reviewer = CountingReviewer()
    online = IntentIngestionAgent(
        IntentIngestionService(
            tmp_path / "state",
            candidate_discovery=discovery,
            conflict_reviewer=reviewer,
        )
    )

    response = asyncio.run(online.handle("请创建任务", [_intent_list(tmp_path / "intents.csv")]))

    assert response.ok and response.operation == "start"
    assert response.status == "created"
    assert discovery.calls == reviewer.calls == 0


def test_accept_without_a_file_returns_an_actionable_input_error(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))

    response = asyncio.run(online.handle("请帮我验收这份清单"))

    assert not response.ok
    assert response.operation == "accept"
    assert response.status == "input_required"
    assert response.error is not None
    assert "attach" in response.error["action"]
