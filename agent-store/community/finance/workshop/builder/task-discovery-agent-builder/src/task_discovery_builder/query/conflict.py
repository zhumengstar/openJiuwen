"""Versioned field-level authority and temporal conflict policy."""

from __future__ import annotations

from dataclasses import dataclass

from .models import Claim, ConflictSet


@dataclass(frozen=True)
class AuthorityPolicy:
    version: str
    priorities: dict[str, tuple[str, ...]]

    def priority(self, predicate: str, source_kind: str) -> int:
        order = self.priorities.get(predicate, ())
        return order.index(source_kind) if source_kind in order else len(order) + 10


DEFAULT_POLICY = AuthorityPolicy(
    version="authority-policy-v1",
    priorities={
        "expert_role": ("document", "news", "people"),
        "tenure": ("document", "news"),
        "public_activity": ("calendar", "news"),
    },
)


def resolve_conflicts(
    claims: tuple[Claim, ...],
    evidence_sources: dict[str, str],
    policy: AuthorityPolicy = DEFAULT_POLICY,
) -> tuple[tuple[Claim, ...], tuple[ConflictSet, ...]]:
    identical: dict[tuple[str, str, str, str | None, str | None], Claim] = {}
    for claim in claims:
        identity = (
            claim.subject,
            claim.predicate,
            str(claim.value),
            claim.valid_from,
            claim.valid_to,
        )
        current = identical.get(identity)
        if current is None:
            identical[identity] = claim
        else:
            identical[identity] = current.model_copy(
                update={
                    "evidence_ids": tuple(dict.fromkeys(current.evidence_ids + claim.evidence_ids)),
                    "derivation_summary": "由多个授权来源交叉支持。",
                }
            )
    by_key: dict[tuple[str, str], list[Claim]] = {}
    for claim in identical.values():
        by_key.setdefault((claim.subject, claim.predicate), []).append(claim)
    resolved: list[Claim] = []
    conflicts: list[ConflictSet] = []
    for (_, predicate), group in by_key.items():
        values = {str(item.value) for item in group}
        if predicate == "public_activity" or len(values) <= 1:
            resolved.extend(group)
            continue
        ranked = sorted(
            group,
            key=lambda item: min(
                (policy.priority(predicate, evidence_sources.get(eid, "")) for eid in item.evidence_ids),
                default=99,
            ),
        )
        first_priority = min(
            (policy.priority(predicate, evidence_sources.get(eid, "")) for eid in ranked[0].evidence_ids),
            default=99,
        )
        second_priority = min(
            (policy.priority(predicate, evidence_sources.get(eid, "")) for eid in ranked[1].evidence_ids),
            default=99,
        )
        if first_priority < second_priority:
            winner = ranked[0].model_copy(update={"status": "confirmed", "policy_version": policy.version})
            resolved.append(winner)
            resolved.extend(
                item.model_copy(update={"status": "conflicted", "policy_version": policy.version})
                for item in ranked[1:]
            )
            resolution = f"按 {policy.version} 采用字段权威级别更高的来源，同时保留其他主张。"
            needs_input = None
        else:
            resolved.extend(item.model_copy(update={"status": "conflicted"}) for item in ranked)
            resolution = None
            needs_input = f"请确认 {predicate} 应采用哪一条记录。"
        conflicts.append(
            ConflictSet(
                conflict_id=f"conflict-{predicate}-{len(conflicts)+1}",
                predicate=predicate,
                claim_ids=tuple(item.claim_id for item in ranked),
                difference="同一字段存在不同取值：" + " / ".join(sorted(values)),
                impact="影响最终业务结论",
                resolution=resolution,
                needs_input=needs_input,
            )
        )
    return tuple(resolved), tuple(conflicts)
