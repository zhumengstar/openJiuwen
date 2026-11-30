from __future__ import annotations

from dataclasses import replace
from uuid import uuid4

from intent_ingestion import IntentRecord
from intent_ingestion.feedback import FindingFeedback
from intent_ingestion.revision import (
    CatalogChange,
    CatalogRevisionProposal,
    apply_catalog_revision,
)


def _finding(kind: str, location: str, name: str = "信用卡") -> FindingFeedback:
    return FindingFeedback(
        finding_id=f"structure-{abs(hash((kind, location))) % 10**16:016x}",
        finding_kind=kind,
        status="conflict",
        affected_intents=(name,),
        locations=(location,),
        evidence=("同名 Intent 只能位于一个 Layer 路径",),
        reason="同名 Intent 只能位于一个 Layer 路径",
        suggestion=None,
        user_action_required="确认或调整建议；确认后可请求 Agent 生成受控修订草案",
    )


def _row(layer: str, name: str = "信用卡", description: str = "信用卡服务") -> IntentRecord:
    return IntentRecord(name, description, layer)


def _proposal(findings, changes) -> CatalogRevisionProposal:
    return CatalogRevisionProposal(
        proposal_id=uuid4().hex,
        source_version=2,
        source_baseline=1,
        changes=tuple(changes),
        created_at="2026-08-27T00:00:00+00:00",
    )


def _intents():
    return (
        _row("信用卡", description="信用卡业务域入口"),
        _row("信用卡.信用卡", description="信用卡菜单页"),
    )


def test_structural_dependent_resolved_by_other_change_is_accepted() -> None:
    """同名冲突只改其中一行：另一条同名 finding 视为已被消除，无需 change。"""
    intents = _intents()
    pair_a = _finding("same_intent_multiple_paths", "信用卡")
    pair_b = _finding("same_intent_multiple_paths", "信用卡.信用卡")
    target = intents[1]
    proposal = _proposal(
        (pair_a, pair_b),
        [
            CatalogChange(
                finding_id=pair_b.finding_id,
                action="replace",
                reason="子行改名消歧，根行保持业务域语义",
                before=target,
                after=replace(target, intent_name="信用卡服务"),
            )
        ],
    )

    revised = apply_catalog_revision(
        intents,
        proposal,
        {pair_a.finding_id: pair_a, pair_b.finding_id: pair_b},
    )

    names = sorted(item.intent_name for item in revised)
    assert names == ["信用卡", "信用卡服务"]
    layers = sorted(item.layer for item in revised)
    assert layers == ["信用卡", "信用卡.信用卡"]


def test_structural_dependent_without_change_passes_guard_layer() -> None:
    """
    守卫层只做子集放行，不在此处判定 dependent 是否真被消除；消除与否 由 service 在 apply 后重跑结构检查收口（负向路径见
    test_controlled_catalog_revision.py::test_unresolved_structural_dependent_fails_service_recheck）。
    """
    intents = _intents()
    pair_a = _finding("same_intent_multiple_paths", "信用卡")
    pair_b = _finding("same_intent_multiple_paths", "信用卡.信用卡")
    deep = _finding("path_too_deep", "信用卡.信用卡.信用卡.分期", name="信用卡分期")
    proposal = _proposal(
        (pair_a, pair_b, deep),
        [
            CatalogChange(
                finding_id=pair_b.finding_id,
                action="replace",
                reason="子行改名消歧",
                before=intents[1],
                after=replace(intents[1], intent_name="信用卡服务"),
            )
        ],
    )

    revised = apply_catalog_revision(
        intents,
        proposal,
        {
            pair_a.finding_id: pair_a,
            pair_b.finding_id: pair_b,
            deep.finding_id: deep,
        },
    )
    assert any(item.layer == "信用卡.信用卡" for item in revised)


def test_semantic_dependent_implicitly_resolved() -> None:
    """语义类 finding 被其他 change 隐式消除时也允许——消除是否真正生效 由 service 在 apply 后重跑语义复验兜底，守卫层不做 kind 限制。"""
    intents = _intents()
    structure = _finding("same_intent_multiple_paths", "信用卡.信用卡")
    semantic = FindingFeedback(
        finding_id="semantic-0123456789abcdef",
        finding_kind="description_boundary_overlap",
        status="conflict",
        affected_intents=("信用卡",),
        locations=("信用卡",),
        evidence=("描述边界重叠",),
        reason="边界重叠",
        suggestion=None,
        user_action_required="已确认，可生成修订草案",
    )
    target = intents[1]
    proposal = _proposal(
        (structure, semantic),
        [
            CatalogChange(
                finding_id=structure.finding_id,
                action="replace",
                reason="改名消歧",
                before=target,
                after=replace(target, intent_name="信用卡服务"),
            )
        ],
    )

    revised = apply_catalog_revision(
        intents,
        proposal,
        {structure.finding_id: structure, semantic.finding_id: semantic},
    )
    assert len(revised) == len(intents)
