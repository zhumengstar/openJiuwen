from __future__ import annotations

import asyncio
from collections.abc import Sequence
from pathlib import Path

from intent_ingestion import IntentIngestionService
from intent_ingestion.ingestion import read_intent_list
from intent_ingestion.runtime import IntentIngestionAgent
from intent_ingestion.validation.semantic import (
    CoverageSummary,
    SemanticCandidate,
    SemanticFinding,
)

EXAMPLES = Path(__file__).parents[2] / "examples" / "intent_ingestion" / "revision"


class RevisionDiscovery:
    async def discover(self, intents, structure):
        del structure
        indexed = {item.intent_name: item for item in intents}
        pairs = len(intents) * (len(intents) - 1) // 2
        candidates = ()
        if {"车辆出险报案", "车险报案"} <= set(indexed):
            candidates = (
                SemanticCandidate(
                    (
                        indexed["车辆出险报案"].layer,
                        indexed["车险报案"].layer,
                    ),
                    "synonym_or_duplicate",
                    ("两个名称和描述可能表达相同处理目标",),
                ),
            )
        return candidates, CoverageSummary(
            "candidate_discovery",
            pairs,
            pairs,
        )


class RevisionReviewer:
    async def review(
        self,
        candidates: Sequence[SemanticCandidate],
        intents,
        structure,
    ):
        del structure
        indexed = {item.layer: item for item in intents}
        findings: list[SemanticFinding] = []
        for item in candidates:
            intent_names: list[str] = []
            intent_descriptions: list[str] = []
            for path in item.intent_paths:
                intent_names.append(indexed[path].intent_name)
                intent_descriptions.append(indexed[path].intent_description)
            findings.append(
                SemanticFinding(
                    item.intent_paths,
                    item.conflict_type,
                    "needs_review",
                    tuple(intent_names),
                    tuple(intent_descriptions),
                    item.evidence,
                    "需要业务人员确认两个 Intent 是否应合并",
                )
            )
        return tuple(findings), CoverageSummary(
            "conflict_review",
            len(candidates),
            len(candidates),
        )


def _domain(storage: Path) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=RevisionDiscovery(),
        conflict_reviewer=RevisionReviewer(),
    )


def _online(storage: Path) -> IntentIngestionAgent:
    return IntentIngestionAgent(_domain(storage))


def _accept(online: IntentIngestionAgent):
    return asyncio.run(
        online.handle(
            "请验收这份已分层 Intent 清单",
            [EXAMPLES / "initial-intents.csv"],
        )
    )


def test_example_files_are_complete_and_repeatable() -> None:
    initial, initial_summary = read_intent_list(EXAMPLES / "initial-intents.csv")
    revised, revised_summary = read_intent_list(EXAMPLES / "revised-intents.csv")

    assert len(initial) == 5 and initial_summary["format"] == "csv"
    assert len(revised) == 4 and revised_summary["format"] == "csv"
    assert (EXAMPLES / "invalid-revision.csv").is_file()
    assert (EXAMPLES / "new-layer-principles.md").read_text(encoding="utf-8").startswith("| 层级 |")
    assert (EXAMPLES / "invalid-agent-config.yml").read_text(encoding="utf-8").strip() == "output_format: json"


def test_user_decision_is_persisted_and_only_linked_finding_changes(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    online = _online(storage)
    accepted = _accept(online)
    assert accepted.status == "needs_review"
    finding_id = accepted.result["feedback"]["items"][0]["finding_id"]

    decided = asyncio.run(
        online.handle(
            "业务确认这两个意图边界不同",
            data={
                "operation": "continue",
                "work_id": accepted.work_id,
                "decision": "reject",
                "finding_id": finding_id,
            },
        )
    )
    queried = asyncio.run(
        online.handle(
            "查询当前任务",
            data={"operation": "query", "work_id": accepted.work_id},
        )
    )
    bound_note = asyncio.run(
        online.handle(
            "为已处理问题补充备注",
            data={
                "operation": "continue",
                "work_id": accepted.work_id,
                "decision": "note",
                "finding_id": finding_id,
            },
        )
    )
    result = asyncio.run(
        online.handle(
            "查看当前验收结果",
            data={"operation": "result", "work_id": accepted.work_id},
        )
    )
    restored = _domain(storage).resume_task(accepted.work_id)

    assert decided.ok and result.status == "passed"
    assert queried.result["semantic"]["active_finding_count"] == 0
    assert queried.result["feedback"]["active_count"] == 0
    assert not bound_note.ok
    assert bound_note.error["material"] == "finding_decision"
    assert restored.task.current_input_version == 1
    assert restored.decisions[-1].finding_id == finding_id
    assert result.result["resolved_findings"][0]["resolution"] == "rejected_by_user"

    note_storage = tmp_path / "note-state"
    separate = _online(note_storage)
    pending = _accept(separate)
    noted = asyncio.run(
        separate.handle(
            "补充说明：后续再确认业务口径",
            data={
                "operation": "continue",
                "work_id": pending.work_id,
                "decision": "note",
            },
        )
    )
    still_pending = asyncio.run(
        separate.handle(
            "查看结果",
            data={"operation": "result", "work_id": pending.work_id},
        )
    )
    assert noted.ok and still_pending.status == "needs_review"


def test_full_revision_returns_complete_result_and_preserves_versions(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    online = _online(storage)
    accepted = _accept(online)

    revised = asyncio.run(
        online.handle(
            "我已修改完整清单，请重新验收",
            [EXAMPLES / "revised-intents.csv"],
            data={"operation": "continue", "work_id": accepted.work_id},
        )
    )
    state = _domain(storage).resume_task(accepted.work_id)

    assert revised.ok and revised.status == "passed"
    assert revised.result["task"]["current_input_version"] == 2
    assert revised.result["structure"]["passed"]
    assert revised.result["semantic"]["candidate_coverage"]["scope_size"] == 6
    assert revised.result["feedback"]["items"] == []
    assert revised.result["acceptance"]["conclusion"] == "passed"
    assert [item.version for item in state.input_versions] == [1, 2]
    assert state.task.current_baseline == 1
    assert state.review_rounds[-1].input_version == 2

    invalid = asyncio.run(
        online.handle(
            "再次提交修订",
            [EXAMPLES / "invalid-revision.csv"],
            data={"operation": "continue", "work_id": accepted.work_id},
        )
    )
    assert not invalid.ok and invalid.status == "input_required"
    assert _domain(storage).resume_task(accepted.work_id).task.current_input_version == 2


def test_baseline_changes_only_after_explicit_confirmation(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    online = _online(storage)
    accepted = _accept(online)
    request = {
        "operation": "continue",
        "work_id": accepted.work_id,
        "layer_principles": str(EXAMPLES / "new-layer-principles.md"),
    }

    unconfirmed = asyncio.run(
        online.handle(
            "按新的分层原则重新验收",
            [EXAMPLES / "revised-intents.csv"],
            data=request,
        )
    )
    unchanged = _domain(storage).resume_task(accepted.work_id)
    assert not unconfirmed.ok and unconfirmed.status == "input_required"
    assert (unchanged.task.current_input_version, unchanged.task.current_baseline) == (
        1,
        1,
    )

    confirmed = asyncio.run(
        online.handle(
            "我确认变更验收基线并重新验收",
            [EXAMPLES / "revised-intents.csv"],
            data={**request, "confirm_baseline_change": True},
        )
    )
    changed = _domain(storage).resume_task(accepted.work_id)
    assert confirmed.ok and confirmed.status == "passed"
    assert (changed.task.current_input_version, changed.task.current_baseline) == (
        2,
        2,
    )
    assert changed.baselines[-1].parent_baseline == 1
    assert changed.review_rounds[-1].baseline == 2

    other_storage = tmp_path / "invalid-config-state"
    other = _online(other_storage)
    initial = _accept(other)
    invalid = asyncio.run(
        other.handle(
            "确认按新配置重新验收",
            [EXAMPLES / "revised-intents.csv"],
            data={
                "operation": "continue",
                "work_id": initial.work_id,
                "agent_config": str(EXAMPLES / "invalid-agent-config.yml"),
                "confirm_baseline_change": True,
            },
        )
    )
    state = _domain(other_storage).resume_task(initial.work_id)
    assert not invalid.ok and invalid.status == "input_required"
    assert (state.task.current_input_version, state.task.current_baseline) == (1, 1)


def test_stopped_task_keeps_history_and_rejects_more_work(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    online = _online(storage)
    accepted = _accept(online)

    stopped = asyncio.run(
        online.handle(
            "停止当前任务",
            data={
                "operation": "stop",
                "work_id": accepted.work_id,
                "reason": "用户决定暂不继续",
            },
        )
    )
    queried = asyncio.run(
        online.handle(
            "查询停止后的任务",
            data={"operation": "query", "work_id": accepted.work_id},
        )
    )
    continued = asyncio.run(
        online.handle(
            "继续提交修订",
            [EXAMPLES / "revised-intents.csv"],
            data={"operation": "continue", "work_id": accepted.work_id},
        )
    )

    assert stopped.ok and stopped.status == "stopped"
    assert queried.ok and queried.result["task"]["stop_reason"] == "用户决定暂不继续"
    assert queried.result["review_round_count"] == 1
    assert queried.result["review_rounds"] == []
    assert not continued.ok and continued.status == "input_required"
    assert "stopped task" in continued.error["reason"]
