"""Guarded, typed query stages shared by the reference and native workflows.

These functions preserve the existing router, policy and candidate rules. The
framework may schedule them, but it must not replace their trust decisions.
"""

from __future__ import annotations

import time
from collections.abc import Callable
from dataclasses import dataclass

from task_discovery_builder.routing_policy import CompiledPolicy, RoundRoutingContext
from task_discovery_builder.source import AccessContext
from task_discovery_builder.source.models import SourceCapability

from .answer_synthesis import (
    AnswerEvidenceMaterial,
    AnswerSynthesizer,
    AnswerSynthesisResult,
)
from .compiler import CompilationResult, ProblemCompiler
from .evidence_gap import (
    DeterministicEvidenceGapPlanner,
    EvidenceGapPlan,
    EvidenceGapPlanner,
    EvidenceGapPlanningResult,
    validate_evidence_gap_plan,
)
from .models import (
    ModelInvocationReceipt,
    Claim,
    QueryPlan,
    QueryRequest,
    RouteReceipt,
    SearchCandidate,
    SearchAttempt,
    SubQuestion,
)
from .ranking import deduplicate, filter_and_rank
from .retrieval import RetrievalEngine, _rank_latest_news
from .routing import DeterministicCapabilityRouter, query_terms


@dataclass(frozen=True)
class CompilationStageResult:
    compilation: CompilationResult
    plan: QueryPlan


@dataclass(frozen=True)
class RouteStageResult:
    receipt: RouteReceipt
    selected_sources: tuple[str, ...]


@dataclass(frozen=True)
class CandidateStageResult:
    retained: tuple[SearchCandidate, ...]
    new_evidence_ids: tuple[str, ...]


@dataclass(frozen=True)
class EvidenceGapStageResult:
    follow_up: EvidenceGapPlan | None
    model_receipts: tuple[ModelInvocationReceipt, ...]
    proposal_status: str
    elapsed_ms: int


@dataclass(frozen=True)
class RetrievalStageResult:
    attempts: tuple[SearchAttempt, ...]
    candidates: tuple[SearchCandidate, ...]
    unavailable_sources: tuple[str, ...]
    elapsed_ms: int


def compile_stage(
    *,
    compiler: ProblemCompiler,
    request: QueryRequest,
    run_id: str,
    capabilities: tuple[SourceCapability, ...],
) -> CompilationStageResult:
    """Compile within the authoritative source boundary and constrain the plan."""

    authorized = tuple(capability.source_kind for capability in capabilities)
    compilation = compiler.compile(
        request,
        run_id=run_id,
        authorized_sources=authorized,
    )
    available_set = set(authorized)
    plan = compilation.plan.model_copy(
        update={
            "subquestions": tuple(
                subquestion.model_copy(
                    update={
                        "allowed_sources": (
                            authorized
                            if subquestion.kind == "work-search"
                            and subquestion.search_strategy == "direct"
                            else tuple(
                                source_kind
                                for source_kind in subquestion.allowed_sources
                                if source_kind in available_set
                            )
                        )
                    }
                )
                for subquestion in compilation.plan.subquestions
            )
        }
    )
    return CompilationStageResult(compilation=compilation, plan=plan)


def route_stage(
    *,
    router: DeterministicCapabilityRouter,
    policy: CompiledPolicy | None,
    routing_context: RoundRoutingContext,
    subquestion: SubQuestion,
    capabilities: tuple[SourceCapability, ...],
    original_question: str,
    round_number: int,
    attempted_sources: frozenset[str],
    allow_revisit: bool,
    input_evidence_ids: tuple[str, ...],
    max_sources: int,
) -> RouteStageResult:
    """Evaluate every authorized source, then apply the explicit call budget."""

    policy_evaluation = (
        policy.evaluate(
            routing_context,
            tuple(capability.source_kind for capability in capabilities),
        )
        if policy is not None
        else None
    )
    receipt = router.route(
        subquestion,
        capabilities,
        round_number=round_number,
        original_question=original_question,
        previously_attempted=attempted_sources,
        allow_revisit=allow_revisit,
        policy_evaluation=policy_evaluation,
    )
    selected_items = receipt.selected[:max_sources]
    selected_connector_ids = {item.connector_id for item in selected_items}
    evaluated = tuple(
        evaluation.model_copy(
            update={
                "selected": evaluation.connector_id in selected_connector_ids,
                "reason": (
                    "达到查询条件，但受本轮提供方调用预算限制"
                    if evaluation.selected
                    and evaluation.connector_id not in selected_connector_ids
                    else evaluation.reason
                ),
            }
        )
        for evaluation in receipt.evaluated
    )
    receipt = receipt.model_copy(
        update={
            "input_evidence_ids": input_evidence_ids,
            "routing_context": routing_context,
            "selected": selected_items,
            "evaluated": evaluated,
            "summary": (
                f"对 {receipt.evaluated_count or len(capabilities)} 个有权来源"
                f"完成评分，{receipt.eligible_count} 个达到查询条件，"
                f"实际查询 {len(selected_items)} 个来源。"
            ),
        }
    )
    return RouteStageResult(
        receipt=receipt,
        selected_sources=tuple(item.source_kind for item in selected_items),
    )


def candidate_stage(
    *,
    accumulated: list[SearchCandidate],
    newly_retrieved: tuple[SearchCandidate, ...],
    subquestion: SubQuestion,
    search_strategy: str,
    latest_news: bool,
    include_subject_context: bool = False,
) -> CandidateStageResult:
    """Apply the same news ordering, deduplication and ranking at every round."""

    if latest_news:
        latest, _, _ = _rank_latest_news(
            accumulated, query_terms(subquestion), limit=20
        )
        retained = tuple(latest)
    elif search_strategy == "evidence-linked":
        unique, _, _ = deduplicate(accumulated)
        retained = tuple(
            sorted(unique, key=lambda item: (-item.score, item.doc_id))[:20]
        )
    else:
        unique, _, _ = deduplicate(accumulated)
        retained = tuple(filter_and_rank(unique, query_terms(subquestion), limit=20))
    # A keyword hit from another subject must not satisfy an explicit fact
    # objective. Preserve legacy free-text/entity-resolution flows separately.
    if subquestion.kind.startswith("fact-"):
        pairs = tuple(tuple(entity.removeprefix("subject-predicate:").split("|", 1))
                      for entity in subquestion.entities
                      if entity.startswith("subject-predicate:") and "|" in entity)
        subjects = {subject for subject, _ in pairs}
        fact_candidates = []
        for candidate in retained:
            for claim in candidate.attributes.get("claims", ()):
                if not isinstance(claim, dict):
                    continue
                subject = str(claim.get("subject", ""))
                predicate = str(claim.get("predicate", ""))
                if (subject, predicate) in pairs or (include_subject_context and subject in subjects):
                    fact_candidates.append(candidate)
                    break
        retained = tuple(fact_candidates)
    current_ids = {candidate.doc_id for candidate in newly_retrieved}
    return CandidateStageResult(
        retained=retained,
        new_evidence_ids=tuple(
            candidate.doc_id for candidate in retained if candidate.doc_id in current_ids
        ),
    )


def retrieval_stage(
    *,
    engine: RetrievalEngine,
    subquestion: SubQuestion,
    context: AccessContext,
    selected_sources: tuple[str, ...],
    round_number: int,
    deadline_ms: int,
    candidate_budget: int,
    is_cancelled: Callable[[], bool],
) -> RetrievalStageResult:
    """Call only sources selected within the trusted access context."""

    started = time.perf_counter()
    attempts, candidates, unavailable = engine.retrieve(
        subquestion,
        context,
        selected_sources=selected_sources,
        round_number=round_number,
        deadline_ms=deadline_ms,
        candidate_budget=candidate_budget,
        is_cancelled=is_cancelled,
    )
    return RetrievalStageResult(
        attempts=attempts,
        candidates=candidates,
        unavailable_sources=unavailable,
        elapsed_ms=max(0, int((time.perf_counter() - started) * 1000)),
    )


def synthesis_stage(
    *,
    synthesizer: AnswerSynthesizer,
    question: str,
    claims: tuple[Claim, ...],
    evidence: tuple[AnswerEvidenceMaterial, ...],
    run_id: str,
    locale: str,
    deadline_ms: int,
    cancel_requested: Callable[[], bool],
) -> AnswerSynthesisResult:
    """Synthesize from already-authorized and re-read evidence only."""

    return synthesizer.synthesize(
        question,
        claims,
        evidence,
        run_id=run_id,
        locale=locale,
        deadline_ms=deadline_ms,
        cancel_requested=cancel_requested,
    )


def evidence_gap_stage(
    *,
    planner: EvidenceGapPlanner,
    subquestion: SubQuestion,
    retained: tuple[SearchCandidate, ...],
    evidence_gap: str,
    available_sources: tuple[str, ...],
    attempted_sources: frozenset[str],
    next_round_number: int,
    run_id: str,
    locale: str,
    deadline_ms: int,
    cancel_requested: Callable[[], bool],
) -> EvidenceGapStageResult:
    """Plan from authorized evidence, then validate any model proposal."""

    started = time.perf_counter()
    arguments = {
        "evidence_gap": evidence_gap,
        "available_sources": available_sources,
        "attempted_sources": attempted_sources,
        "next_round_number": next_round_number,
        "run_id": run_id,
        "locale": locale,
        "deadline_ms": deadline_ms,
        "cancel_requested": cancel_requested,
    }
    try:
        proposed = planner.plan(subquestion, retained, **arguments)
    except Exception:
        if getattr(planner, "allow_deterministic_fallback", True):
            proposed = DeterministicEvidenceGapPlanner().plan(
                subquestion, retained, **arguments
            )
        else:
            proposed = None
    receipts: tuple[ModelInvocationReceipt, ...] = ()
    status = "not-applicable"
    if isinstance(proposed, EvidenceGapPlanningResult):
        receipts = proposed.model_receipts
        status = proposed.proposal_status
        proposed = proposed.plan
    follow_up = validate_evidence_gap_plan(
        proposed,
        evidence_gap=evidence_gap,
        base_subquestion=subquestion,
        available_sources=available_sources,
        attempted_sources=attempted_sources,
        allowed_evidence_ids=frozenset(candidate.doc_id for candidate in retained),
    )
    if follow_up is not None and status == "not-applicable":
        status = "deterministic-plan"
    return EvidenceGapStageResult(
        follow_up=follow_up,
        model_receipts=receipts,
        proposal_status=status,
        elapsed_ms=max(0, int((time.perf_counter() - started) * 1000)),
    )
