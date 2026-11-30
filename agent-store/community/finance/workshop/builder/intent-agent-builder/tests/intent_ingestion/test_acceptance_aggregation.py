from __future__ import annotations

from intent_ingestion.models import (
    AcceptanceBaseline,
    InputVersion,
    ReviewRound,
    TaskRecord,
    TaskState,
    UserDecision,
)
from intent_ingestion.reporting import aggregate_acceptance


def _state(
    *,
    structure_findings=(),
    semantic_findings=(),
    semantic_status: str = "completed",
    coverage_status: str = "complete",
    dependency_status: str = "available",
    decisions=(),
) -> TaskState:
    task = TaskRecord(
        work_id="1" * 32,
        status="active",
        materials={},
        input_version_ref="tasks/example/versions/v001/intents.jsonl",
        completeness_summary={"format": "csv"},
        task_description=None,
        created_at="2026-07-30T00:00:00Z",
    )
    evaluated = 1 if coverage_status == "complete" else 0
    coverage = {
        "stage": "test",
        "scope_size": 1,
        "evaluated_size": evaluated,
        "unexecuted": [] if evaluated else ["all"],
        "dependency_status": dependency_status,
        "status": coverage_status,
        "error": None,
    }
    review_round = ReviewRound(
        1,
        1,
        1,
        semantic_status,
        {
            "structure": {
                "passed": not structure_findings,
                "findings": list(structure_findings),
            },
            "semantic": {
                "status": semantic_status,
                "candidate_coverage": coverage,
                "review_coverage": coverage,
                "candidates": [],
                "findings": list(semantic_findings),
            },
        },
        "2026-07-30T00:01:00Z",
    )
    return TaskState(
        task,
        (InputVersion(1, task.input_version_ref, None, task.created_at),),
        (
            AcceptanceBaseline(
                1,
                "builtin://principles",
                "builtin://config",
                None,
                task.created_at,
            ),
        ),
        (review_round,),
        tuple(decisions),
    )


def _semantic(status: str = "conflict") -> dict[str, object]:
    return {
        "intent_paths": ["卡业务.信用卡挂失", "卡业务.信用卡丢失"],
        "conflict_type": "synonym_or_duplicate",
        "status": status,
        "intent_names": ["信用卡挂失", "信用卡丢失"],
        "descriptions": ["信用卡挂失", "信用卡丢失"],
        "evidence": ["表达相同目标"],
        "reason": "需要确认边界",
    }


def test_conclusion_priority_and_execution_failure_are_separate() -> None:
    conflict = aggregate_acceptance(_state(semantic_findings=(_semantic(),)))
    pending = aggregate_acceptance(_state(semantic_findings=(_semantic("needs_review"),)))
    passed = aggregate_acceptance(_state())
    failed = aggregate_acceptance(
        _state(
            semantic_status="needs_review",
            coverage_status="failed",
            dependency_status="unavailable",
        )
    )

    assert conflict.conclusion == "not_accepted"
    assert pending.conclusion == "needs_review"
    assert passed.conclusion == "passed"
    assert passed.run_status == "complete"
    assert failed.conclusion is None
    assert failed.run_status == "failed"


def test_only_current_linked_decision_changes_semantic_finding() -> None:
    pending = aggregate_acceptance(
        _state(
            semantic_findings=(_semantic("needs_review"),),
            semantic_status="needs_review",
        )
    )
    finding_id = pending.active_findings[0]["finding_id"]
    rejected = UserDecision(
        "decision-1",
        finding_id,
        "reject",
        "业务确认两个意图边界不同",
        1,
        1,
        "2026-07-30T00:02:00Z",
    )
    note = UserDecision(
        "decision-2",
        finding_id,
        "note",
        "后续继续观察",
        1,
        1,
        "2026-07-30T00:03:00Z",
    )

    result = aggregate_acceptance(
        _state(
            semantic_findings=(_semantic("needs_review"),),
            semantic_status="needs_review",
            decisions=(rejected, note),
        )
    )

    assert result.conclusion == "passed"
    assert not result.active_findings
    assert result.resolved_findings[0]["resolution"] == "rejected_by_user"


def test_structure_problem_cannot_be_overridden_by_user_decision() -> None:
    finding = {
        "code": "missing_parent",
        "intent_name": "信用卡挂失",
        "layer": "卡业务.信用卡挂失",
        "requirement": "必须存在父节点",
        "evidence": "缺少卡业务",
    }
    result = aggregate_acceptance(_state(structure_findings=(finding,)))

    assert result.conclusion == "not_accepted"
    assert result.active_findings[0]["status"] == "conflict"
