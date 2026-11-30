from __future__ import annotations

import asyncio
from pathlib import Path

from test_review_round import CountingDiscovery, CountingReviewer

from intent_ingestion import InputIssue, IntentIngestionService
from intent_ingestion.ingestion import read_intent_list
from intent_ingestion.runtime import IntentIngestionAgent
from intent_ingestion.validation.semantic import SemanticFinding

EXAMPLES = Path(__file__).parents[2] / "examples" / "intent_ingestion" / "first-acceptance"


class NeedsReviewReviewer(CountingReviewer):
    async def review(self, candidates, intents, structure):
        findings, coverage = await super().review(candidates, intents, structure)
        return (
            tuple(
                SemanticFinding(
                    item.intent_paths,
                    item.conflict_type,
                    "needs_review",
                    item.intent_names,
                    item.descriptions,
                    item.evidence,
                    "需要业务人员确认边界",
                )
                for item in findings
            ),
            coverage,
        )


def _online(
    storage: Path,
    *,
    reviewer=None,
) -> IntentIngestionAgent:
    return IntentIngestionAgent(
        IntentIngestionService(
            storage,
            candidate_discovery=CountingDiscovery(),
            conflict_reviewer=reviewer or CountingReviewer(),
        )
    )


def test_example_files_are_non_sensitive_and_repeatably_readable() -> None:
    records, summary = read_intent_list(EXAMPLES / "intents.csv")

    assert summary["format"] == "csv"
    assert len(records) == 5
    assert (EXAMPLES / "custom-layer-principles.md").read_text(encoding="utf-8").startswith("| 层级 |")
    assert (EXAMPLES / "agent-config.yml").read_text(encoding="utf-8").strip() == "output_format: same_as_input"
    try:
        read_intent_list(EXAMPLES / "invalid-missing-description.csv")
    except InputIssue as exc:
        assert "intent_description" in exc.reason
    else:
        raise AssertionError("invalid example must be rejected")


def test_default_first_acceptance_returns_evidence_without_formal_delivery(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    response = asyncio.run(
        _online(storage).handle(
            "请验收这份清单",
            [EXAMPLES / "intents.csv"],
        )
    )

    assert response.ok and response.status == "not_accepted"
    assert response.result is not None
    result = response.result
    assert result["task"]["materials"]["layer_principles"]["source"] == "default"
    assert result["task"]["current_input_version"] == 1
    assert result["task"]["current_baseline"] == 1
    assert result["structure"]["passed"]
    assert result["semantic"]["candidate_coverage"]["status"] == "complete"
    assert result["semantic"]["review_coverage"]["status"] == "complete"
    assert all(
        item["evidence"] and item["locations"] and item["user_action_required"] for item in result["feedback"]["items"]
    )
    assert result["acceptance"]["formal_result"] is None
    assert not (storage / "tasks" / response.work_id / "results").exists()


def test_custom_materials_are_recorded_and_used_in_the_same_request(
    tmp_path: Path,
) -> None:
    response = asyncio.run(
        _online(tmp_path / "state").handle(
            "请按我提供的标准验收清单",
            [EXAMPLES / "intents.csv"],
            data={
                "operation": "accept",
                "layer_principles": str(EXAMPLES / "custom-layer-principles.md"),
                "agent_config": str(EXAMPLES / "agent-config.yml"),
                "task_description": "重点检查车辆保险边界",
            },
        )
    )

    assert response.ok and response.result is not None
    task = response.result["task"]
    assert task["materials"]["layer_principles"]["source"] == "user_provided"
    assert task["materials"]["agent_config"]["source"] == "user_provided"
    assert task["task_description"] == "重点检查车辆保险边界"
    assert [level["name"] for level in response.result["structure"]["principles"]["levels"]] == [
        "业务范围",
        "业务主题",
        "用户目标",
    ]


def test_invalid_file_or_principles_never_create_a_passed_task(
    tmp_path: Path,
) -> None:
    invalid_file_storage = tmp_path / "invalid-file"
    online = _online(invalid_file_storage)
    invalid_file = asyncio.run(
        online.handle(
            "请验收这份清单",
            [EXAMPLES / "invalid-missing-description.csv"],
        )
    )
    bad_principles = tmp_path / "bad-principles.md"
    bad_principles.write_text(
        "| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n| L1 | 业务范围 | 范围 |\n| L3 | 用户目标 | 目标 |\n",
        encoding="utf-8",
    )
    invalid_principles_storage = tmp_path / "invalid-principles"
    invalid_principles = asyncio.run(
        _online(invalid_principles_storage).handle(
            "执行验收",
            [EXAMPLES / "intents.csv"],
            data={"operation": "accept", "layer_principles": str(bad_principles)},
        )
    )

    assert not invalid_file.ok and invalid_file.status == "input_required"
    assert "intent_description" in (invalid_file.error or {})["reason"]
    assert not invalid_principles.ok
    assert invalid_principles.status == "input_required"
    assert invalid_principles.work_id
    assert "expected L2" in (invalid_principles.error or {})["reason"]
    tasks = invalid_file_storage / "tasks"
    assert not tasks.exists() or not any(tasks.iterdir())
    rounds = invalid_principles_storage / "tasks" / invalid_principles.work_id / "rounds"
    assert rounds.exists() and not any(rounds.iterdir())


def test_invalid_agent_configs_are_rejected_before_task_creation(
    tmp_path: Path,
) -> None:
    invalid_values = (
        "output_format: [\n",
        "unknown_option: enabled\n",
        "output_format: json\n",
    )

    for index, content in enumerate(invalid_values):
        config = tmp_path / f"invalid-{index}.yml"
        config.write_text(content, encoding="utf-8")
        storage = tmp_path / f"invalid-config-{index}"
        response = asyncio.run(
            _online(storage).handle(
                "请按配置验收清单",
                [EXAMPLES / "intents.csv"],
                data={"operation": "accept", "agent_config": str(config)},
            )
        )

        assert not response.ok
        assert response.status == "input_required"
        assert (response.error or {})["material"] == "agent_config"
        tasks = storage / "tasks"
        assert not tasks.exists() or not any(tasks.iterdir())


def test_structure_business_and_dependency_states_are_distinct(
    tmp_path: Path,
) -> None:
    business_failure = asyncio.run(
        _online(tmp_path / "business").handle(
            "验收清单",
            [EXAMPLES / "intents.csv"],
        )
    )
    pending = asyncio.run(
        _online(
            tmp_path / "pending",
            reviewer=NeedsReviewReviewer(),
        ).handle(
            "验收清单",
            [EXAMPLES / "intents.csv"],
        )
    )
    dependency_failure = asyncio.run(
        IntentIngestionAgent(IntentIngestionService(tmp_path / "dependency")).handle(
            "验收清单",
            [EXAMPLES / "intents.csv"],
        )
    )

    assert business_failure.status == "not_accepted"
    assert pending.status == "needs_review"
    assert dependency_failure.status == "failed"
    assert dependency_failure.result is not None
    assert dependency_failure.result["structure"]["passed"]
    assert dependency_failure.result["acceptance"]["conclusion"] is None
    assert dependency_failure.result["acceptance"]["reason"] == "语义检查依赖或执行失败"
