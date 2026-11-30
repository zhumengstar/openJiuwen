"""Convert findings into traceable explanations without changing task data."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import asdict, dataclass
from hashlib import sha256
from typing import Any, Protocol

from ..validation import StructureFinding
from ..validation.semantic import SemanticFinding


def _required(data: dict[str, Any], key: str) -> Any:
    try:
        return data[key]
    except KeyError as exc:
        raise ValueError(f"missing required feedback field: {key}") from exc


@dataclass(frozen=True, slots=True)
class SuggestedAction:
    """A candidate action that always requires a user decision."""

    target: tuple[str, ...]
    action: str
    rationale: str
    expected_effect: str
    confirmation_needed: str

    def __post_init__(self) -> None:
        if not self.target:
            raise ValueError("suggested action fields must be non-empty")
        text_fields = (
            self.action,
            self.rationale,
            self.expected_effect,
            self.confirmation_needed,
        )
        for value in text_fields:
            if not value.strip():
                raise ValueError("suggested action fields must be non-empty")

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SuggestedAction:
        return cls(
            target=tuple(str(value) for value in _required(data, "target")),
            action=str(_required(data, "action")),
            rationale=str(_required(data, "rationale")),
            expected_effect=str(_required(data, "expected_effect")),
            confirmation_needed=str(_required(data, "confirmation_needed")),
        )


@dataclass(frozen=True, slots=True)
class FindingFeedback:
    """One finding rendered with evidence, status, and optional suggestion."""

    finding_id: str
    finding_kind: str
    status: str
    affected_intents: tuple[str, ...]
    locations: tuple[str, ...]
    evidence: tuple[str, ...]
    reason: str
    suggestion: SuggestedAction | None
    user_action_required: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> FindingFeedback:
        suggestion = data.get("suggestion")
        return cls(
            finding_id=str(_required(data, "finding_id")),
            finding_kind=str(_required(data, "finding_kind")),
            status=str(_required(data, "status")),
            affected_intents=tuple(str(value) for value in _required(data, "affected_intents")),
            locations=tuple(str(value) for value in _required(data, "locations")),
            evidence=tuple(str(value) for value in _required(data, "evidence")),
            reason=str(_required(data, "reason")),
            suggestion=(None if suggestion is None else SuggestedAction.from_dict(dict(suggestion))),
            user_action_required=str(_required(data, "user_action_required")),
        )


@dataclass(frozen=True, slots=True)
class FeedbackResult:
    """Stable feedback returned for all or selected findings."""

    items: tuple[FindingFeedback, ...]

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> FeedbackResult:
        return cls(tuple(FindingFeedback.from_dict(dict(item)) for item in data.get("items", ())))


class SuggestionPort(Protocol):
    """Optional intelligent suggestion provider; it cannot execute changes."""

    async def suggest(self, finding: SemanticFinding) -> SuggestedAction | None:
        ...


async def build_feedback(
    structure_findings: Sequence[StructureFinding],
    semantic_findings: Sequence[SemanticFinding],
    *,
    suggestion_port: SuggestionPort | None = None,
    finding_ids: Sequence[str] | None = None,
) -> FeedbackResult:
    """Explain findings and optionally select them by stable feedback ID."""

    items = [_structure_feedback(finding) for finding in structure_findings]
    for finding in semantic_findings:
        items.append(await _semantic_feedback(finding, suggestion_port))
    items.sort(key=lambda item: item.finding_id)

    if finding_ids is not None:
        requested = set(finding_ids)
        available = {item.finding_id for item in items}
        unknown = requested - available
        if unknown:
            raise ValueError(f"unknown finding IDs: {', '.join(sorted(unknown))}")
        items = [item for item in items if item.finding_id in requested]
    return FeedbackResult(tuple(items))


def _structure_feedback(finding: StructureFinding) -> FindingFeedback:
    action_by_code = {
        "empty_path_segment": "修正 Layer 路径中的空层级",
        "path_too_deep": "核对分层原则并调整超出深度的路径",
        "missing_parent": "补充必要父 Intent，或把当前 Intent 移到已有父路径",
        "duplicate_layer_path": "为重复路径中的 Intent 分配唯一的完整 Layer 路径",
        "same_intent_multiple_paths": "澄清同名 Intent 的语义边界并确认保留位置",
    }
    suggestion = SuggestedAction(
        target=(finding.intent_name,),
        action=action_by_code.get(finding.code, "核对并修正 Layer 结构"),
        rationale=finding.evidence,
        expected_effect=f"满足要求：{finding.requirement}",
        confirmation_needed="请确认建议是否符合业务分层含义后再修改原清单",
    )
    return FindingFeedback(
        finding_id=_finding_id("structure", finding.code, (finding.layer,)),
        finding_kind=finding.code,
        status="conflict",
        affected_intents=(finding.intent_name,),
        locations=(finding.layer,),
        evidence=(finding.evidence,),
        reason=finding.requirement,
        suggestion=suggestion,
        user_action_required="确认或调整建议；确认后可请求 Agent 生成受控修订草案",
    )


async def _semantic_feedback(
    finding: SemanticFinding,
    suggestion_port: SuggestionPort | None,
) -> FindingFeedback:
    suggestion: SuggestedAction | None = None
    user_action = "无需修改；保留复核证据"
    if finding.status == "needs_review":
        user_action = "请补充业务边界信息或确认该问题"
    elif finding.status == "conflict":
        if suggestion_port is not None:
            try:
                suggestion = await suggestion_port.suggest(finding)
            except Exception:
                suggestion = None
        if suggestion is None:
            suggestion = _default_semantic_suggestion(finding)
        user_action = "确认或调整建议；确认后可请求 Agent 生成受控修订草案"

    return FindingFeedback(
        finding_id=_finding_id(
            "semantic",
            finding.conflict_type,
            finding.intent_paths,
        ),
        finding_kind=finding.conflict_type,
        status=finding.status,
        affected_intents=finding.intent_names,
        locations=finding.intent_paths,
        evidence=finding.evidence,
        reason=finding.reason,
        suggestion=suggestion,
        user_action_required=user_action,
    )


def _default_semantic_suggestion(
    finding: SemanticFinding,
) -> SuggestedAction | None:
    if not finding.evidence or not all(finding.descriptions):
        return None
    actions = {
        "synonym_or_duplicate": "核对两个 Intent 是否应合并，或重写描述以明确差异",
        "description_boundary_overlap": "重写至少一个描述，明确各自包含和排除的业务范围",
        "layer_or_dimension_mismatch": "核对分类维度并调整描述或 Layer 位置",
    }
    return SuggestedAction(
        target=finding.intent_names,
        action=actions.get(
            finding.conflict_type,
            "根据证据澄清两个 Intent 的语义边界",
        ),
        rationale="；".join(finding.evidence),
        expected_effect="消除当前 Finding 指出的语义边界不确定性",
        confirmation_needed="请由业务人员确认合并、改写、移动或保留现状",
    )


def _finding_id(kind: str, finding_type: str, locations: tuple[str, ...]) -> str:
    value = "|".join((kind, finding_type, *sorted(locations)))
    return f"{kind}-{sha256(value.encode('utf-8')).hexdigest()[:16]}"
