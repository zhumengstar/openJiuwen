"""Deterministically constrain and apply a catalog revision proposal."""

from __future__ import annotations

from collections.abc import Mapping, Sequence

from ..feedback import FindingFeedback
from ..models import IntentRecord
from .models import CatalogRevisionProposal

# 结构检查可产出的 finding.kind 全集（与
# validation.check_intent_structure 的 finding.code 一一对应）。
# 保留供调用方区分结构/语义 finding 使用。
# 注意：apply_catalog_revision 不再按 kind 限制隐式消除——全部
# finding 均可被同簇其他 change 隐式消除，由 apply 后的复验兜底。
STRUCTURE_FINDING_KINDS = frozenset(
    {
        "empty_path_segment",
        "path_too_deep",
        "missing_parent",
        "duplicate_layer_path",
        "same_intent_multiple_paths",
    }
)


def apply_catalog_revision(
    intents: Sequence[IntentRecord],
    proposal: CatalogRevisionProposal,
    findings: Mapping[str, FindingFeedback],
) -> tuple[IntentRecord, ...]:
    """Apply only changes that are attributable to the supplied Findings."""

    if not findings:
        raise ValueError("revision requires confirmed findings")
    by_path = {item.layer: item for item in intents}
    if len(by_path) != len(intents):
        raise ValueError("current catalog contains duplicate layer paths")

    revised: list[IntentRecord | None] = list(intents)
    positions = {item.layer: index for index, item in enumerate(revised)}
    changed_paths: set[str] = set()
    addressed: set[str] = set()
    for change in proposal.changes:
        finding = findings.get(change.finding_id)
        if finding is None:
            raise ValueError("revision references an unconfirmed finding")
        if change.before.layer not in set(finding.locations):
            raise ValueError("revision target is outside the finding evidence")
        if change.before.layer in changed_paths:
            raise ValueError("revision changes one Intent more than once")
        current = by_path.get(change.before.layer)
        if current is None or current != change.before:
            raise ValueError("revision before value does not match current catalog")

        index = positions[change.before.layer]
        if change.action == "remove":
            revised[index] = None
        else:
            if change.after is None:
                raise ValueError("revision replace change requires an after value")
            if change.after == change.before:
                raise ValueError("revision replace change has no effect")
            revised[index] = change.after
        changed_paths.add(change.before.layer)
        addressed.add(change.finding_id)

    # 未被显式 change 覆盖的 finding 视为隐式消除：一条 finding 指出的
    # 冲突可能被针对同簇其他证据行的 change 消除（典型：同名 Intent 对
    # 只需重命名其中一行，另一条同名 finding 无需 change）。消除是否
    # 真正生效由 service 在 apply 之后重跑结构检查 + 语义复验兜底——
    # 若冲突仍存在，复验会再次标出，进入下一轮裁决。
    # 设计原则：修订器的职责是消除冲突，不是为每条 finding 逐条出
    # change；guard 的职责是拦截不合格提案，不限制修法。
    result = tuple(item for item in revised if item is not None)
    if not result:
        raise ValueError("revision cannot remove the complete catalog")
    result_paths = [item.layer for item in result]
    if len(result_paths) != len(set(result_paths)):
        raise ValueError("revision produces duplicate layer paths")
    return result
