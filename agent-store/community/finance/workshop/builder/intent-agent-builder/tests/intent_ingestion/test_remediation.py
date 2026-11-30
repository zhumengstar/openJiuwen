from __future__ import annotations

import asyncio

from intent_ingestion.feedback import SuggestedAction, build_feedback
from intent_ingestion.validation import StructureFinding
from intent_ingestion.validation.semantic import SemanticFinding


def test_structure_and_semantic_findings_remain_traceable() -> None:
    structure = StructureFinding(
        "missing_parent",
        "信用卡挂失",
        "银行业务.银行卡业务.信用卡挂失",
        "必须存在父路径 Intent",
        "缺少父路径：银行业务.银行卡业务",
    )
    semantic = SemanticFinding(
        ("卡业务.信用卡挂失", "卡业务.信用卡丢失"),
        "synonym_or_duplicate",
        "conflict",
        ("信用卡挂失", "信用卡丢失"),
        ("信用卡遗失后挂失", "信用卡丢失后冻结"),
        ("两者均处理信用卡遗失",),
        "两个 Intent 的处理目标重叠",
    )

    result = asyncio.run(build_feedback((structure,), (semantic,)))

    assert len(result.items) == 2
    assert {item.status for item in result.items} == {"conflict"}
    assert all(item.locations and item.evidence and item.reason for item in result.items)
    assert all(item.suggestion is not None for item in result.items)
    assert all("受控修订草案" in item.user_action_required for item in result.items)


def test_three_semantic_states_are_distinct_and_uncertain_has_no_plan() -> None:
    base = {
        "intent_paths": ("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
        "conflict_type": "description_boundary_overlap",
        "intent_names": ("信用卡挂失", "储蓄卡挂失"),
        "descriptions": ("信用卡挂失", "储蓄卡挂失"),
        "evidence": ("描述都含有卡挂失",),
    }
    finding_states = (
        ("conflict", "边界重叠"),
        ("not_conflict", "对象不同，边界明确"),
        ("needs_review", "需要业务人员确认适用范围"),
    )
    finding_items: list[SemanticFinding] = []
    for status, reason in finding_states:
        finding_items.append(SemanticFinding(status=status, reason=reason, **base))
    findings = tuple(finding_items)

    result = asyncio.run(build_feedback((), findings))
    by_status = {item.status: item for item in result.items}

    assert set(by_status) == {"conflict", "not_conflict", "needs_review"}
    assert by_status["conflict"].suggestion is not None
    assert by_status["not_conflict"].suggestion is None
    assert by_status["needs_review"].suggestion is None
    assert "补充" in by_status["needs_review"].user_action_required


class CustomSuggestion:
    async def suggest(self, finding):
        return SuggestedAction(
            finding.intent_names,
            "分别补充包含范围和排除范围",
            "原描述边界重叠",
            "使两个意图描述正交",
            "请业务人员确认新的边界",
        )


def test_configured_suggestion_is_actionable_but_not_executed() -> None:
    finding = SemanticFinding(
        ("A.X", "A.Y"),
        "description_boundary_overlap",
        "conflict",
        ("X", "Y"),
        ("处理卡服务", "处理卡业务"),
        ("两个描述未限定对象",),
        "边界重叠",
    )

    result = asyncio.run(build_feedback((), (finding,), suggestion_port=CustomSuggestion()))

    suggestion = result.items[0].suggestion
    assert suggestion is not None
    assert suggestion.action == "分别补充包含范围和排除范围"
    assert suggestion.confirmation_needed


def test_insufficient_evidence_requests_confirmation_without_fake_solution() -> None:
    finding = SemanticFinding(
        ("A.X", "A.Y"),
        "description_boundary_overlap",
        "needs_review",
        ("X", "Y"),
        ("描述 X", "描述 Y"),
        (),
        "智能阶段证据不足",
    )

    result = asyncio.run(build_feedback((), (finding,)))

    assert result.items[0].suggestion is None
    assert "补充" in result.items[0].user_action_required
