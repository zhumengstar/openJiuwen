from __future__ import annotations

from datetime import UTC, datetime

import pytest
from pydantic import ValidationError

from task_discovery_builder.routing_policy import (
    ConditionKind,
    NormalizedEntity,
    PolicyCompilationError,
    PolicyCondition,
    PolicyConflictError,
    PolicyRule,
    PolicyVersion,
    RoundRoutingContext,
    RoutingAction,
    compile_policy,
    import_legacy_business_rules,
    question_sha256,
)

CATALOG = ("mail", "document", "todo", "news")
QUESTION = "联创项目复盘材料对外共享前需要做什么？"


def _context(*, round_number: int = 1) -> RoundRoutingContext:
    return RoundRoutingContext(
        original_question_ref="question:case-028",
        question_sha256=question_sha256(QUESTION),
        current_objective="确认复盘材料的对外共享要求",
        normalized_terms=("联创项目", "复盘材料", "对外共享", "新要求"),
        entities=(NormalizedEntity(entity_type="project", value="联创项目"),),
        verified_clue_refs=("clue:policy-number",) if round_number > 1 else (),
        remaining_gap_codes=("effective-date",),
        attempted_source_ids=("mail",) if round_number > 1 else (),
        remaining_budget=3,
        round_number=round_number,
    )


def _policy(*rules: PolicyRule) -> PolicyVersion:
    return PolicyVersion(
        policy_id="policy:task-discovery",
        version="v1",
        tenant_id="tenant:demo",
        purpose="purpose:knowledge-query",
        owner_id="team:operations",
        source_catalog_version="catalog:v1",
        rules=tuple(rules),
        provenance="business-workbench",
        effective_from=datetime(2026, 9, 20, tzinfo=UTC),
    )


def test_exact_rule_overrides_template_and_every_visible_source_has_reason() -> None:
    policy = _policy(
        PolicyRule(
            rule_id="template-document",
            condition=PolicyCondition(
                kind=ConditionKind.PHRASE_TEMPLATE,
                terms=("复盘材料", "对外共享"),
            ),
            action=RoutingAction.ELIGIBLE,
            source_ids=("document",),
            reason_code="template-eligible",
        ),
        PolicyRule(
            rule_id="exact-document",
            condition=PolicyCondition(
                kind=ConditionKind.EXACT_QUESTION,
                question_sha256=question_sha256(QUESTION),
            ),
            action=RoutingAction.REQUIRED,
            source_ids=("document",),
            reason_code="exact-required",
        ),
        PolicyRule(
            rule_id="exclude-news",
            condition=PolicyCondition(
                kind=ConditionKind.ALL_KEYWORDS,
                terms=("复盘材料", "对外共享"),
            ),
            action=RoutingAction.EXCLUDED,
            source_ids=("news",),
            reason_code="not-public-news",
        ),
    )
    compiled = compile_policy(policy, source_catalog=CATALOG)
    result = compiled.evaluate(_context(), ("mail", "document", "todo", "news"))

    assert result.required_source_ids == ("document",)
    assert result.eligible_source_ids == ("mail", "todo")
    assert result.excluded_source_ids == ("news",)
    assert len(result.decisions) == 4
    document = next(item for item in result.decisions if item.source_id == "document")
    assert document.matched_rule_ids == ("exact-document",)
    assert document.reason_code == "exact-required"


def test_evaluation_never_restores_a_source_absent_from_visible_authorized_set() -> None:
    compiled = compile_policy(
        _policy(PolicyRule(
            rule_id="mail-required",
            condition=PolicyCondition(
                kind=ConditionKind.ALL_KEYWORDS,
                terms=("复盘材料",),
            ),
            action=RoutingAction.REQUIRED,
            source_ids=("mail",),
        )),
        source_catalog=CATALOG,
    )
    result = compiled.evaluate(_context(), ("document", "todo"))
    assert {item.source_id for item in result.decisions} == {"document", "todo"}
    assert "mail" not in result.required_source_ids


def test_source_order_does_not_change_policy_digest_or_actions() -> None:
    policy = _policy(PolicyRule(
        rule_id="project-mail",
        condition=PolicyCondition(
            kind=ConditionKind.ENTITY,
            entity_type="project",
            entity_value="联创项目",
        ),
        action=RoutingAction.REQUIRED,
        source_ids=("mail",),
    ))
    left = compile_policy(policy, source_catalog=CATALOG)
    right = compile_policy(policy, source_catalog=reversed(CATALOG))
    assert left.digest == right.digest
    assert left.evaluate(_context(), CATALOG).model_dump() == right.evaluate(
        _context(), CATALOG
    ).model_dump()


def test_same_specificity_conflict_fails_closed_at_compile_or_evaluation() -> None:
    identical_matcher = _policy(
        PolicyRule(
            rule_id="required-mail",
            condition=PolicyCondition(
                kind=ConditionKind.ALL_KEYWORDS, terms=("复盘材料",)
            ),
            action=RoutingAction.REQUIRED,
            source_ids=("mail",),
        ),
        PolicyRule(
            rule_id="excluded-mail",
            condition=PolicyCondition(
                kind=ConditionKind.ALL_KEYWORDS, terms=("复盘材料",)
            ),
            action=RoutingAction.EXCLUDED,
            source_ids=("mail",),
        ),
    )
    with pytest.raises(PolicyCompilationError, match="conflict"):
        compile_policy(identical_matcher, source_catalog=CATALOG)

    different_matchers = _policy(
        PolicyRule(
            rule_id="keyword-required",
            condition=PolicyCondition(
                kind=ConditionKind.ALL_KEYWORDS, terms=("复盘材料",)
            ),
            action=RoutingAction.REQUIRED,
            source_ids=("mail",),
        ),
        PolicyRule(
            rule_id="entity-excluded",
            condition=PolicyCondition(
                kind=ConditionKind.ENTITY,
                entity_type="project",
                entity_value="联创项目",
            ),
            action=RoutingAction.EXCLUDED,
            source_ids=("mail",),
        ),
    )
    compiled = compile_policy(different_matchers, source_catalog=CATALOG)
    with pytest.raises(PolicyConflictError, match="policy-conflict"):
        compiled.evaluate(_context(), CATALOG)


def test_round_scope_and_legacy_import_are_explicit_and_fail_closed() -> None:
    compiled = import_legacy_business_rules(
        {
            "version": "business-v1",
            "rules": [{
                "rule_id": "mail-first-round",
                "match_all": ["复盘材料"],
                "source_kinds": ["mail"],
                "first_round_only": True,
            }],
        },
        tenant_id="tenant:demo",
        purpose="purpose:knowledge-query",
        owner_id="team:operations",
        source_catalog_version="catalog:v1",
        source_catalog=CATALOG,
    )
    first = compiled.evaluate(_context(round_number=1), CATALOG)
    second = compiled.evaluate(_context(round_number=2), CATALOG)
    assert first.required_source_ids == ("mail",)
    assert "mail" in second.eligible_source_ids
    assert compiled.policy.provenance == "legacy-json-import"

    with pytest.raises(PolicyCompilationError, match="unknown policy sources"):
        import_legacy_business_rules(
            {
                "version": "business-v1",
                "rules": [{
                    "rule_id": "unknown",
                    "match_all": ["复盘材料"],
                    "source_kinds": ["secret-source"],
                }],
            },
            tenant_id="tenant:demo",
            purpose="purpose:knowledge-query",
            owner_id="team:operations",
            source_catalog_version="catalog:v1",
            source_catalog=CATALOG,
        )


@pytest.mark.parametrize(
    "condition",
    [
        {"kind": "exact-question", "terms": ("x",)},
        {"kind": "phrase-template"},
        {"kind": "entity", "entity_type": "project"},
    ],
)
def test_incomplete_condition_shapes_are_rejected(condition) -> None:
    with pytest.raises(ValidationError):
        PolicyCondition.model_validate(condition)
