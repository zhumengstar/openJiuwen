"""Pure aggregation of persisted checks and explicit user decisions."""

from __future__ import annotations

from dataclasses import asdict, dataclass, replace
from hashlib import sha256
from typing import Any

from ..models import TaskState


@dataclass(frozen=True, slots=True)
class FormalResultRef:
    """Files produced after an acceptance result passes."""

    intent_list: str
    output_format: str
    sha256: str
    report: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True, slots=True)
class AcceptanceResult:
    """Current business conclusion, kept separate from execution state."""

    conclusion: str | None
    run_status: str
    input_version: int
    baseline: int
    active_findings: tuple[dict[str, Any], ...]
    resolved_findings: tuple[dict[str, Any], ...]
    reason: str
    formal_result: FormalResultRef | None = None

    def __post_init__(self) -> None:
        if self.conclusion not in {None, "not_accepted", "needs_review", "passed"}:
            raise ValueError("invalid acceptance conclusion")
        if self.run_status not in {"complete", "incomplete", "failed"}:
            raise ValueError("invalid acceptance run status")
        if self.conclusion == "passed" and self.run_status != "complete":
            raise ValueError("only a complete run can pass")
        if self.formal_result is not None and self.conclusion != "passed":
            raise ValueError("formal result requires a passed conclusion")

    def with_formal_result(self, result: FormalResultRef) -> AcceptanceResult:
        return replace(self, formal_result=result)

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def aggregate_acceptance(state: TaskState) -> AcceptanceResult:
    """Aggregate the latest current-version round without running checks again."""

    task = state.task
    current_rounds = []
    for item in state.review_rounds:
        if item.input_version == task.current_input_version and item.baseline == task.current_baseline:
            current_rounds.append(item)
    if not current_rounds:
        return AcceptanceResult(
            conclusion="needs_review",
            run_status="incomplete",
            input_version=task.current_input_version,
            baseline=task.current_baseline,
            active_findings=(),
            resolved_findings=(),
            reason="当前输入和验收基线尚未完成检查",
        )

    latest = max(current_rounds, key=lambda item: item.round_number)
    payload = latest.result
    structure = dict(payload.get("structure", {}))
    semantic = dict(payload.get("semantic", {}))
    decisions: dict[str, str] = {}
    for item in state.decisions:
        matches_current_round = all(
            (
                bool(item.finding_id),
                item.decision != "note",
                item.input_version == task.current_input_version,
                item.baseline == task.current_baseline,
            )
        )
        if matches_current_round:
            decisions[item.finding_id] = item.decision

    active: list[dict[str, Any]] = []
    resolved: list[dict[str, Any]] = []
    for item in structure.get("findings", ()):
        finding = dict(item)
        finding["finding_id"] = _finding_id(
            "structure",
            str(finding.get("code", "")),
            (str(finding.get("layer", "")),),
        )
        finding["status"] = "conflict"
        active.append(finding)

    semantic_payload = semantic.get("findings", ())
    for item in semantic_payload:
        finding = dict(item)
        paths = tuple(str(value) for value in finding.get("intent_paths", ()))
        finding_id = _finding_id(
            "semantic",
            str(finding.get("conflict_type", "")),
            paths,
        )
        finding["finding_id"] = finding_id
        decision = decisions.get(finding_id)
        original_status = str(finding.get("status", "needs_review"))
        if decision == "reject":
            finding["resolution"] = "rejected_by_user"
            resolved.append(finding)
        elif decision == "confirm":
            finding["status"] = "conflict"
            finding["resolution"] = "confirmed_by_user"
            active.append(finding)
        elif original_status == "not_conflict":
            finding["resolution"] = "reviewed_not_conflict"
            resolved.append(finding)
        else:
            active.append(finding)

    coverages = [dict(semantic.get(name, {})) for name in ("candidate_coverage", "review_coverage")]
    failed = any(
        coverage.get("status") == "failed" or coverage.get("dependency_status") == "unavailable"
        for coverage in coverages
    )
    incomplete = any(coverage.get("status") != "complete" for coverage in coverages) or (
        semantic.get("status") != "completed" and not semantic_payload
    )
    if failed:
        return AcceptanceResult(
            conclusion=None,
            run_status="failed",
            input_version=task.current_input_version,
            baseline=task.current_baseline,
            active_findings=tuple(active),
            resolved_findings=tuple(resolved),
            reason="语义检查依赖或执行失败",
        )

    statuses = {str(item.get("status")) for item in active}
    if "conflict" in statuses:
        conclusion = "not_accepted"
        reason = "当前版本仍存在明确问题"
    elif "needs_review" in statuses or incomplete:
        conclusion = "needs_review"
        reason = "当前版本仍有待确认问题或未完成检查"
    else:
        conclusion = "passed"
        reason = "当前版本的必要检查已完成且没有未决问题"
    return AcceptanceResult(
        conclusion=conclusion,
        run_status="complete" if not incomplete else "incomplete",
        input_version=task.current_input_version,
        baseline=task.current_baseline,
        active_findings=tuple(active),
        resolved_findings=tuple(resolved),
        reason=reason,
    )


def _finding_id(kind: str, finding_type: str, locations: tuple[str, ...]) -> str:
    """Use the same stable identity contract as user-facing finding feedback."""

    value = "|".join((kind, finding_type, *sorted(locations)))
    return f"{kind}-{sha256(value.encode('utf-8')).hexdigest()[:16]}"
