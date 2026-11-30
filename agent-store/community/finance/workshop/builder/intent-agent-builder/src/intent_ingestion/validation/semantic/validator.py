"""Safe orchestration of broad discovery and strict semantic review."""

from __future__ import annotations

from collections.abc import Sequence

from ...intelligence import CandidateDiscoveryPort, ConflictReviewPort
from ...models import IntentRecord
from .. import StructureCheckResult
from .models import (
    CoverageSummary,
    SemanticCandidate,
    SemanticCheckResult,
    SemanticFinding,
)


async def check_semantic_conflicts(
    intents: Sequence[IntentRecord],
    structure: StructureCheckResult,
    discovery: CandidateDiscoveryPort | None,
    reviewer: ConflictReviewPort | None,
    *,
    diagnostic_candidates: Sequence[SemanticCandidate] = (),
) -> SemanticCheckResult:
    """Run discovery and strict review without hiding incomplete work.

    ``diagnostic_candidates`` are externally observed pairs that must be reviewed
    in addition to model-discovered candidates. They do not replace broad
    discovery and do not carry a conflict verdict.
    """

    pair_scope = len(intents) * (len(intents) - 1) // 2
    if not structure.passed:
        return _failed_result(
            pair_scope,
            "structure",
            "semantic validation requires a structurally valid Intent tree",
        )
    if discovery is None:
        # 诊断证据只补充候选、从不替代全目录发现：发现器未配置时语义检查
        # 整体不可用，携带的诊断证据也不会被复核（评审 Minor：报错中显式
        # 说明该边界，避免持有证据的调用方误以为证据可独立生效）。
        return _failed_result(
            pair_scope,
            "candidate_discovery",
            "candidate discovery is not configured; diagnostic evidence "
            "supplements but never replaces discovery and is not reviewed "
            "on its own",
        )

    try:
        raw_candidates, candidate_coverage = await discovery.discover(
            intents,
            structure,
        )
        candidates = _merge_candidates(diagnostic_candidates, raw_candidates)
        _validate_candidates(candidates, intents)
        _validate_coverage(candidate_coverage, "candidate_discovery", pair_scope)
    except Exception as exc:
        return _failed_result(
            pair_scope,
            "candidate_discovery",
            _exception_summary("candidate discovery", exc),
        )

    if reviewer is None:
        review_coverage = CoverageSummary(
            stage="conflict_review",
            scope_size=len(candidates),
            evaluated_size=0,
            unexecuted=tuple(_candidate_key(item) for item in candidates),
            dependency_status="unavailable",
            status="failed",
            error="conflict reviewer is not configured",
        )
        findings = tuple(_needs_review(candidate, intents, review_coverage.error) for candidate in candidates)
        return SemanticCheckResult(
            status="needs_review",
            candidate_coverage=candidate_coverage,
            review_coverage=review_coverage,
            candidates=candidates,
            findings=findings,
        )

    try:
        raw_findings, review_coverage = await reviewer.review(
            candidates,
            intents,
            structure,
        )
        findings = tuple(raw_findings)
        _validate_coverage(review_coverage, "conflict_review", len(candidates))
        findings = _complete_findings(candidates, findings, intents)
    except Exception as exc:
        error = _exception_summary("conflict review", exc)
        review_coverage = CoverageSummary(
            stage="conflict_review",
            scope_size=len(candidates),
            evaluated_size=0,
            unexecuted=tuple(_candidate_key(item) for item in candidates),
            dependency_status="unavailable",
            status="failed",
            error=error,
        )
        findings = tuple(_needs_review(candidate, intents, error) for candidate in candidates)

    complete = (
        candidate_coverage.status == "complete"
        and review_coverage.status == "complete"
        and all(item.status != "needs_review" for item in findings)
    )
    return SemanticCheckResult(
        status="completed" if complete else "needs_review",
        candidate_coverage=candidate_coverage,
        review_coverage=review_coverage,
        candidates=candidates,
        findings=tuple(sorted(findings, key=lambda item: item.intent_paths)),
    )


def _merge_candidates(
    diagnostic: Sequence[SemanticCandidate],
    discovered: Sequence[SemanticCandidate],
) -> tuple[SemanticCandidate, ...]:
    """Put explicit diagnostics first and de-duplicate by unordered path pair."""

    merged: list[SemanticCandidate] = []
    seen: set[tuple[str, str]] = set()
    for candidate in (*diagnostic, *discovered):
        key = _ordered(candidate.intent_paths)
        if key not in seen:
            seen.add(key)
            merged.append(candidate)
    return tuple(merged)


def _failed_result(scope_size: int, stage: str, error: str) -> SemanticCheckResult:
    candidate = CoverageSummary(
        stage="candidate_discovery",
        scope_size=scope_size,
        evaluated_size=0,
        unexecuted=(f"all {scope_size} pairs",) if scope_size else (),
        dependency_status="unavailable" if stage != "structure" else "available",
        status="failed",
        error=error,
    )
    review = CoverageSummary(
        stage="conflict_review",
        scope_size=0,
        evaluated_size=0,
        dependency_status="unavailable",
        status="failed",
        error="candidate discovery did not complete",
    )
    return SemanticCheckResult("needs_review", candidate, review, (), ())


def _validate_candidates(
    candidates: tuple[SemanticCandidate, ...],
    intents: Sequence[IntentRecord],
) -> None:
    known = {intent.layer for intent in intents}
    seen: set[tuple[str, str]] = set()
    for candidate in candidates:
        if not set(candidate.intent_paths).issubset(known):
            raise ValueError("candidate references an unknown Intent path")
        key = _ordered(candidate.intent_paths)
        if key in seen:
            raise ValueError("candidate discovery returned a duplicate pair")
        seen.add(key)


def _validate_coverage(
    coverage: CoverageSummary,
    expected_stage: str,
    scope_size: int,
) -> None:
    if coverage.stage != expected_stage or coverage.scope_size != scope_size:
        raise ValueError("intelligence coverage does not match the requested scope")


def _complete_findings(
    candidates: tuple[SemanticCandidate, ...],
    findings: tuple[SemanticFinding, ...],
    intents: Sequence[IntentRecord],
) -> tuple[SemanticFinding, ...]:
    indexed = {intent.layer: intent for intent in intents}
    candidate_keys = {_ordered(item.intent_paths) for item in candidates}
    seen: set[tuple[str, str]] = set()
    for finding in findings:
        key = _ordered(finding.intent_paths)
        if key not in candidate_keys:
            raise ValueError("review returned a finding outside the candidate set")
        if key in seen:
            raise ValueError("review returned duplicate findings for one candidate")
        seen.add(key)
        try:
            original = tuple(indexed[path] for path in finding.intent_paths)
        except KeyError as exc:
            raise ValueError("review referenced an unknown Intent path") from exc
        if finding.intent_names != tuple(item.intent_name for item in original):
            raise ValueError("review changed the original Intent names")
        if finding.descriptions != tuple(item.intent_description for item in original):
            raise ValueError("review changed the original Intent descriptions")
    completed: list[SemanticFinding] = list(findings)
    for candidate in candidates:
        if _ordered(candidate.intent_paths) not in {_ordered(item.intent_paths) for item in completed}:
            completed.append(_needs_review(candidate, intents, "candidate was not reviewed"))
    return tuple(completed)


def _needs_review(
    candidate: SemanticCandidate,
    intents: Sequence[IntentRecord],
    reason: str | None,
) -> SemanticFinding:
    indexed = {intent.layer: intent for intent in intents}
    left, right = (indexed[path] for path in candidate.intent_paths)
    return SemanticFinding(
        intent_paths=candidate.intent_paths,
        conflict_type=candidate.conflict_type,
        status="needs_review",
        intent_names=(left.intent_name, right.intent_name),
        descriptions=(left.intent_description, right.intent_description),
        evidence=candidate.evidence,
        reason=reason or "evidence requires human review",
    )


def _candidate_key(candidate: SemanticCandidate) -> str:
    return " <> ".join(candidate.intent_paths)


def _ordered(paths: tuple[str, str]) -> tuple[str, str]:
    return tuple(sorted(paths))  # type: ignore[return-value]


def _exception_summary(stage: str, exc: Exception) -> str:
    """Expose the failure class without echoing service messages or credentials."""

    return f"{stage} failed ({type(exc).__name__}); check configuration and retry"
