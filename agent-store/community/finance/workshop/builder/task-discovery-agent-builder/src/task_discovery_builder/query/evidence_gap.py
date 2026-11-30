"""Evidence-driven follow-up planning for bounded Deep Search rounds."""

from __future__ import annotations

import hashlib
from collections.abc import Callable
from dataclasses import dataclass
from typing import Protocol

from .model_provider import ModelInferenceProvider, ModelInferenceRequest
from .models import (
    ModelInvocationReceipt,
    ModelInvocationStatus,
    SearchCandidate,
    SubQuestion,
)


MAX_QUERY_GROUPS = 6
MAX_QUERY_LENGTH = 96
MAX_CLUES = 8


@dataclass(frozen=True)
class EvidenceGapPlan:
    """Validated public plan for the next retrieval round."""

    subquestion: SubQuestion
    clues: tuple[str, ...]
    evidence_ids: tuple[str, ...]
    target_sources: tuple[str, ...]
    query_groups: tuple[str, ...]
    summary: str
    engine: str


@dataclass(frozen=True)
class EvidenceGapPlanningResult:
    """One planner decision plus safe model receipts for durable observability."""

    plan: EvidenceGapPlan | None
    model_receipts: tuple[ModelInvocationReceipt, ...] = ()
    degraded: bool = False
    proposal_status: str = "not-applicable"


class EvidenceGapPlanner(Protocol):
    """Plan a next round from authorized evidence and an explicit gap."""

    def plan(
        self,
        subquestion: SubQuestion,
        candidates: tuple[SearchCandidate, ...],
        *,
        evidence_gap: str,
        available_sources: tuple[str, ...],
        attempted_sources: frozenset[str],
        next_round_number: int,
        run_id: str = "",
        locale: str = "zh-CN",
        deadline_ms: int = 8000,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> EvidenceGapPlan | EvidenceGapPlanningResult | None:
        ...


def _unique(values: list[str], *, limit: int) -> tuple[str, ...]:
    return tuple(dict.fromkeys(value for value in values if value))[:limit]


def _safe_query(value: object) -> str | None:
    query = str(value).strip()
    if not query or len(query) > MAX_QUERY_LENGTH:
        return None
    if any(character in query for character in ("\n", "\r", "\x00")):
        return None
    return query


def validate_evidence_gap_plan(
    plan: EvidenceGapPlan | None,
    *,
    evidence_gap: str,
    base_subquestion: SubQuestion,
    available_sources: tuple[str, ...],
    attempted_sources: frozenset[str],
    allowed_evidence_ids: frozenset[str],
) -> EvidenceGapPlan | None:
    """Fail closed on output from any deterministic or model planner."""

    if plan is None:
        return None
    raw_targets = tuple(str(item).strip() for item in plan.target_sources)
    raw_queries = tuple(str(item).strip() for item in plan.query_groups)
    raw_clues = tuple(str(item).strip() for item in plan.clues)
    raw_evidence = tuple(str(item).strip() for item in plan.evidence_ids)
    available = set(available_sources)
    if not raw_targets or len(raw_targets) > len(available_sources):
        return None
    if any(not source or source not in available for source in raw_targets):
        return None
    if not 1 <= len(raw_queries) <= MAX_QUERY_GROUPS:
        return None
    if any(_safe_query(query) != query for query in raw_queries):
        return None
    current_queries = tuple(
        dict.fromkeys((*base_subquestion.query_groups, *base_subquestion.keywords))
    )
    if set(raw_queries) <= set(current_queries):
        return None
    if len(raw_clues) > MAX_CLUES or any(
        _safe_query(clue) != clue for clue in raw_clues
    ):
        return None
    if not raw_evidence or len(raw_evidence) > MAX_CLUES:
        return None
    if any(
        not evidence_id
        or len(evidence_id) > 128
        or evidence_id not in allowed_evidence_ids
        for evidence_id in raw_evidence
    ):
        return None
    summary = str(plan.summary).strip()
    if (
        not summary
        or len(summary) > 400
        or any(character in summary for character in ("\r", "\n", "\x00"))
    ):
        return None
    engine = str(plan.engine).strip()
    if (
        not engine
        or len(engine) > 96
        or any(character in engine for character in ("\r", "\n", "\x00"))
    ):
        return None

    targets = _unique(list(raw_targets), limit=len(available_sources))
    queries = _unique(list(raw_queries), limit=MAX_QUERY_GROUPS)
    clues = _unique(list(raw_clues), limit=MAX_CLUES)
    evidence_ids = _unique(list(raw_evidence), limit=MAX_CLUES)
    return EvidenceGapPlan(
        subquestion=base_subquestion.model_copy(
            update={
                "objective": f"根据已授权证据补齐：{evidence_gap}",
                "keywords": queries,
                "query_groups": queries,
                "allowed_sources": targets,
            }
        ),
        clues=clues,
        evidence_ids=evidence_ids,
        target_sources=targets,
        query_groups=queries,
        summary=summary,
        engine=engine,
    )


class DeterministicEvidenceGapPlanner:
    """Conservative planner over actual structured claims and unresolved goals."""

    engine = "deterministic-evidence-gap-planner-v1"

    def plan(
        self,
        subquestion: SubQuestion,
        candidates: tuple[SearchCandidate, ...],
        *,
        evidence_gap: str,
        available_sources: tuple[str, ...],
        attempted_sources: frozenset[str],
        next_round_number: int,
        **_runtime: object,
    ) -> EvidenceGapPlan | None:
        if subquestion.search_strategy != "evidence-linked":
            return None

        available = set(available_sources)
        clues: list[str] = []
        clue_targets: list[tuple[str, tuple[str, ...]]] = []
        queries: list[str] = []
        query_targets: list[tuple[str, tuple[str, ...]]] = []
        targets: list[str] = []
        evidence_ids: list[str] = []
        evidence_targets: list[tuple[str, tuple[str, ...]]] = []
        precision_queries: list[str] = []
        precision_clues: list[str] = []
        precision_evidence_ids: list[str] = []
        present_predicates: set[str] = set()
        referenced_targets = {
            "policy_reference": ("document",),
            "effective_date_reference": ("news", "document"),
            "policy_version_reference": ("document",),
            "work_item_reference": ("todo",),
            "person_reference": ("people", "news", "document"),
        }
        gap_targets = {
            "identity": ("people", "news", "document"),
            "tenure": ("document", "news"),
            "policy_identity": ("document", "news"),
            "policy_name": ("document",),
            "sharing_requirement": ("document",),
            "effective_date": ("document",),
            "work_status": ("todo",),
            "remediation_status": ("todo",),
            "public_activity": ("news", "calendar"),
        }

        for candidate in candidates:
            candidate_used = False
            candidate_targets: list[str] = []
            raw_claims = candidate.attributes.get("claims", ())
            if not isinstance(raw_claims, (list, tuple)):
                continue
            for claim in raw_claims:
                if not isinstance(claim, dict):
                    continue
                predicate = _safe_query(claim.get("predicate", ""))
                value = _safe_query(claim.get("value", ""))
                if predicate:
                    present_predicates.add(predicate)
                if not predicate or not value:
                    continue
                possible_targets = referenced_targets.get(predicate, ())
                available_targets = [
                    source for source in possible_targets if source in available
                ]
                # A source visited with the project query may still be needed
                # for a newly discovered identifier. Source history is not
                # query history; the validator and service guard repetition.
                accepted_targets = available_targets
                if not accepted_targets:
                    continue
                label = {
                    "policy_reference": "制度文号",
                    "work_item_reference": "个人待办",
                    "effective_date_reference": "生效依据",
                    "policy_version_reference": "有效版本定位",
                    "person_reference": "人员线索",
                }.get(predicate, predicate)
                clue = _safe_query(f"{label}：{value}")
                if clue:
                    clues.append(clue)
                    clue_targets.append((clue, tuple(accepted_targets)))
                queries.append(value)
                query_targets.append((value, tuple(accepted_targets)))
                targets.extend(accepted_targets)
                candidate_targets.extend(accepted_targets)
                candidate_used = True
                if predicate == "policy_version_reference":
                    precision_queries.append(value)
                    precision_clues.append(clue)
                    precision_evidence_ids.append(candidate.doc_id)
            if candidate_used:
                evidence_ids.append(candidate.doc_id)
                evidence_targets.append(
                    (candidate.doc_id, tuple(dict.fromkeys(candidate_targets)))
                )

        missing_predicates = tuple(
            predicate
            for predicate in subquestion.required_predicates
            if predicate not in present_predicates
        )
        if "effective_date" in missing_predicates and precision_queries:
            targets = ["document"]
            queries = precision_queries
            clues = precision_clues
            evidence_ids = precision_evidence_ids
            clue_targets = [(item, ("document",)) for item in precision_clues]
            query_targets = [(item, ("document",)) for item in precision_queries]
            evidence_targets = [
                (item, ("document",)) for item in precision_evidence_ids
            ]
        for predicate in missing_predicates:
            if not precision_queries:
                targets.extend(gap_targets.get(predicate, ()))

        if not queries and clues:
            queries.extend(clue.partition("：")[2] or clue for clue in clues)

        available_targets = [source for source in targets if source in available]
        selected_targets = _unique(
            available_targets,
            limit=len(available_sources),
        )
        selected_target_set = set(selected_targets)
        bound_queries = [
            query
            for query, target_kinds in query_targets
            if selected_target_set.intersection(target_kinds)
        ]
        selected_queries = _unique(
            bound_queries or queries,
            limit=MAX_QUERY_GROUPS,
        )
        bound_clues = [
            clue
            for clue, target_kinds in clue_targets
            if selected_target_set.intersection(target_kinds)
        ]
        bound_evidence = [
            evidence_id
            for evidence_id, target_kinds in evidence_targets
            if selected_target_set.intersection(target_kinds)
        ]
        selected_clues = _unique(bound_clues or clues, limit=MAX_CLUES)
        selected_evidence = _unique(
            bound_evidence or evidence_ids,
            limit=MAX_CLUES,
        )
        if not selected_targets or not selected_queries:
            return None

        summary = (
            f"从 {len(selected_evidence)} 条已授权证据的结构化事实中提取 "
            f"{len(selected_clues)} 个可回指线索；针对“{evidence_gap}”生成 "
            f"{len(selected_queries)} 组查询，并转向"
            + "、".join(selected_targets)
            + "继续核验。"
        )
        objective = f"第 {next_round_number} 轮根据证据线索补齐：{evidence_gap}"
        return EvidenceGapPlan(
            subquestion=subquestion.model_copy(
                update={
                    "objective": objective,
                    "keywords": selected_queries,
                    "query_groups": selected_queries,
                    "allowed_sources": selected_targets,
                }
            ),
            clues=selected_clues,
            evidence_ids=selected_evidence,
            target_sources=selected_targets,
            query_groups=selected_queries,
            summary=summary,
            engine=self.engine,
        )


class ModelEvidenceGapPlanner:
    """Model-first evidence-gap planner constrained by the service-side validator."""

    engine = "model-evidence-gap-planner-v1"

    def __init__(
        self,
        model_provider: ModelInferenceProvider,
        *,
        model_name: str,
        connection_level: str,
        allow_deterministic_fallback: bool = False,
    ) -> None:
        self.model_provider = model_provider
        self.model_name = model_name
        self.connection_level = connection_level
        self.allow_deterministic_fallback = allow_deterministic_fallback
        self.fallback = DeterministicEvidenceGapPlanner()

    @staticmethod
    def _string_tuple(value: object) -> tuple[str, ...]:
        if not isinstance(value, (list, tuple)):
            return ()
        return tuple(str(item).strip() for item in value if str(item).strip())

    @staticmethod
    def _authorized_evidence(
        candidates: tuple[SearchCandidate, ...],
    ) -> tuple[dict[str, object], ...]:
        projected: list[dict[str, object]] = []
        for candidate in candidates:
            claims: list[dict[str, str]] = []
            raw_claims = candidate.attributes.get("claims", ())
            if isinstance(raw_claims, (list, tuple)):
                for raw_claim in raw_claims:
                    if not isinstance(raw_claim, dict):
                        continue
                    claim = {}
                    for key in ("subject", "predicate", "value", "valid_from", "valid_to"):
                        value = raw_claim.get(key)
                        if value is not None:
                            claim[key] = str(value)
                    if claim:
                        claims.append(claim)
            projected.append(
                {
                    "evidence_id": candidate.doc_id,
                    "source_kind": candidate.source_kind,
                    "entities": tuple(candidate.entities[:MAX_CLUES]),
                    "claims": tuple(claims[:MAX_CLUES]),
                }
            )
        return tuple(projected)

    def plan(
        self,
        subquestion: SubQuestion,
        candidates: tuple[SearchCandidate, ...],
        *,
        evidence_gap: str,
        available_sources: tuple[str, ...],
        attempted_sources: frozenset[str],
        next_round_number: int,
        run_id: str = "",
        locale: str = "zh-CN",
        deadline_ms: int = 8000,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> EvidenceGapPlanningResult:
        if subquestion.search_strategy != "evidence-linked":
            return EvidenceGapPlanningResult(plan=None)
        if deadline_ms < 500:
            return EvidenceGapPlanningResult(
                plan=None,
                degraded=True,
                proposal_status="model-budget-insufficient",
            )
        evidence_ids = tuple(candidate.doc_id for candidate in candidates)
        invocation_material = "|".join(
            (
                run_id,
                subquestion.subquestion_id,
                str(next_round_number),
                evidence_gap,
                *evidence_ids,
            )
        )
        invocation = ModelInferenceRequest(
            invocation_id=(
                "model-gap-"
                + hashlib.sha256(invocation_material.encode("utf-8")).hexdigest()[:20]
            ),
            run_id=run_id or subquestion.subquestion_id,
            node_id=f"{subquestion.subquestion_id}:gap-{next_round_number}",
            task_kind="evidence-gap-judge",
            prompt_version="evidence-gap-judge-v1",
            schema_version="evidence-gap-plan-v1",
            model=self.model_name,
            locale=locale,
            deadline_ms=min(deadline_ms, 120000),
            connection_level=self.connection_level,
            authorized_payload={
                "objective": subquestion.objective,
                "completion_criteria": subquestion.completion_criteria,
                "required_predicates": subquestion.required_predicates,
                "evidence_gap": evidence_gap,
                "authorized_sources": available_sources,
                "attempted_sources": tuple(sorted(attempted_sources)),
                "next_round_number": next_round_number,
                "evidence": self._authorized_evidence(candidates),
            },
        )
        result = self.model_provider.invoke(
            invocation,
            cancel_requested=cancel_requested,
        )
        proposed: EvidenceGapPlan | None = None
        if result.status == ModelInvocationStatus.COMPLETE and result.output:
            payload = result.output.get("decision", result.output)
            if (
                isinstance(payload, dict)
                and payload.get("action", "continue") == "continue"
            ):
                proposed = EvidenceGapPlan(
                    subquestion=subquestion,
                    clues=self._string_tuple(payload.get("clues")),
                    evidence_ids=self._string_tuple(
                        payload.get("input_evidence_ids", payload.get("evidence_ids"))
                    ),
                    target_sources=self._string_tuple(payload.get("target_sources")),
                    query_groups=self._string_tuple(payload.get("query_groups")),
                    summary=str(payload.get("summary", "")).strip(),
                    engine=(
                        f"{getattr(self.model_provider, 'provider_name', 'model')}:"
                        f"{self.model_name}:evidence-gap-judge-v1"
                    ),
                )
        model_proposed = proposed is not None
        grounded = (
            self.fallback.plan(
                subquestion,
                candidates,
                evidence_gap=evidence_gap,
                available_sources=available_sources,
                attempted_sources=attempted_sources,
                next_round_number=next_round_number,
            )
            if self.allow_deterministic_fallback
            else None
        )
        validated_model = validate_evidence_gap_plan(
            proposed,
            evidence_gap=evidence_gap,
            base_subquestion=subquestion,
            available_sources=available_sources,
            attempted_sources=attempted_sources,
            allowed_evidence_ids=frozenset(evidence_ids),
        )
        if (
            validated_model is not None
            and grounded is not None
            and not set(validated_model.target_sources).issubset(grounded.target_sources)
        ):
            validated_model = None
        selected = validated_model or grounded
        if validated_model is not None:
            proposal_status = "model-adopted"
        elif model_proposed and grounded is not None:
            proposal_status = "model-rejected-grounding-fallback"
        elif model_proposed:
            proposal_status = "model-invalid"
        elif grounded is not None:
            proposal_status = "model-unavailable-fallback"
        else:
            proposal_status = "no-valid-follow-up"
        return EvidenceGapPlanningResult(
            plan=selected,
            model_receipts=(result.receipt,),
            degraded=validated_model is None,
            proposal_status=proposal_status,
        )
