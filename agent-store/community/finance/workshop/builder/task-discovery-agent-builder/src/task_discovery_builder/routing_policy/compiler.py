"""Canonical compiler and deterministic evaluator for routing policies."""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from typing import Any, Iterable, Mapping, NamedTuple

from .models import (
    ConditionKind,
    PolicyCondition,
    PolicyEvaluation,
    PolicyRule,
    PolicyVersion,
    RoundRoutingContext,
    RoutingAction,
    SourcePolicyDecision,
)

_SPECIFICITY = {
    ConditionKind.EXACT_QUESTION: 400,
    ConditionKind.PHRASE_TEMPLATE: 300,
    ConditionKind.ALL_KEYWORDS: 200,
    ConditionKind.ENTITY: 200,
}


class PolicyCompilationError(ValueError):
    """The immutable policy cannot be safely compiled."""


class PolicyConflictError(ValueError):
    """Matching rules disagree at the same effective specificity."""


def question_sha256(question: str) -> str:
    normalized = " ".join(question.casefold().split())
    return hashlib.sha256(normalized.encode("utf-8")).hexdigest()


def _canonical_digest(policy: PolicyVersion) -> str:
    payload = policy.model_dump(mode="json")
    encoded = json.dumps(
        payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


class _MatcherKey(NamedTuple):
    kind: object
    question_sha256: object
    terms: object
    entity_type: object
    entity_value: object
    rounds: object


def _matcher_key(rule: PolicyRule) -> _MatcherKey:
    condition = rule.condition
    return _MatcherKey(
        condition.kind,
        condition.question_sha256,
        condition.terms,
        condition.entity_type,
        condition.entity_value,
        rule.rounds,
    )


def _matches(condition: PolicyCondition, context: RoundRoutingContext) -> bool:
    if condition.kind is ConditionKind.EXACT_QUESTION:
        return condition.question_sha256 == context.question_sha256
    if condition.kind is ConditionKind.PHRASE_TEMPLATE:
        # Templates are normalized ordered terms. This avoids keeping raw question text
        # in the public receipt while preserving a deterministic order-sensitive match.
        positions: list[int] = []
        start = 0
        terms = context.normalized_terms
        for expected in condition.terms:
            try:
                position = terms.index(expected, start)
            except ValueError:
                return False
            positions.append(position)
            start = position + 1
        return bool(positions)
    if condition.kind is ConditionKind.ALL_KEYWORDS:
        return set(condition.terms).issubset(context.normalized_terms)
    return any(
        entity.entity_type == condition.entity_type
        and entity.value == condition.entity_value
        for entity in context.entities
    )


@dataclass(frozen=True)
class CompiledPolicy:
    policy: PolicyVersion
    digest: str
    source_catalog: frozenset[str]

    def evaluate(
        self,
        context: RoundRoutingContext,
        visible_source_ids: Iterable[str],
    ) -> PolicyEvaluation:
        """Evaluate only authorization-filtered sources supplied by the caller."""

        visible = tuple(dict.fromkeys(visible_source_ids))
        if any(source_id not in self.source_catalog for source_id in visible):
            raise PolicyCompilationError("visible source is absent from compiled catalog")

        matching_rules = []
        for rule in self.policy.rules:
            if rule.rounds and context.round_number not in rule.rounds:
                continue
            if _matches(rule.condition, context):
                matching_rules.append(rule)
        matches = tuple(matching_rules)
        decisions: list[SourcePolicyDecision] = []
        for source_id in visible:
            candidates = tuple(rule for rule in matches if source_id in rule.source_ids)
            if not candidates:
                decisions.append(SourcePolicyDecision(
                    source_id=source_id,
                    action=RoutingAction.ELIGIBLE,
                    specificity=0,
                    reason_code="no-rule-eligible",
                ))
                continue
            specificity = max(_SPECIFICITY[rule.condition.kind] for rule in candidates)
            effective = tuple(
                rule for rule in candidates
                if _SPECIFICITY[rule.condition.kind] == specificity
            )
            actions = {rule.action for rule in effective}
            if len(actions) != 1:
                rule_ids = ",".join(sorted(rule.rule_id for rule in effective))
                raise PolicyConflictError(
                    f"policy-conflict:{source_id}:{specificity}:{rule_ids}"
                )
            action = next(iter(actions))
            reason_codes = sorted({rule.reason_code for rule in effective})
            decisions.append(SourcePolicyDecision(
                source_id=source_id,
                action=action,
                matched_rule_ids=tuple(sorted(rule.rule_id for rule in effective)),
                specificity=specificity,
                reason_code=reason_codes[0] if len(reason_codes) == 1 else "business-rule",
            ))

        return PolicyEvaluation(
            policy_id=self.policy.policy_id,
            policy_version=self.policy.version,
            policy_digest=self.digest,
            round_number=context.round_number,
            decisions=tuple(decisions),
        )


def compile_policy(
    policy: PolicyVersion,
    *,
    source_catalog: Iterable[str],
) -> CompiledPolicy:
    catalog = frozenset(source_catalog)
    if not catalog:
        raise PolicyCompilationError("source catalog cannot be empty")
    unknown_sources = set()
    for rule in policy.rules:
        for source_id in rule.source_ids:
            if source_id not in catalog:
                unknown_sources.add(source_id)
    unknown = sorted(unknown_sources)
    if unknown:
        raise PolicyCompilationError("unknown policy sources: " + ", ".join(unknown))

    actions_by_matcher: dict[tuple[object, ...], dict[str, set[RoutingAction]]] = {}
    for rule in policy.rules:
        by_source = actions_by_matcher.setdefault(_matcher_key(rule), {})
        for source_id in rule.source_ids:
            by_source.setdefault(source_id, set()).add(rule.action)
    conflicting_sources = []
    for by_source in actions_by_matcher.values():
        for source_id, actions in by_source.items():
            if len(actions) > 1:
                conflicting_sources.append(source_id)
    conflicts = sorted(conflicting_sources)
    if conflicts:
        raise PolicyCompilationError(
            "same-specificity policy conflict for sources: " + ", ".join(conflicts)
        )
    return CompiledPolicy(
        policy=policy,
        digest=_canonical_digest(policy),
        source_catalog=catalog,
    )


def import_legacy_business_rules(
    payload: Mapping[str, Any],
    *,
    tenant_id: str,
    purpose: str,
    owner_id: str,
    source_catalog_version: str,
    source_catalog: Iterable[str],
) -> CompiledPolicy:
    """Import the former match_all/source_kinds format without activating it."""

    if set(payload) != {"version", "rules"} or not isinstance(payload["rules"], list):
        raise PolicyCompilationError("legacy rules require version and rules")
    rules: list[PolicyRule] = []
    for raw in payload["rules"]:
        if not isinstance(raw, dict) or not {
            "rule_id", "match_all", "source_kinds"
        }.issubset(raw) or not set(raw).issubset({
            "rule_id", "match_all", "source_kinds", "first_round_only"
        }):
            raise PolicyCompilationError("invalid legacy business rule fields")
        if not isinstance(raw["match_all"], list) or not isinstance(
            raw["source_kinds"], list
        ):
            raise PolicyCompilationError("legacy terms and sources must be lists")
        rules.append(PolicyRule(
            rule_id=raw["rule_id"],
            condition=PolicyCondition(
                kind=ConditionKind.ALL_KEYWORDS,
                terms=tuple(raw["match_all"]),
            ),
            action=RoutingAction.REQUIRED,
            source_ids=tuple(raw["source_kinds"]),
            rounds=(1,) if raw.get("first_round_only", True) else (),
            reason_code="legacy-required-rule",
        ))
    policy = PolicyVersion(
        policy_id=f"legacy:{payload['version']}",
        version=payload["version"],
        tenant_id=tenant_id,
        purpose=purpose,
        owner_id=owner_id,
        source_catalog_version=source_catalog_version,
        rules=tuple(rules),
        provenance="legacy-json-import",
    )
    return compile_policy(policy, source_catalog=source_catalog)
