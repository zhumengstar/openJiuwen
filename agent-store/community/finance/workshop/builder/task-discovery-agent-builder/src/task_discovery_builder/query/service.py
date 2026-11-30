"""Orchestration of trustworthy, evidence-first compound queries."""

from __future__ import annotations

import asyncio
import json
import threading
import time
import hashlib
import re
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Protocol

from task_discovery_builder.routing_policy import (
    CompiledPolicy,
    NormalizedEntity,
    RoundRoutingContext,
    question_sha256,
)
from task_discovery_builder.source import AccessContext
from task_discovery_builder.source.models import (
    EvidenceLocator,
    NEWS_FILTER_KEYS,
    QueryConnectionLevel,
    SourceCapability,
    SourceDatasetMetadata,
    SourceQueryCandidate,
    stable_id,
)
from task_discovery_builder.source.reference_query_adapters import (
    ReferenceSourceQueryAdapter,
    ReferenceSourceRecord,
)

from .answer_synthesis import (
    AnswerEvidenceMaterial,
    AnswerSynthesisResult,
    AnswerSynthesizer,
    DeterministicAnswerSynthesizer,
)
from .conflict import DEFAULT_POLICY, resolve_conflicts
from .clarification import contextual_subject_query, is_contextual_subject_query, missing_fact_question
from .compiler import CompilationResult, ProblemCompiler
from .decomposition import decompose, requires_minimal_input
from .evidence_gap import (
    DeterministicEvidenceGapPlanner,
    EvidenceGapPlan,
    EvidenceGapPlanner,
)
from .models import (
    AnswerEnvelope,
    BudgetReceipt,
    CapabilityAssessment,
    CapabilityType,
    Claim,
    ConflictDecision,
    ControlledActionProposal,
    CrossCheck,
    EvidenceGapAction,
    EvidenceGapDecision,
    EvidenceLink,
    ExecutionNode,
    ExecutionNodeStatus,
    ModelInvocationReceipt,
    QueryProgressEvent,
    QueryPlan,
    QueryRequest,
    QueryRound,
    QueryStatus,
    RouteReceipt,
    RoundCandidatePreview,
    SearchAttempt,
    SearchCandidate,
    StageTiming,
    SubQuestion,
    utc_now,
)
from .news_time import resolve_news_time
from .planning import execution_order
from .personal_memory import (
    MemoryUnavailable,
    PersonalTermRecord,
    normalize_scope,
    normalize_term,
)
from .providers import ProviderRegistry, SourcePortProvider
from .ranking import deduplicate
from .resolution import PersonalTermResolver, resolve_person, select_person_mention
from .retrieval import (
    RetrievalEngine,
    _latest_news_requested,
    query_groups,
)
from .routing import (
    BusinessSourceRules,
    CapabilityRanker,
    DeterministicCapabilityRouter,
    RoutingPolicy,
    query_terms,
)
from .storage import QueryRunStore, access_fingerprint
from .workflow_stages import (
    CandidateStageResult,
    CompilationStageResult,
    RetrievalStageResult,
    RouteStageResult,
    candidate_stage,
    compile_stage,
    evidence_gap_stage,
    retrieval_stage,
    route_stage,
    synthesis_stage,
)


ROUTING_UNAVAILABLE_GAP = "选源模型不可用或输出无效，本轮未能确定可查询来源；请稍后重试。"


def _public_content_digest(value: str) -> str | None:
    value = value.strip()
    return value if re.fullmatch(r"[0-9a-f]{64}", value) else None


def _evidence_snippet(candidate: SearchCandidate) -> str:
    """Keep news publication metadata with the cited excerpt, not only in routing."""

    if candidate.source_kind != "news":
        return candidate.summary
    published_at = candidate.attributes.get("published_at")
    if not isinstance(published_at, str) or not published_at.strip():
        return candidate.summary
    try:
        parsed = datetime.fromisoformat(published_at.strip().replace("Z", "+00:00"))
    except ValueError:
        return candidate.summary
    if parsed.utcoffset() is None:
        return candidate.summary
    return f"发布时间：{published_at.strip()}。{candidate.summary}"


def _public_preview_identity(
    candidate: SearchCandidate,
) -> tuple[str | None, str | None]:
    """Expose stable candidate identity only for non-reference source bindings.

    The reference WebUI fixture is a compatibility surface whose historical
    candidate-preview payload intentionally omits these optional fields. Real
    source adapters still project both values so startup evaluation can bind a
    retained candidate to the exact source snapshot.
    """

    if candidate.provider.endswith("-reference"):
        return None, None
    digest = _public_content_digest(candidate.content_digest)
    return (candidate.source_version or None, digest) if digest else (None, None)


def _run_id(request: QueryRequest) -> str:
    return "run-" + access_fingerprint(request)[:16]


REFERENCE_INGRESS_DEADLINE_MS = 30_000
DEADLINE_GAP = "查询达到 30 秒上限，未再启动后续来源或轮次。"


def ingress_elapsed_ms(request: QueryRequest) -> int:
    """Measure the trusted WebUI ingress timestamp across process boundaries."""

    if request.ingress_started_at is None:
        return 0
    try:
        created_at = datetime.fromisoformat(request.ingress_started_at)
        if created_at.tzinfo is None:
            return REFERENCE_INGRESS_DEADLINE_MS
        return max(
            0,
            int((datetime.now(timezone.utc) - created_at).total_seconds() * 1000),
        )
    except ValueError:
        return REFERENCE_INGRESS_DEADLINE_MS


def ingress_remaining_ms(request: QueryRequest) -> int:
    return max(0, REFERENCE_INGRESS_DEADLINE_MS - ingress_elapsed_ms(request))


def _event(
    query_id: str, sequence: int, stage: str, summary: str, **kwargs
) -> QueryProgressEvent:
    return QueryProgressEvent(
        query_id=query_id,
        sequence=sequence,
        event_id=f"{query_id}:{sequence}",
        stage=stage,
        status=kwargs.pop("status", "complete"),
        summary=summary,
        **kwargs,
    )


class RoutingPolicyResolver(Protocol):
    """Resolve the active or already-pinned immutable business routing policy."""

    def resolve(
        self,
        context: AccessContext,
        *,
        policy_digest: str | None = None,
    ) -> CompiledPolicy | None:
        ...


class QueryService:
    def __init__(
        self,
        store: QueryRunStore,
        registry: ProviderRegistry,
        *,
        directory: dict[str, dict[str, str]] | None = None,
        router: DeterministicCapabilityRouter | None = None,
        gap_planner: EvidenceGapPlanner | None = None,
        compiler: ProblemCompiler | None = None,
        answer_synthesizer: AnswerSynthesizer | None = None,
        routing_policy_resolver: RoutingPolicyResolver | None = None,
        personal_memory: PersonalTermResolver | None = None,
        use_native_rounds: bool = False,
    ) -> None:
        self.store = store
        self.registry = registry
        self.retrieval = RetrievalEngine(registry)
        self.router = router or DeterministicCapabilityRouter()
        self.gap_planner = gap_planner or DeterministicEvidenceGapPlanner()
        self.compiler = compiler or ProblemCompiler()
        self.answer_synthesizer = answer_synthesizer or DeterministicAnswerSynthesizer()
        self.routing_policy_resolver = routing_policy_resolver
        self.personal_memory = personal_memory
        self.use_native_rounds = use_native_rounds
        self.directory = directory or {}
        self.missing_information_policy = None
        self._locks = tuple(threading.Lock() for _ in range(64))

    def _lock_for(self, request: QueryRequest) -> threading.Lock:
        fingerprint = access_fingerprint(request)
        return self._locks[int(fingerprint[:8], 16) % len(self._locks)]

    @staticmethod
    def _runtime_context(request: QueryRequest) -> AccessContext:
        return AccessContext(
            tenant_id=request.tenant_id,
            principal_id=request.principal_id,
            purpose=request.purpose,
            scopes=request.scopes,
            policy_version=request.policy_version,
            request_id=request.query_id,
        )

    def _capabilities_for_request(
        self,
        request: QueryRequest,
        context: AccessContext,
    ) -> tuple[SourceCapability, ...]:
        capabilities = self.registry.capabilities(context)
        if request.included_source_kinds is None:
            return capabilities
        included = set(request.included_source_kinds)
        return tuple(
            capability
            for capability in capabilities
            if capability.source_kind in included
        )

    def _resolve_business_routing_policy(
        self,
        context: AccessContext,
        *,
        policy_digest: str | None = None,
    ) -> CompiledPolicy | None:
        if policy_digest == "none":
            return None
        if self.routing_policy_resolver is None:
            if policy_digest is not None:
                raise RuntimeError("pinned routing policy resolver is unavailable")
            return None
        compiled = self.routing_policy_resolver.resolve(
            context,
            policy_digest=policy_digest,
        )
        if policy_digest is not None and (
            compiled is None or compiled.digest != policy_digest
        ):
            raise RuntimeError("pinned routing policy cannot be resolved")
        return compiled

    @staticmethod
    def _public_reference(prefix: str, value: str) -> str:
        digest = hashlib.sha256(value.encode("utf-8")).hexdigest()[:24]
        return f"{prefix}:{digest}"

    @classmethod
    def _round_routing_context(
        cls,
        *,
        request: QueryRequest,
        subquestion: SubQuestion,
        round_number: int,
        attempted_sources: set[str],
        allow_revisit: bool,
        remaining_budget: int,
        evidence_ids: tuple[str, ...],
        evidence_gap: str | None,
    ) -> RoundRoutingContext:
        return RoundRoutingContext(
            original_question_ref=cls._public_reference("question", request.question),
            question_sha256=question_sha256(request.question),
            current_objective=subquestion.objective[:500],
            normalized_terms=tuple(
                dict.fromkeys(term[:80] for term in query_terms(subquestion) if term)
            ),
            entities=tuple(
                NormalizedEntity(entity_type="entity", value=value[:160])
                for value in subquestion.entities
                if value
            ),
            time_constraints=tuple(item[:160] for item in subquestion.time_constraints),
            verified_clue_refs=tuple(
                cls._public_reference("clue", evidence_id)
                for evidence_id in evidence_ids
            ),
            remaining_gap_codes=(
                (cls._public_reference("gap", evidence_gap),) if evidence_gap else ()
            ),
            attempted_source_ids=tuple(sorted(attempted_sources)),
            revisit_allowed=allow_revisit,
            remaining_budget=max(0, min(64, remaining_budget)),
            round_number=round_number,
        )

    def _resolve_cached_evidence(
        self,
        cached: EvidenceLink,
        context: AccessContext,
    ) -> EvidenceLink | None:
        provider = (
            self.registry.for_connector(cached.connector_id)
            if cached.connector_id
            else self.registry.for_source(cached.source_kind)
        )
        if provider is None:
            return None
        resolver = getattr(provider, "resolve_evidence", None)
        if not callable(resolver):
            return None
        current = resolver(cached.evidence_id, context)
        if current is None or current.doc_id != cached.evidence_id:
            return None
        return EvidenceLink(
            evidence_id=current.doc_id,
            source_kind=current.source_kind,
            connector_id=current.provider,
            title=current.title,
            locator=current.locator,
            snippet=_evidence_snippet(current),
            observed_at=current.observed_at,
            source_version=current.source_version or None,
            content_digest=_public_content_digest(current.content_digest),
        )

    def get_answer(
        self,
        run_id: str,
        context: AccessContext,
    ) -> AnswerEnvelope | None:
        """Return a QueryRun projected through current source authorization."""

        answer = self.store.get(run_id, context)
        if answer is not None and answer.personal_interpretation is not None:
            original_interpretation = answer.personal_interpretation
            answer = self._project_personal_interpretation(answer, context)
            if (
                original_interpretation.status in {"remembered", "current-only"}
                and answer.personal_interpretation.status == "degraded"
            ):
                return answer.model_copy(
                    update={
                        "status": QueryStatus.DEGRADED,
                        "summary": "个人称呼当前无法核验；历史结论已隐藏，请重新查询。",
                        "summary_evidence_ids": (),
                        "attempts": (),
                        "rounds": (),
                        "entity_decisions": (),
                        "claims": (),
                        "conflicts": (),
                        "cross_checks": (),
                        "conflict_decisions": (),
                        "evidence": (),
                        "events": (),
                        "gap_decisions": (),
                        "action_proposals": (),
                    }
                )
        if answer is None or not answer.evidence:
            return answer
        resolved_items = []
        for cached in answer.evidence:
            resolved = self._resolve_cached_evidence(cached, context)
            if resolved is not None:
                resolved_items.append(resolved)
        current = tuple(resolved_items)
        if len(current) == len(answer.evidence):
            return answer.model_copy(update={"evidence": current})
        return answer.model_copy(
            update={
                "status": QueryStatus.DEGRADED,
                "summary": "部分历史证据当前不可访问；已隐藏缓存结论，请重新查询。",
                "summary_evidence_ids": (),
                "attempts": (),
                "rounds": (),
                "entity_decisions": (),
                "claims": (),
                "conflicts": (),
                "cross_checks": (),
                "conflict_decisions": (),
                "gaps": ("cached-evidence-no-longer-authorized",),
                "evidence": current,
                "events": (),
                "gap_decisions": (),
                "action_proposals": (),
            }
        )

    def offer_personal_term(
        self, context: AccessContext, *, term: str, scope: str = "general"
    ) -> AnswerEnvelope:
        """Create a server-owned, owner-bound candidate offer for maintenance."""
        if self.personal_memory is None:
            raise MemoryUnavailable("personal memory is disabled")
        term, scope = normalize_term(term), normalize_scope(scope)
        candidates = self.personal_memory.authority.candidates(context, term)
        from .models import PersonalTermCandidate, PersonalTermInterpretation

        query_id = f"memory-offer-{uuid.uuid4().hex}"
        request = QueryRequest(
            query_id=query_id,
            idempotency_key=query_id,
            question=f"个人称呼确认：{term}",
            tenant_id=context.tenant_id,
            principal_id=context.principal_id,
            purpose=context.purpose,
            scopes=context.scopes,
            policy_version=context.policy_version,
            personal_scope=scope,
        )
        answer = AnswerEnvelope(
            query_id=query_id,
            run_id=_run_id(request),
            status=QueryStatus.NEEDS_INPUT,
            question=request.question,
            summary="请选择当前有权查看的人员。",
            personal_interpretation=PersonalTermInterpretation(
                status="needs-choice",
                term=term,
                scope=scope,
                candidates=tuple(
                    PersonalTermCandidate(person_id=item.person_id, label=item.label)
                    for item in candidates
                ),
                reason="personal-term-unconfirmed",
            ),
            completed_at=utc_now(),
        )
        stored, _ = self.store.reserve(request, answer)
        return self._project_personal_interpretation(stored, context)

    def confirm_personal_term(
        self,
        context: AccessContext,
        *,
        offer_run_id: str,
        term: str,
        scope: str,
        person_id: str,
        confirmation_key: str,
        expected_version: int | None,
        previous_scope: str | None = None,
    ) -> PersonalTermRecord:
        if self.personal_memory is None:
            raise MemoryUnavailable("personal memory is disabled")
        term, scope = normalize_term(term), normalize_scope(scope)
        offered = self.store.get(offer_run_id, context)
        interpretation = (
            offered.personal_interpretation if offered is not None else None
        )
        error = "personal term confirmation requires a current owner-bound offer"
        if offered is None or offered.status != QueryStatus.NEEDS_INPUT:
            raise ValueError(error)
        if interpretation is None or interpretation.status != "needs-choice":
            raise ValueError(error)
        if interpretation.term != term or interpretation.scope != scope:
            raise ValueError(error)
        if person_id not in {item.person_id for item in interpretation.candidates}:
            raise ValueError(error)
        current = self.personal_memory.authority.resolve(context, person_id)
        if current is None or person_id not in {
            item.person_id
            for item in self.personal_memory.authority.candidates(context, term)
        }:
            raise ValueError("person is no longer an authorized candidate")
        if previous_scope is not None and normalize_scope(previous_scope) != scope:
            if expected_version is None:
                raise ValueError("scope change requires the previous version")
            return self.personal_memory.store.move_scope(
                context,
                term=term,
                from_scope=previous_scope,
                to_scope=scope,
                person_id=person_id,
                confirmation_key=confirmation_key,
                expected_version=expected_version,
            )
        return self.personal_memory.store.confirm(
            context,
            term=term,
            scope=scope,
            person_id=person_id,
            confirmation_key=confirmation_key,
            expected_version=expected_version,
        )

    def _project_personal_interpretation(
        self, answer: AnswerEnvelope, context: AccessContext
    ) -> AnswerEnvelope:
        interpretation = answer.personal_interpretation
        resolver = self.personal_memory
        if interpretation is None or resolver is None:
            return answer
        try:
            if interpretation.status == "needs-choice":
                candidates = resolver.authority.candidates(context, interpretation.term)
                visible = {item.person_id: item for item in candidates}
                safe = interpretation.model_copy(
                    update={
                        "candidates": tuple(
                            type(candidate)(
                                person_id=candidate.person_id,
                                label=visible[candidate.person_id].label,
                            )
                            for candidate in interpretation.candidates
                            if candidate.person_id in visible
                        ),
                    }
                )
            elif interpretation.status in {"remembered", "current-only"}:
                if interpretation.status == "remembered":
                    record = resolver.store.get(
                        context, interpretation.term, interpretation.scope
                    )
                    if record is None or record.person_id != interpretation.person_id:
                        raise RuntimeError("personal term is no longer current")
                current = resolver.authority.resolve(
                    context, interpretation.person_id or ""
                )
                if current is None:
                    raise RuntimeError("person no longer authorized")
                safe = interpretation.model_copy(update={"label": current.label})
            else:
                safe = interpretation.model_copy(
                    update={"label": None, "candidates": ()}
                )
        except Exception:
            safe = interpretation.model_copy(
                update={
                    "status": "degraded",
                    "label": None,
                    "person_id": None,
                    "candidates": (),
                    "reason": "current-person-or-memory-check-unavailable",
                }
            )
        return answer.model_copy(update={"personal_interpretation": safe})

    def get_evidence(
        self,
        run_id: str,
        evidence_id: str,
        context: AccessContext,
    ) -> EvidenceLink | None:
        """Resolve evidence from its owner under the caller's current access."""

        answer = self.store.get(run_id, context)
        if answer is None:
            return None
        cached = next(
            (item for item in answer.evidence if item.evidence_id == evidence_id),
            None,
        )
        if cached is None:
            return None
        return self._resolve_cached_evidence(cached, context)

    def _answer_evidence_materials(
        self,
        evidence_by_id: dict[str, EvidenceLink],
        adopted_ids: set[str],
        context: AccessContext,
    ) -> tuple[AnswerEvidenceMaterial, ...]:
        """Prefer source excerpts; re-read the record only when an excerpt is absent."""

        materials: list[AnswerEvidenceMaterial] = []
        for evidence_id in sorted(adopted_ids):
            evidence = evidence_by_id.get(evidence_id)
            if evidence is None:
                continue
            content = evidence.snippet.strip()
            content_kind = "source-excerpt"
            if not content:
                provider = (
                    self.registry.for_connector(evidence.connector_id)
                    if evidence.connector_id
                    else self.registry.for_source(evidence.source_kind)
                )
                resolver = getattr(provider, "resolve_evidence", None)
                current = resolver(evidence_id, context) if callable(resolver) else None
                if current is not None:
                    excerpt = str(current.attributes.get("source_excerpt", "")).strip()
                    original = str(
                        current.attributes.get("original_text")
                        or current.attributes.get("content")
                        or ""
                    ).strip()
                    resolved_excerpt = excerpt or current.summary.strip()
                    content = resolved_excerpt or original
                    content_kind = (
                        "source-excerpt" if resolved_excerpt else "original-record"
                    )
            if content:
                materials.append(
                    AnswerEvidenceMaterial(
                        evidence_id=evidence.evidence_id,
                        source_kind=evidence.source_kind,
                        title=evidence.title,
                        locator=evidence.locator,
                        content=content,
                        content_kind=content_kind,
                    )
                )
        return tuple(materials)

    def submit(self, request: QueryRequest) -> tuple[AnswerEnvelope, bool]:
        """Create one durable running query without waiting for completion."""
        with self._lock_for(request):
            cached = self.store.find(request)
            if cached is not None:
                projected = self.get_answer(
                    cached.run_id, self._runtime_context(request)
                )
                return (projected or cached).model_copy(
                    update={"replayed": True}
                ), False
            if request.ingress_started_at is None:
                request = request.model_copy(update={"ingress_started_at": utc_now()})
            if not ingress_remaining_ms(request):
                expired = self.expire(request)
                return expired, not expired.replayed
            submitted_at = request.ingress_started_at or utc_now()
            decomposition_started = time.perf_counter()
            runtime_context = self._runtime_context(request)
            memory_resolution = (
                self.personal_memory.interpret(
                    request,
                    runtime_context,
                    prior_answer=self.store.get,
                )
                if self.personal_memory is not None
                else None
            )
            if not ingress_remaining_ms(request):
                expired = self.expire(request)
                return expired, not expired.replayed
            if (
                memory_resolution is not None
                and memory_resolution.effective_question is None
            ):
                interpretation = memory_resolution.interpretation
                summary = (
                    "请先确认这个称呼指的是哪位当前有权查看的人员。"
                    if interpretation.status == "needs-choice"
                    else "个人称呼暂时无法安全核验，请补充明确姓名后重试。"
                )
                event = _event(
                    request.query_id,
                    1,
                    "personal-term",
                    summary,
                    status=QueryStatus.NEEDS_INPUT,
                )
                answer = AnswerEnvelope(
                    query_id=request.query_id,
                    run_id=_run_id(request),
                    status=QueryStatus.NEEDS_INPUT,
                    question=request.question,
                    summary=summary,
                    personal_interpretation=interpretation,
                    gaps=(interpretation.reason or "personal-term-needs-confirmation",),
                    events=(event,),
                    created_at=submitted_at,
                    completed_at=utc_now(),
                )
                return self.store.reserve(request, answer)
            compile_request = (
                request.model_copy(
                    update={"question": memory_resolution.effective_question}
                )
                if memory_resolution is not None
                else request
            )
            capabilities = self._capabilities_for_request(request, runtime_context)
            compiled_routing_policy = self._resolve_business_routing_policy(
                runtime_context
            )
            run_id = _run_id(request)
            if not ingress_remaining_ms(request):
                expired = self.expire(request)
                return expired, not expired.replayed
            compiler_node_ms = None
            if self.use_native_rounds:
                from .openjiuwen_workflow import invoke_guarded_stage

                def compile_node(state: dict) -> dict:
                    result = compile_stage(
                        compiler=self.compiler,
                        request=compile_request,
                        run_id=run_id,
                        capabilities=capabilities,
                    )
                    return {
                        **state,
                        "plan": result.plan.model_dump(mode="json"),
                        "assessments": [
                            item.model_dump(mode="json")
                            for item in result.compilation.assessments
                        ],
                        "model_receipts": [
                            item.model_dump(mode="json")
                            for item in result.compilation.model_receipts
                        ],
                        "degraded": result.compilation.degraded,
                        "public_summary": result.compilation.public_summary,
                    }

                compiled_state = asyncio.run(
                    invoke_guarded_stage(
                        "problem_compiler",
                        compile_node,
                        {},
                    )
                )
                compiler_node_ms = compiled_state["executed_node_timings"][0][
                    "elapsed_ms"
                ]
                compiled_plan = QueryPlan.model_validate(compiled_state["plan"])
                compile_result = CompilationStageResult(
                    compilation=CompilationResult(
                        plan=compiled_plan,
                        assessments=tuple(
                            CapabilityAssessment.model_validate(item)
                            for item in compiled_state["assessments"]
                        ),
                        model_receipts=tuple(
                            ModelInvocationReceipt.model_validate(item)
                            for item in compiled_state["model_receipts"]
                        ),
                        degraded=bool(compiled_state["degraded"]),
                        public_summary=str(compiled_state["public_summary"]),
                    ),
                    plan=compiled_plan,
                )
            else:
                compile_result = compile_stage(
                    compiler=self.compiler,
                    request=compile_request,
                    run_id=run_id,
                    capabilities=capabilities,
                )
            compilation = compile_result.compilation
            plan = compile_result.plan
            if not ingress_remaining_ms(request):
                expired = self.expire(request)
                return expired, not expired.replayed
            compilation_elapsed_ms = max(
                0, int((time.perf_counter() - decomposition_started) * 1000)
            )
            first_event = _event(
                request.query_id,
                1,
                "decomposition",
                f"已自动拆分为 {len(plan.subquestions)} 个可验证子问题。"
                f"{compilation.public_summary}",
                status="running",
                duration_ms=compilation_elapsed_ms,
            )
            now = utc_now()
            compiler_timing = StageTiming(
                stage="problem-compiler",
                model_ms=sum(item.total_ms for item in compilation.model_receipts),
                total_ms=compilation_elapsed_ms,
                started_at=now,
                completed_at=now,
            )
            execution_nodes = (
                ExecutionNode(
                    node_id="problem-compiler",
                    run_id=run_id,
                    node_kind="problem-compiler",
                    status=ExecutionNodeStatus.COMPLETE,
                    attempt=1,
                    output_refs=(f"plan:{plan.plan_id}",),
                    started_at=now,
                    completed_at=now,
                    timing=compiler_timing,
                ),
                *(
                    ExecutionNode(
                        node_id=item.subquestion_id,
                        run_id=run_id,
                        node_kind="deep-search-objective",
                        depends_on=("problem-compiler", *item.depends_on),
                        input_refs=(f"plan:{plan.plan_id}",),
                    )
                    for item in plan.subquestions
                ),
                ExecutionNode(
                    node_id="answer-synthesis",
                    run_id=run_id,
                    node_kind="answer-synthesis",
                    depends_on=tuple(item.subquestion_id for item in plan.subquestions),
                ),
            )
            running = AnswerEnvelope(
                query_id=request.query_id,
                run_id=run_id,
                status=QueryStatus.RUNNING,
                question=request.question,
                personal_interpretation=(
                    memory_resolution.interpretation
                    if memory_resolution is not None
                    else None
                ),
                summary="正在查询授权来源并交叉校验证据。",
                plan=plan,
                events=(first_event,),
                capability_assessments=compilation.assessments,
                model_receipts=compilation.model_receipts,
                execution_nodes=execution_nodes,
                stage_timings=(
                    (
                        compiler_timing,
                        StageTiming(
                            stage="agent-core:problem-compiler",
                            total_ms=compiler_node_ms,
                        ),
                    )
                    if compiler_node_ms is not None
                    else (compiler_timing,)
                ),
                versions=(
                    {
                        "business_routing_policy_id": (
                            compiled_routing_policy.policy.policy_id
                        ),
                        "business_routing_policy_version": (
                            compiled_routing_policy.policy.version
                        ),
                        "business_routing_policy_digest": (
                            compiled_routing_policy.digest
                        ),
                    }
                    if compiled_routing_policy is not None
                    else (
                        {"business_routing_policy_digest": "none"}
                        if self.routing_policy_resolver is not None
                        else {}
                    )
                ),
                created_at=submitted_at,
            )
            stored, created = self.store.reserve(request, running)
            if created:
                self.store.save_execution_nodes(request, run_id, execution_nodes)
                self.store.record_model_receipts(
                    request, run_id, compilation.model_receipts
                )
            return stored, created

    def execute(self, request: QueryRequest) -> AnswerEnvelope:
        """Execute synchronously while preserving the same durable run semantics."""
        answer, created = self.submit(request)
        if answer.status == QueryStatus.RUNNING:
            completed = self.complete(request)
            projected = self.get_answer(
                completed.run_id, self._runtime_context(request)
            )
            if projected is not None:
                completed = projected
            return (
                completed
                if created
                else completed.model_copy(update={"replayed": True})
            )
        return answer

    def complete(self, request: QueryRequest) -> AnswerEnvelope:
        """Complete a previously reserved run and persist progress incrementally."""
        return self._complete_request(request)

    def complete_native(self, request: QueryRequest) -> AnswerEnvelope:
        """Formal Runtime entry; refuse a service without native graph binding."""

        if not self.use_native_rounds:
            raise RuntimeError("native main-chain workflow is unavailable")
        return self._complete_request(request)

    def _complete_request(self, request: QueryRequest) -> AnswerEnvelope:
        """Share durable run handling without routing Runtime through complete()."""
        with self._lock_for(request):
            current = self.store.find(request)
            if current is None:
                raise RuntimeError("query run must be reserved before completion")
            request = request.model_copy(
                update={"ingress_started_at": current.created_at}
            )
            if current.status != QueryStatus.RUNNING:
                return current.model_copy(update={"replayed": False})
            try:
                return self._complete_locked(
                    request, current.model_copy(update={"replayed": False})
                )
            except Exception:
                cancelled = self.store.find(request)
                if cancelled is not None and cancelled.status != QueryStatus.RUNNING:
                    return cancelled.model_copy(update={"replayed": False})
                events = list(current.events)
                failed_event = _event(
                    request.query_id,
                    len(events) + 1,
                    "answer",
                    "查询未能安全完成，请稍后使用同一请求标识恢复。",
                    status=QueryStatus.FAILED,
                )
                self.store.append_event(current.run_id, failed_event)
                failed = current.model_copy(
                    update={
                        "status": QueryStatus.FAILED,
                        "summary": failed_event.summary,
                        "events": tuple(events + [failed_event]),
                        "completed_at": utc_now(),
                    }
                )
                if self.store.update_answer(failed):
                    return failed
                return self._cancelled_answer(request)

    def cancel(
        self,
        run_id: str,
        context: AccessContext,
    ) -> tuple[AnswerEnvelope, bool]:
        """Request cooperative cancellation inside the current access boundary."""

        return self.store.cancel(run_id, context)

    def expire(self, request: QueryRequest) -> AnswerEnvelope:
        """Fence a timed-out run even when compilation has not reserved it yet."""

        run_id = _run_id(request)
        current = self.store.find(request)
        if current is not None:
            request = request.model_copy(
                update={"ingress_started_at": current.created_at}
            )
        if current is None:
            event = _event(
                request.query_id, 1, "answer", DEADLINE_GAP,
                status=QueryStatus.INSUFFICIENT,
            )
            expired = AnswerEnvelope(
                query_id=request.query_id,
                run_id=run_id,
                status=QueryStatus.INSUFFICIENT,
                question=request.question,
                summary=DEADLINE_GAP,
                gaps=(DEADLINE_GAP,),
                events=(event,),
                budget=BudgetReceipt(
                    provider_calls=0,
                    recalled_candidates=0,
                    elapsed_ms=ingress_elapsed_ms(request),
                    limit_provider_calls=0,
                    limit_candidates=0,
                    counts_finalized=False,
                    rounds_used=0,
                    limit_rounds=0,
                    stop_reason="total-deadline-exceeded",
                ),
                stage_timings=(
                    StageTiming(
                        stage="deep-search-total",
                        total_ms=ingress_elapsed_ms(request),
                    ),
                ),
                created_at=request.ingress_started_at or utc_now(),
                completed_at=utc_now(),
            )
            current, created = self.store.reserve(request, expired)
            if created:
                return current
        if current.status != QueryStatus.RUNNING:
            return current.model_copy(update={"replayed": False})
        answer, _ = self.store.expire(
            run_id,
            self._runtime_context(request),
            elapsed_ms=ingress_elapsed_ms(request),
            gap=DEADLINE_GAP,
        )
        return answer

    def _cancelled_answer(self, request: QueryRequest) -> AnswerEnvelope:
        answer = self.store.find(request)
        if answer is None or answer.status == QueryStatus.RUNNING:
            raise RuntimeError("terminal query result is unavailable")
        return answer.model_copy(update={"replayed": False})

    def _complete_locked(
        self, request: QueryRequest, initial: AnswerEnvelope
    ) -> AnswerEnvelope:
        started = time.perf_counter()
        started_at = datetime.now(timezone.utc)
        run_id = initial.run_id
        plan = initial.plan or decompose(request)
        remaining_ms = ingress_remaining_ms(request)
        if not remaining_ms:
            return self.expire(request)
        deadline_at = started + (min(plan.timeout_ms, remaining_ms) / 1000)
        events = list(initial.events)
        stage_timings = list(initial.stage_timings)
        compiler_ms = sum(
            item.total_ms for item in stage_timings if item.stage == "problem-compiler"
        )
        queued_ms = max(
            0,
            int(
                (
                    started_at - datetime.fromisoformat(initial.created_at)
                ).total_seconds()
                * 1000
            )
            - compiler_ms,
        )
        stage_timings.append(
            StageTiming(
                stage="query-queue",
                queue_ms=queued_ms,
                total_ms=queued_ms,
                started_at=initial.created_at,
                completed_at=started_at.isoformat(),
            )
        )
        if self.store.cancellation_requested(run_id):
            return self._cancelled_answer(request)
        missing = requires_minimal_input(request.question)
        if missing:
            final_event = _event(
                request.query_id,
                len(events) + 1,
                "answer",
                missing,
                status=QueryStatus.INSUFFICIENT,
            )
            events.append(final_event)
            self.store.append_event(run_id, final_event)
            self.store.terminalize_unfinished_nodes(
                run_id,
                self._runtime_context(request),
                status=ExecutionNodeStatus.SKIPPED,
                reason="missing-minimal-input",
            )
            answer = initial.model_copy(
                update={
                    "status": QueryStatus.INSUFFICIENT,
                    "summary": missing,
                    "gaps": (missing,),
                    "events": tuple(events),
                    "execution_nodes": self.store.list_execution_nodes(
                        run_id, self._runtime_context(request)
                    ),
                    "completed_at": utc_now(),
                }
            )
            if self.store.update_answer(answer):
                return answer
            return self._cancelled_answer(request)

        attempts = []
        route_receipts = []
        rounds = []
        candidates_by_kind: dict[str, tuple[SearchCandidate, ...]] = {}
        candidates_by_goal: dict[str, tuple[SearchCandidate, ...]] = {}
        shared_candidates: list[SearchCandidate] = []
        evidence_gaps: list[str] = []
        gap_decisions: list[EvidenceGapDecision] = []
        unavailable: set[str] = set()
        provider_calls = 0
        recalled_candidates = 0
        budget_exhausted = False
        candidate_budget_exhausted = False
        total_deadline_exhausted = False
        resolved_mention: str | None = None
        sequence = 1
        worker_id = f"query-worker-{threading.get_ident()}"
        runtime_context = self._runtime_context(request)
        capabilities = self._capabilities_for_request(request, runtime_context)
        news_time = None
        if any(capability.source_kind == "news" for capability in capabilities):
            try:
                news_time = resolve_news_time(request)
            except ValueError:
                summary = "资讯时间范围或时区无法核验，请提供明确时间。"
                final_event = _event(
                    request.query_id,
                    len(events) + 1,
                    "answer",
                    summary,
                    status=QueryStatus.NEEDS_INPUT,
                )
                events.append(final_event)
                self.store.append_event(run_id, final_event)
                self.store.terminalize_unfinished_nodes(
                    run_id,
                    runtime_context,
                    status=ExecutionNodeStatus.SKIPPED,
                    reason="invalid-news-time",
                )
                answer = initial.model_copy(
                    update={
                        "status": QueryStatus.NEEDS_INPUT,
                        "summary": summary,
                        "gaps": (summary,),
                        "events": tuple(events),
                        "execution_nodes": self.store.list_execution_nodes(
                            run_id, runtime_context
                        ),
                        "completed_at": utc_now(),
                    }
                )
                if self.store.update_answer(answer):
                    return answer
                return self._cancelled_answer(request)
        compiled_routing_policy = self._resolve_business_routing_policy(
            runtime_context,
            policy_digest=initial.versions.get("business_routing_policy_digest"),
        )
        if not capabilities:
            final_event = _event(
                request.query_id,
                len(events) + 1,
                "answer",
                "本次选择的信息来源当前不可用，请重新接入至少一个有权来源。",
                status=QueryStatus.INSUFFICIENT,
            )
            events.append(final_event)
            self.store.append_event(run_id, final_event)
            answer = initial.model_copy(
                update={
                    "status": QueryStatus.INSUFFICIENT,
                    "summary": final_event.summary,
                    "gaps": (final_event.summary,),
                    "events": tuple(events),
                    "completed_at": utc_now(),
                }
            )
            if self.store.update_answer(answer):
                return answer
            return self._cancelled_answer(request)

        def execute_subquestion(subquestion: SubQuestion) -> bool:
            nonlocal sequence, provider_calls, recalled_candidates
            nonlocal budget_exhausted, candidate_budget_exhausted
            nonlocal total_deadline_exhausted, resolved_mention
            if self.store.cancellation_requested(run_id):
                raise RuntimeError("query cancelled before next objective")
            if time.perf_counter() >= deadline_at:
                total_deadline_exhausted = True
                return True
            checkpoint = self.store.load_execution_checkpoint(
                run_id, subquestion.subquestion_id, runtime_context
            )
            if isinstance(checkpoint, list):
                recovered = tuple(
                    SearchCandidate.model_validate(item) for item in checkpoint
                )
                candidates_by_kind[subquestion.kind] = recovered
                candidates_by_goal[subquestion.subquestion_id] = recovered
                shared_candidates.extend(recovered)
                sequence += 1
                recovered_event = _event(
                    request.query_id,
                    sequence,
                    "node-recovered",
                    "已从持久化检查点恢复该目标，不重复调用来源。",
                    subquestion_id=subquestion.subquestion_id,
                    counts={"candidates": len(recovered)},
                )
                events.append(recovered_event)
                self.store.append_event(run_id, recovered_event)
                return False
            claimed_node = self.store.claim_execution_node(
                run_id,
                subquestion.subquestion_id,
                worker_id=worker_id,
                lease_seconds=max(1, plan.timeout_ms // 1000 + 1),
                context=runtime_context,
            )
            if claimed_node is None:
                raise RuntimeError("execution node is leased or not ready")
            if subquestion.capability == CapabilityType.CAPABILITY_GAP:
                gap = (
                    f"{subquestion.objective}所需的信息来源尚未接入或当前身份无权使用，"
                    "无法核验相关事实。"
                )
                evidence_gaps.append(gap)
                sequence += 1
                gap_event = _event(
                    request.query_id,
                    sequence,
                    "capability-gap",
                    gap,
                    subquestion_id=subquestion.subquestion_id,
                    counts={"sources_called": 0},
                )
                events.append(gap_event)
                self.store.append_event(run_id, gap_event)
                self.store.finish_execution_node(
                    run_id,
                    subquestion.subquestion_id,
                    worker_id=worker_id,
                    context=runtime_context,
                )
                return False
            node_held = True
            if self.use_native_rounds and isinstance(checkpoint, dict):
                released = self.store.finish_execution_node(
                    run_id,
                    subquestion.subquestion_id,
                    worker_id=worker_id,
                    context=runtime_context,
                    status=ExecutionNodeStatus.CHECKPOINTED,
                    checkpoint_payload=checkpoint,
                )
                if released is None:
                    raise RuntimeError("native workflow checkpoint is unavailable")
                node_held = False
            if (
                subquestion.search_strategy == "dependency-evidence"
                and shared_candidates
            ):
                shared_unique, _, _ = deduplicate(shared_candidates)
                shared_sufficient, dependency_gap = self._is_sufficient(
                    subquestion, shared_unique
                )
                if shared_sufficient:
                    candidates_by_kind[subquestion.kind] = shared_unique
                    candidates_by_goal[subquestion.subquestion_id] = shared_unique
                    sequence += 1
                    reused_event = _event(
                        request.query_id,
                        sequence,
                        "dependency-evidence-reused",
                        "前序证据已满足该目标，不重复调用来源。",
                        subquestion_id=subquestion.subquestion_id,
                        counts={"evidence": len(shared_unique)},
                    )
                    events.append(reused_event)
                    self.store.append_event(run_id, reused_event)
                    self.store.finish_execution_node(
                        run_id,
                        subquestion.subquestion_id,
                        worker_id=worker_id,
                        context=runtime_context,
                        checkpoint_payload=[
                            item.model_dump(mode="json") for item in shared_unique
                        ],
                        output_refs=tuple(item.doc_id for item in shared_unique),
                    )
                    return False
                candidates_by_kind[subquestion.kind] = shared_unique
                candidates_by_goal[subquestion.subquestion_id] = shared_unique
                shared_candidates.extend(shared_unique)
                if dependency_gap:
                    evidence_gaps.append(dependency_gap)
                self.store.finish_execution_node(
                    run_id,
                    subquestion.subquestion_id,
                    worker_id=worker_id,
                    context=runtime_context,
                    checkpoint_payload=[
                        item.model_dump(mode="json") for item in shared_unique
                    ],
                    output_refs=tuple(item.doc_id for item in shared_unique),
                )
                return False
            effective_subquestion = subquestion
            if news_time is not None and "news" in subquestion.allowed_sources:
                effective_subquestion = effective_subquestion.model_copy(
                    update={
                        "time_constraints": tuple(
                            dict.fromkeys(
                                (
                                    *effective_subquestion.time_constraints,
                                    *news_time.constraints(),
                                )
                            )
                        ),
                    }
                )
            if resolved_mention and subquestion.kind == "public-activity":
                effective_subquestion = effective_subquestion.model_copy(
                    update={
                        "keywords": (resolved_mention, "参加", "出席", "调研", "会议")
                    }
                )
            elif resolved_mention and subquestion.kind == "tenure":
                effective_subquestion = effective_subquestion.model_copy(
                    update={"keywords": (resolved_mention, "聘任", "任期")}
                )
            elif (
                subquestion.kind == "work-search"
                and subquestion.search_strategy == "direct"
            ):
                effective_subquestion = effective_subquestion.model_copy(
                    update={
                        "keywords": query_terms(subquestion),
                        "allowed_sources": tuple(
                            capability.source_kind for capability in capabilities
                        ),
                    }
                )

            latest_news = _latest_news_requested(effective_subquestion)
            accumulated: list[SearchCandidate] = []
            attempted_sources: set[str] = set()
            round_subquestion = effective_subquestion
            route_input_evidence_ids: tuple[str, ...] = ()
            sufficient = False
            evidence_gap: str | None = None
            native_rounds: tuple[dict, ...] | None = None
            if self.use_native_rounds:
                from .openjiuwen_workflow import (
                    GuardedRoundDependencies,
                    guarded_round_handlers,
                    invoke_bounded_rounds,
                )

                initial_groups = max(1, len(query_groups(round_subquestion)))
                remaining_calls = plan.provider_budget - provider_calls
                remaining_candidates = plan.max_candidates - recalled_candidates
                native_remaining_ms = int((deadline_at - time.perf_counter()) * 1000)
                if native_remaining_ms < 500 and not isinstance(checkpoint, dict):
                    total_deadline_exhausted = True
                    native_rounds = ()
                elif remaining_calls < initial_groups and not isinstance(
                    checkpoint, dict
                ):
                    budget_exhausted = True
                    native_rounds = ()
                elif remaining_candidates < initial_groups and not isinstance(
                    checkpoint, dict
                ):
                    candidate_budget_exhausted = True
                    native_rounds = ()
                else:
                    native_input = {
                        "subquestion": round_subquestion.model_dump(mode="json"),
                        "round_number": 1,
                        "max_sources": min(
                            remaining_calls // initial_groups,
                            remaining_candidates // initial_groups,
                        ),
                        "deadline_ms": min(
                            plan.per_attempt_timeout_ms, native_remaining_ms
                        ),
                        "candidate_budget": remaining_candidates,
                        "search_strategy": subquestion.search_strategy,
                        "latest_news": latest_news,
                        "planning_deadline_ms": min(120_000, native_remaining_ms),
                        "deadline_at": deadline_at,
                        "can_continue": plan.max_rounds > 1,
                        "provider_budget_remaining": remaining_calls,
                        "groups_per_source": initial_groups,
                        "attempted_sources": [],
                        "accumulated": [],
                        "input_evidence_ids": [],
                        "previous_gap": None,
                    }
                    if isinstance(checkpoint, dict):
                        if checkpoint.get("kind") != "native-bounded-v1":
                            raise RuntimeError("unknown native workflow checkpoint")
                        native_input = checkpoint["state"]
                        native_input["deadline_at"] = deadline_at
                        if native_remaining_ms < 500 and not native_input.get("stop"):
                            native_input["stop"] = True
                            native_input["stop_reason"] = "deadline"

                    def checkpoint_round(state: dict) -> None:
                        nonlocal node_held
                        if self.store.cancellation_requested(run_id):
                            raise RuntimeError("query cancelled before checkpoint")
                        if not node_held:
                            reclaimed = self.store.claim_execution_node(
                                run_id,
                                subquestion.subquestion_id,
                                worker_id=worker_id,
                                lease_seconds=max(1, plan.timeout_ms // 1000 + 1),
                                context=runtime_context,
                            )
                            if reclaimed is None:
                                raise RuntimeError(
                                    "native workflow checkpoint lease failed"
                                )
                            node_held = True
                        finished = self.store.finish_execution_node(
                            run_id,
                            subquestion.subquestion_id,
                            worker_id=worker_id,
                            context=runtime_context,
                            status=ExecutionNodeStatus.CHECKPOINTED,
                            checkpoint_payload={
                                "kind": "native-bounded-v1",
                                "state": state,
                            },
                        )
                        if finished is None:
                            raise RuntimeError("native workflow checkpoint failed")
                        node_held = False

                    if native_input.get("stop"):
                        native_output = native_input
                    else:
                        native_output = asyncio.run(
                            invoke_bounded_rounds(
                                guarded_round_handlers(
                                    GuardedRoundDependencies(
                                        request=request,
                                        run_id=run_id,
                                        context=runtime_context,
                                        capabilities=capabilities,
                                        router=self.router,
                                        retrieval=self.retrieval,
                                        gap_planner=self.gap_planner,
                                        policy=compiled_routing_policy,
                                        routing_context=lambda subq, number, attempted, revisit, budget,
                                        evidence_ids, gap: (
                                            self._round_routing_context(
                                                request=request,
                                                subquestion=subq,
                                                round_number=number,
                                                attempted_sources=attempted,
                                                allow_revisit=revisit,
                                                remaining_budget=budget,
                                                evidence_ids=evidence_ids,
                                                evidence_gap=gap,
                                            )
                                        ),
                                        is_sufficient=self._is_sufficient,
                                        missing_information_policy=self.missing_information_policy,
                                        is_cancelled=lambda: (
                                            self.store.cancellation_requested(run_id)
                                        ),
                                    )
                                ),
                                native_input,
                                max_rounds=plan.max_rounds,
                                on_round_complete=checkpoint_round,
                            )
                        )
                    native_rounds = tuple(native_output["round_history"])
                    if native_output.get("stop_reason") == "deadline":
                        total_deadline_exhausted = True
                    elif native_output.get("stop_reason") == "provider-budget":
                        budget_exhausted = True
                    elif native_output.get("stop_reason") == "candidate-budget":
                        candidate_budget_exhausted = True

            round_count = (
                len(native_rounds) if native_rounds is not None else plan.max_rounds
            )
            for round_number in range(1, round_count + 1):
                native_state = (
                    native_rounds[round_number - 1]
                    if native_rounds is not None
                    else None
                )
                if self.store.cancellation_requested(run_id):
                    raise RuntimeError("query cancelled before next round")
                remaining_ms = int((deadline_at - time.perf_counter()) * 1000)
                if native_state is None and remaining_ms < 500:
                    total_deadline_exhausted = True
                    break
                if native_state is not None:
                    round_subquestion = SubQuestion.model_validate(
                        native_state["subquestion"]
                    )
                    route_input_evidence_ids = tuple(
                        native_state.get("input_evidence_ids", ())
                    )
                groups_per_source = max(1, len(query_groups(round_subquestion)))
                remaining_budget = plan.provider_budget - provider_calls
                remaining_candidates = plan.max_candidates - recalled_candidates
                max_sources_by_calls = remaining_budget // groups_per_source
                max_sources_by_candidates = remaining_candidates // groups_per_source
                if native_state is None and max_sources_by_calls <= 0:
                    budget_exhausted = True
                    break
                if native_state is None and max_sources_by_candidates <= 0:
                    candidate_budget_exhausted = True
                    break
                max_sources = min(max_sources_by_calls, max_sources_by_candidates)
                allow_revisit = (
                    round_number > 1
                    and (round_subquestion.search_strategy == "evidence-linked"
                         or (round_number == 2 and is_contextual_subject_query(
                             round_subquestion, self.missing_information_policy)))
                    and bool(round_subquestion.query_groups)
                )
                routing_context = self._round_routing_context(
                    request=request,
                    subquestion=round_subquestion,
                    round_number=round_number,
                    attempted_sources=attempted_sources,
                    allow_revisit=allow_revisit,
                    remaining_budget=max_sources,
                    evidence_ids=route_input_evidence_ids,
                    evidence_gap=evidence_gap,
                )
                if native_state is not None:
                    route_result = RouteStageResult(
                        receipt=RouteReceipt.model_validate(
                            native_state["route_receipt"]
                        ),
                        selected_sources=tuple(native_state["selected_sources"]),
                    )
                else:
                    route_result = route_stage(
                        router=self.router,
                        policy=compiled_routing_policy,
                        routing_context=routing_context,
                        subquestion=round_subquestion,
                        capabilities=capabilities,
                        original_question=request.question,
                        round_number=round_number,
                        attempted_sources=frozenset(attempted_sources),
                        allow_revisit=allow_revisit,
                        input_evidence_ids=route_input_evidence_ids,
                        max_sources=max_sources,
                    )
                route = route_result.receipt
                selected = route_result.selected_sources
                route_receipts.append(route)
                if native_state is not None:
                    stage_timings.extend(
                        StageTiming(
                            stage=(
                                f"agent-core:{route.round_id}:"
                                f"{item['node'].rsplit('_', 1)[0]}"
                            ),
                            total_ms=int(item["elapsed_ms"]),
                        )
                        for item in native_state["round_node_timings"]
                        if not item["node"].startswith("advance_")
                    )
                stage_timings.append(
                    StageTiming(
                        stage=f"route:{route.round_id}",
                        model_ms=route.rerank_elapsed_ms,
                        total_ms=route.routing_elapsed_ms,
                    )
                )
                sequence += 1
                route_event = _event(
                    request.query_id,
                    sequence,
                    "route-selected",
                    route.summary,
                    subquestion_id=subquestion.subquestion_id,
                    counts={
                        "authorized": len(capabilities),
                        "eligible": route.eligible_count,
                        "selected": len(selected),
                    },
                    duration_ms=route.routing_elapsed_ms,
                )
                events.append(route_event)
                self.store.append_event(run_id, route_event)

                if not selected:
                    if route.fallback == "model-routing-unavailable":
                        if ROUTING_UNAVAILABLE_GAP not in evidence_gaps:
                            evidence_gaps.append(ROUTING_UNAVAILABLE_GAP)
                    break
                if self.store.cancellation_requested(run_id):
                    raise RuntimeError("query cancelled before retrieval")
                reserved_calls = len(selected) * groups_per_source
                provider_calls += reserved_calls
                retrieval_started = time.perf_counter()
                if native_state is not None:
                    retrieval_result = RetrievalStageResult(
                        attempts=tuple(
                            SearchAttempt.model_validate(item)
                            for item in native_state["attempts"]
                        ),
                        candidates=tuple(
                            SearchCandidate.model_validate(item)
                            for item in native_state["newly_retrieved"]
                        ),
                        unavailable_sources=tuple(native_state["unavailable_sources"]),
                        elapsed_ms=int(native_state["retrieval_elapsed_ms"]),
                    )
                else:
                    retrieval_result = retrieval_stage(
                        engine=self.retrieval,
                        subquestion=round_subquestion,
                        context=runtime_context,
                        selected_sources=selected,
                        round_number=round_number,
                        deadline_ms=min(plan.per_attempt_timeout_ms, remaining_ms),
                        candidate_budget=remaining_candidates,
                        is_cancelled=lambda: self.store.cancellation_requested(run_id),
                    )
                current_attempts = retrieval_result.attempts
                candidates = retrieval_result.candidates
                missing_capabilities = retrieval_result.unavailable_sources
                retrieval_elapsed_ms = retrieval_result.elapsed_ms
                attempted_sources.update(selected)
                if self.store.cancellation_requested(run_id):
                    raise RuntimeError("query cancelled after retrieval")
                recalled_candidates += sum(
                    item.accounting.authorized_recalled for item in current_attempts
                )
                attempts.extend(current_attempts)
                accumulated.extend(candidates)
                unavailable.update(missing_capabilities)
                processing_started = time.perf_counter()
                if native_state is not None:
                    candidate_result = CandidateStageResult(
                        retained=tuple(
                            SearchCandidate.model_validate(item)
                            for item in native_state["retained"]
                        ),
                        new_evidence_ids=tuple(native_state["new_evidence_ids"]),
                    )
                else:
                    candidate_result = candidate_stage(
                        accumulated=accumulated,
                        newly_retrieved=tuple(candidates),
                        subquestion=round_subquestion,
                        search_strategy=subquestion.search_strategy,
                        latest_news=latest_news,
                        include_subject_context=self.missing_information_policy == "ask_for_missing_fact",
                    )
                retained = candidate_result.retained
                output_evidence_ids = candidate_result.new_evidence_ids
                if native_state is not None:
                    sufficient = bool(native_state["sufficient"])
                    evidence_gap = native_state["evidence_gap"]
                    candidate_processing_ms = int(
                        native_state["candidate_processing_ms"]
                    )
                else:
                    sufficient, evidence_gap = self._is_sufficient(
                        subquestion, retained
                    )
                    candidate_processing_ms = max(
                        0, int((time.perf_counter() - processing_started) * 1000)
                    )
                planning_budget_ms = max(
                    0,
                    int((deadline_at - time.perf_counter()) * 1000),
                )
                if planning_budget_ms < 500:
                    total_deadline_exhausted = True
                can_continue = (
                    round_number < plan.max_rounds
                    and provider_calls < plan.provider_budget
                    and not total_deadline_exhausted
                )
                follow_up = None
                planning_receipts = ()
                planning_elapsed_ms = 0
                proposal_status = "not-applicable"
                if not sufficient and can_continue and evidence_gap:
                    available_source_kinds = tuple(
                        capability.source_kind for capability in capabilities
                    )
                    if native_state is not None:
                        native_follow_up = native_state.get("follow_up")
                        follow_up = (
                            EvidenceGapPlan(
                                subquestion=SubQuestion.model_validate(
                                    native_follow_up["subquestion"]
                                ),
                                clues=tuple(native_follow_up["clues"]),
                                evidence_ids=tuple(native_follow_up["evidence_ids"]),
                                target_sources=tuple(
                                    native_follow_up["target_sources"]
                                ),
                                query_groups=tuple(native_follow_up["query_groups"]),
                                summary=native_follow_up["summary"],
                                engine=native_follow_up["engine"],
                            )
                            if native_follow_up is not None
                            else None
                        )
                        planning_receipts = tuple(
                            ModelInvocationReceipt.model_validate(item)
                            for item in native_state.get("planning_receipts", ())
                        )
                        proposal_status = native_state.get(
                            "proposal_status", "not-applicable"
                        )
                        planning_elapsed_ms = int(
                            native_state.get("planning_elapsed_ms", 0)
                        )
                    else:
                        gap_result = evidence_gap_stage(
                            planner=self.gap_planner,
                            subquestion=round_subquestion,
                            retained=retained,
                            evidence_gap=evidence_gap,
                            available_sources=available_source_kinds,
                            attempted_sources=frozenset(attempted_sources),
                            next_round_number=round_number + 1,
                            run_id=run_id,
                            locale=request.locale,
                            deadline_ms=min(120000, planning_budget_ms),
                            cancel_requested=lambda: self.store.cancellation_requested(
                                run_id
                            ),
                        )
                        planning_receipts = gap_result.model_receipts
                        proposal_status = gap_result.proposal_status
                        follow_up = gap_result.follow_up
                        planning_elapsed_ms = gap_result.elapsed_ms
                    if planning_receipts:
                        self.store.record_model_receipts(
                            request,
                            run_id,
                            planning_receipts,
                        )
                    if self.store.cancellation_requested(run_id):
                        raise RuntimeError("query cancelled after evidence planning")
                contextual = (
                    contextual_subject_query(
                        round_subquestion, policy=self.missing_information_policy,
                        candidates=retained, next_round_number=round_number + 1,
                    ) if not sufficient and can_continue else None
                )
                if follow_up is not None:
                    next_action = follow_up.summary
                elif contextual is not None:
                    next_action = "按明确对象补查授权记录，仅用于确认缺失信息的上下文"
                elif (
                    not sufficient
                    and can_continue
                    and subquestion.search_strategy == "direct"
                ):
                    next_action = "重新评估全部有权来源并优先覆盖未尝试来源"
                elif (
                    not sufficient and subquestion.search_strategy == "evidence-linked"
                ):
                    next_action = "未发现可安全使用的新线索，停止扩展"
                else:
                    next_action = None
                gap_decisions.append(
                    EvidenceGapDecision(
                        decision_id=f"gap-{run_id}-{route.round_id}",
                        run_id=run_id,
                        subquestion_id=subquestion.subquestion_id,
                        round_id=route.round_id,
                        action=(
                            EvidenceGapAction.STOP
                            if sufficient
                            else EvidenceGapAction.CONTINUE
                            if follow_up is not None or contextual is not None
                            else EvidenceGapAction.CLARIFY
                        ),
                        missing_predicates=(evidence_gap,) if evidence_gap else (),
                        input_evidence_ids=(
                            follow_up.evidence_ids if follow_up is not None else ()
                        ),
                        target_sources=(
                            follow_up.target_sources if follow_up is not None
                            else contextual.allowed_sources if contextual is not None else ()
                        ),
                        query_groups=(
                            follow_up.query_groups if follow_up is not None
                            else contextual.query_groups if contextual is not None else ()
                        ),
                        summary=(
                            "证据已满足完成条件。"
                            if sufficient
                            else follow_up.summary
                            if follow_up is not None
                            else next_action
                            if contextual is not None
                            else f"当前仍缺少：{evidence_gap}"
                        ),
                        engine=(
                            follow_up.engine
                            if follow_up is not None
                            else "explicit-subject-context-query-v1"
                            if contextual is not None
                            else "deterministic-evidence-sufficiency-v1"
                        ),
                        model_receipt_id=(
                            planning_receipts[0].receipt_id
                            if planning_receipts
                            else None
                        ),
                        proposal_status=proposal_status,
                    )
                )
                follow_up_evidence_ids = frozenset(
                    follow_up.evidence_ids if follow_up is not None else ()
                )
                output_evidence_id_set = frozenset(output_evidence_ids)
                candidate_previews = tuple(
                    RoundCandidatePreview(
                        evidence_id=candidate.doc_id,
                        source_kind=candidate.source_kind,
                        connector_id=candidate.connector_id or candidate.provider,
                        title=candidate.title.strip()[:300],
                        snippet=candidate.summary.strip()[:2_000],
                        locator=candidate.locator.strip()[:500],
                        source_version=_public_preview_identity(candidate)[0],
                        content_digest=_public_preview_identity(candidate)[1],
                        status=(
                            "used-for-follow-up"
                            if candidate.doc_id in follow_up_evidence_ids
                            else "retained"
                            if candidate.doc_id in output_evidence_id_set
                            else "not-carried-forward"
                        ),
                        reason=(
                            "用于提取下一轮检索线索"
                            if candidate.doc_id in follow_up_evidence_ids
                            else "通过本轮去重与相关性过滤"
                            if candidate.doc_id in output_evidence_id_set
                            else "与已有证据重复或未进入本轮保留集"
                        ),
                    )
                    for candidate in candidates
                )
                rounds.append(
                    QueryRound(
                        round_id=route.round_id,
                        round_number=round_number,
                        subquestion_id=subquestion.subquestion_id,
                        status="sufficient" if sufficient else "insufficient",
                        selected_sources=selected,
                        attempt_ids=tuple(item.attempt_id for item in current_attempts),
                        retained_candidates=len(retained),
                        evidence_gap=evidence_gap,
                        next_action=next_action,
                        input_queries=query_groups(round_subquestion),
                        output_evidence_ids=output_evidence_ids,
                        candidate_previews=candidate_previews,
                        discovered_clues=(
                            follow_up.clues if follow_up is not None else ()
                        ),
                        input_evidence_ids=(
                            follow_up.evidence_ids if follow_up is not None else ()
                        ),
                        planning_summary=(
                            follow_up.summary if follow_up is not None else None
                        ),
                        planning_engine=(
                            follow_up.engine if follow_up is not None else "none"
                        ),
                        proposal_status=proposal_status,
                        next_target_sources=(
                            follow_up.target_sources if follow_up is not None
                            else contextual.allowed_sources if contextual is not None else ()
                        ),
                        next_query_groups=(
                            follow_up.query_groups if follow_up is not None
                            else contextual.query_groups if contextual is not None else ()
                        ),
                        retrieval_elapsed_ms=retrieval_elapsed_ms,
                        planning_elapsed_ms=planning_elapsed_ms,
                    )
                )
                stage_timings.append(
                    StageTiming(
                        stage=f"round:{route.round_id}",
                        provider_ms=max(
                            (item.elapsed_ms for item in current_attempts), default=0
                        ),
                        candidate_processing_ms=candidate_processing_ms,
                        evidence_judge_ms=planning_elapsed_ms,
                        total_ms=(
                            retrieval_elapsed_ms
                            + candidate_processing_ms
                            + planning_elapsed_ms
                        ),
                    )
                )
                sequence += 1
                progress_event = _event(
                    request.query_id,
                    sequence,
                    "round-assessed",
                    (
                        f"第 {round_number} 轮：{len(current_attempts)} 个来源并行完成，"
                        f"保留 {len(retained)} 条候选；"
                        + ("证据已满足。" if sufficient else f"仍缺少：{evidence_gap}")
                    ),
                    subquestion_id=subquestion.subquestion_id,
                    counts={
                        "attempts": len(current_attempts),
                        "retained": len(retained),
                        "round": round_number,
                    },
                    duration_ms=max(
                        0, int((time.perf_counter() - retrieval_started) * 1000)
                    ),
                )
                events.append(progress_event)
                self.store.append_event(run_id, progress_event)
                if sufficient:
                    break
                if follow_up is not None:
                    sequence += 1
                    follow_up_event = _event(
                        request.query_id,
                        sequence,
                        "follow-up-planned",
                        follow_up.summary,
                        status="running",
                        subquestion_id=subquestion.subquestion_id,
                        counts={
                            "clues": len(follow_up.clues),
                            "queries": len(follow_up.query_groups),
                            "sources": len(follow_up.target_sources),
                        },
                        duration_ms=planning_elapsed_ms,
                    )
                    events.append(follow_up_event)
                    self.store.append_event(run_id, follow_up_event)
                    round_subquestion = follow_up.subquestion
                    route_input_evidence_ids = follow_up.evidence_ids
                    continue
                if subquestion.search_strategy == "evidence-linked":
                    break
                if is_contextual_subject_query(round_subquestion, self.missing_information_policy):
                    break
                if can_continue:
                    if contextual is not None:
                        round_subquestion = contextual
                    sequence += 1
                    next_event = _event(
                        request.query_id,
                        sequence,
                        "next-round-planned",
                        "证据尚不充分；下一轮将重新评估全部有权来源，"
                        "优先覆盖未尝试来源。",
                        status="running",
                        subquestion_id=subquestion.subquestion_id,
                    )
                    events.append(next_event)
                    self.store.append_event(run_id, next_event)
            if not sufficient and evidence_gap and evidence_gap != "尚未取得可采用候选":
                evidence_gaps.append(evidence_gap)
            candidates = candidate_stage(
                accumulated=accumulated,
                newly_retrieved=(),
                subquestion=effective_subquestion,
                search_strategy=subquestion.search_strategy,
                latest_news=latest_news,
                include_subject_context=self.missing_information_policy == "ask_for_missing_fact",
            ).retained
            candidates_by_kind[subquestion.kind] = candidates
            candidates_by_goal[subquestion.subquestion_id] = candidates
            shared_candidates.extend(candidates)
            if self.use_native_rounds and not node_held:
                reclaimed = self.store.claim_execution_node(
                    run_id,
                    subquestion.subquestion_id,
                    worker_id=worker_id,
                    lease_seconds=max(1, plan.timeout_ms // 1000 + 1),
                    context=runtime_context,
                )
                if reclaimed is None:
                    raise RuntimeError("native workflow final checkpoint lease failed")
            self.store.finish_execution_node(
                run_id,
                subquestion.subquestion_id,
                worker_id=worker_id,
                context=runtime_context,
                checkpoint_payload=[
                    item.model_dump(mode="json") for item in candidates
                ],
                output_refs=tuple(item.doc_id for item in candidates),
            )
            if subquestion.kind == "person-identity":
                resolved_mention = select_person_mention(candidates, self.directory)
            if (
                total_deadline_exhausted
                or budget_exhausted
                or candidate_budget_exhausted
            ):
                return True
            return False

        def finalize_answer(state: dict) -> AnswerEnvelope:
            nonlocal sequence, rounds, attempts
            stage_timings.extend(
                StageTiming(
                    stage=f"agent-core:main/{item['node']}",
                    total_ms=int(item["elapsed_ms"]),
                )
                for item in state.get("executed_node_timings", ())
                if str(item["node"]).startswith("subquestion_")
            )
            if self.store.cancellation_requested(run_id):
                return self._cancelled_answer(request)

            if (
                total_deadline_exhausted
                or budget_exhausted
                or candidate_budget_exhausted
            ):
                stop_reason = (
                    "total-deadline-exceeded"
                    if total_deadline_exhausted
                    else "provider-budget-exhausted"
                    if budget_exhausted
                    else "candidate-budget-exhausted"
                )
                self.store.terminalize_unfinished_nodes(
                    run_id,
                    runtime_context,
                    status=ExecutionNodeStatus.SKIPPED,
                    reason=stop_reason,
                    exclude_node_ids=frozenset({"answer-synthesis"}),
                )

            synthesis_started = time.perf_counter()
            synthesis_node = self.store.claim_execution_node(
                run_id,
                "answer-synthesis",
                worker_id=worker_id,
                lease_seconds=max(1, plan.timeout_ms // 1000 + 1),
                context=runtime_context,
            )
            if synthesis_node is None:
                raise RuntimeError("answer synthesis node is leased or not ready")
            candidates_by_id = {
                candidate.doc_id: candidate
                for candidates in candidates_by_goal.values()
                for candidate in candidates
            }
            all_candidates = tuple(candidates_by_id.values())
            evidence_by_id: dict[str, EvidenceLink] = {}
            for candidate in all_candidates:
                evidence_by_id[candidate.doc_id] = EvidenceLink(
                    evidence_id=candidate.doc_id,
                    source_kind=candidate.source_kind,
                    connector_id=candidate.provider,
                    title=candidate.title,
                    locator=candidate.locator,
                    snippet=_evidence_snippet(candidate),
                    observed_at=candidate.observed_at,
                    source_version=candidate.source_version or None,
                    content_digest=_public_content_digest(candidate.content_digest),
                )

            decisions = []
            activity_candidates = candidates_by_kind.get("public-activity", ())
            filtered_activity = activity_candidates
            if resolved_mention:
                resolution_started = time.perf_counter()
                resolution_pool = tuple(
                    candidates_by_kind.get("person-identity", ())
                ) + tuple(activity_candidates)
                decision, exact_docs = resolve_person(
                    resolved_mention, resolution_pool, self.directory
                )
                decisions.append(decision)
                if activity_candidates:
                    exact_ids = {item.doc_id for item in exact_docs}
                    filtered_activity = tuple(
                        item for item in activity_candidates if item.doc_id in exact_ids
                    )
                sequence += 1
                resolution_event = _event(
                    request.query_id,
                    sequence,
                    "entity-resolution",
                    "已通过姓名实体、机构与人员目录完成校对；相似姓名记录保持分离。",
                    counts={
                        "candidates": len(decision.candidates),
                        "selected": int(decision.selected_entity is not None),
                    },
                    duration_ms=max(
                        0, int((time.perf_counter() - resolution_started) * 1000)
                    ),
                )
                events.append(resolution_event)
                self.store.append_event(run_id, resolution_event)

            identity_required = any(
                item.kind == "person-identity" for item in plan.subquestions
            )

            graph_identity_sufficient = any(
                candidate.source_kind == "people"
                and any(
                    fact.get("predicate") == "identity"
                    for fact in candidate.attributes.get("claims", ())
                )
                for candidate in all_candidates
            )
            claims: list[Claim] = []
            # Context-only records may support a question to the user, never
            # an unrelated factual answer. Keep original requested pairs.
            requested_pairs: dict[str, set[tuple[str, str]]] = {}
            legacy_ids: set[str] = set()
            for goal in plan.subquestions:
                for item in candidates_by_goal.get(goal.subquestion_id, ()):
                    if not goal.kind.startswith("fact-"):
                        legacy_ids.add(item.doc_id)
                        continue
                    pairs = requested_pairs.setdefault(item.doc_id, set())
                    pairs.update(tuple(x.removeprefix("subject-predicate:").split("|", 1))
                                 for x in goal.entities if x.startswith("subject-predicate:") and "|" in x)
            for candidate in all_candidates:
                if candidate.source_kind in {
                    "news",
                    "calendar",
                } and candidate.attributes.get("activity"):
                    if candidate not in filtered_activity:
                        continue
                for index, fact in enumerate(candidate.attributes.get("claims", ())):
                    predicate = str(fact["predicate"])
                    if (candidate.doc_id in requested_pairs and candidate.doc_id not in legacy_ids
                            and (str(fact.get("subject", "")), predicate)
                            not in requested_pairs[candidate.doc_id]):
                        continue
                    if (
                        identity_required
                        and not resolved_mention
                        and predicate in {"expert_role", "tenure", "public_activity"}
                    ):
                        continue
                    value = fact["value"]
                    if (
                        predicate == "tenure"
                        and fact.get("valid_from")
                        and fact.get("valid_to")
                    ):
                        value = (
                            "在任"
                            if str(fact["valid_from"])
                            <= request.created_at[:10]
                            <= str(fact["valid_to"])
                            else "不在任"
                        )
                    claims.append(
                        Claim(
                            claim_id=f"claim-{candidate.doc_id}-{index + 1}",
                            subject=str(
                                fact.get("subject", resolved_mention or "待确认实体")
                            ),
                            predicate=predicate,
                            value=value,
                            status="confirmed",
                            valid_from=fact.get("valid_from"),
                            valid_to=fact.get("valid_to"),
                            observed_at=candidate.observed_at,
                            evidence_ids=(candidate.doc_id,),
                            derivation_summary=f"从{candidate.source_kind}授权记录的结构化字段形成。",
                            policy_version=DEFAULT_POLICY.version,
                        )
                    )
            evidence_sources = {
                item.evidence_id: item.source_kind for item in evidence_by_id.values()
            }
            resolved_claims, conflicts = resolve_conflicts(
                tuple(claims), evidence_sources
            )
            cross_checks = self._cross_checks(resolved_claims, evidence_sources)
            unresolved_conflicts = tuple(item for item in conflicts if item.needs_input)
            # A related hit is not proof that every requested objective is met.
            # Recheck the retained evidence for every goal, including goals
            # restored from a checkpoint or skipped after a previous goal.
            missing_goals = []
            for subquestion in plan.subquestions:
                goal_sufficient, goal_gap = self._is_sufficient(
                    subquestion, candidates_by_goal.get(subquestion.subquestion_id, ())
                )
                if not goal_sufficient and goal_gap:
                    missing_goals.append(subquestion)
                    if goal_gap == "尚未取得可采用候选":
                        if not resolved_claims:
                            continue
                        goal_gap = f"{subquestion.objective}：尚未取得可采用证据"
                    if goal_gap not in evidence_gaps:
                        evidence_gaps.append(goal_gap)
            gaps: list[str] = []
            identity_candidates_missing = (
                identity_required
                and not resolved_mention
                and not graph_identity_sufficient
                and not candidates_by_kind.get("person-identity")
                and bool(attempts)
                and not unavailable
                and ROUTING_UNAVAILABLE_GAP not in evidence_gaps
            )
            if identity_candidates_missing:
                gaps.append(
                    "本轮有权来源未返回可核验的执行人候选，无需补充问题条件；"
                    "请检查承载流程责任人的来源是否已接入、授权或有相应记录。"
                )
            elif identity_required and not resolved_mention and not graph_identity_sufficient:
                gaps.append("身份只有单一来源或候选冲突，无法完成交叉确认。")
            elif decisions and decisions[0].selected_entity is None:
                gaps.append("无法唯一确认目标人员。")
            gaps.extend(evidence_gaps)
            has_capability_gap = any(
                item.capability == CapabilityType.CAPABILITY_GAP for item in plan.subquestions
            )
            missing_facts = not resolved_claims and ROUTING_UNAVAILABLE_GAP not in evidence_gaps
            if missing_facts and not has_capability_gap and not identity_candidates_missing:
                gaps.append("授权来源中没有形成可采用事实。")
            if unresolved_conflicts:
                status = QueryStatus.NEEDS_INPUT
                gaps.extend(item.needs_input or "" for item in unresolved_conflicts)
            elif gaps or not resolved_claims:
                status = QueryStatus.INSUFFICIENT
            elif any((unavailable, total_deadline_exhausted, budget_exhausted,
                      candidate_budget_exhausted)):
                status = QueryStatus.DEGRADED
            else:
                status = QueryStatus.COMPLETE
            if total_deadline_exhausted:
                gaps.append("查询总时限已用尽，未再启动后续来源或轮次。")
            if budget_exhausted:
                gaps.append("来源调用预算已用尽，未再启动后续来源或轮次。")
            if candidate_budget_exhausted:
                gaps.append("候选数量预算已用尽，未再启动后续来源或轮次。")

            adopted_ids = {
                evidence_id
                for claim in resolved_claims
                for evidence_id in claim.evidence_ids
            }
            answer_materials = self._answer_evidence_materials(
                evidence_by_id,
                adopted_ids,
                runtime_context,
            )

            def remaining_synthesis_ms() -> int:
                return max(0, int((deadline_at - time.perf_counter()) * 1000))

            synthesis_node_ms = None
            if self.use_native_rounds:
                from .openjiuwen_workflow import invoke_guarded_stage

                def synthesize_node(state: dict) -> dict:
                    result = synthesis_stage(
                        synthesizer=self.answer_synthesizer,
                        question=request.question,
                        claims=resolved_claims,
                        evidence=answer_materials,
                        run_id=run_id,
                        locale=request.locale,
                        deadline_ms=remaining_synthesis_ms(),
                        cancel_requested=lambda: self.store.cancellation_requested(
                            run_id
                        ),
                    )
                    return {
                        **state,
                        "summary": result.summary,
                        "evidence_ids": list(result.evidence_ids),
                        "engine": result.engine,
                        "model_receipts": [
                            item.model_dump(mode="json")
                            for item in result.model_receipts
                        ],
                        "degraded": result.degraded,
                    }

                synthesized_state = asyncio.run(
                    invoke_guarded_stage(
                        "answer_synthesis",
                        synthesize_node,
                        {},
                    )
                )
                synthesis_node_ms = synthesized_state["executed_node_timings"][0][
                    "elapsed_ms"
                ]
                synthesis_result = AnswerSynthesisResult(
                    summary=str(synthesized_state["summary"]),
                    evidence_ids=tuple(synthesized_state["evidence_ids"]),
                    engine=str(synthesized_state["engine"]),
                    model_receipts=tuple(
                        ModelInvocationReceipt.model_validate(item)
                        for item in synthesized_state["model_receipts"]
                    ),
                    degraded=bool(synthesized_state["degraded"]),
                )
            else:
                synthesis_result = synthesis_stage(
                    synthesizer=self.answer_synthesizer,
                    question=request.question,
                    claims=resolved_claims,
                    evidence=answer_materials,
                    run_id=run_id,
                    locale=request.locale,
                    deadline_ms=remaining_synthesis_ms(),
                    cancel_requested=lambda: self.store.cancellation_requested(run_id),
                )
            if synthesis_result.model_receipts:
                self.store.record_model_receipts(
                    request,
                    run_id,
                    synthesis_result.model_receipts,
                )
            if synthesis_result.degraded and status == QueryStatus.COMPLETE:
                status = QueryStatus.DEGRADED
                gaps.append("答案综合已降级为授权事实摘要。")
            summary = synthesis_result.summary
            summary_evidence_ids = synthesis_result.evidence_ids
            if status == QueryStatus.INSUFFICIENT and identity_candidates_missing:
                summary = gaps[0]
                summary_evidence_ids = ()
            elif status == QueryStatus.INSUFFICIENT and evidence_gaps:
                if ROUTING_UNAVAILABLE_GAP in evidence_gaps:
                    summary = (
                        "部分目标未能选源，不能将本次结果视为查无资料；请稍后重试。"
                        if resolved_claims else ROUTING_UNAVAILABLE_GAP
                    )
                else:
                    missing = "、".join(
                        item.rstrip("。") for item in dict.fromkeys(evidence_gaps)
                    )
                    summary = (
                        f"已查到相关来源信息，但仍缺少{missing}，暂不能据此回答原问题。"
                        if resolved_claims
                        else f"{missing}。"
                    )
                summary_evidence_ids = ()
            clarification = missing_fact_question(
                policy=self.missing_information_policy,
                status=status,
                question=request.question,
                missing_goals=tuple(missing_goals),
                candidates=all_candidates,
                blocked=bool(
                    unavailable or total_deadline_exhausted or budget_exhausted
                    or remaining_synthesis_ms() <= 0
                    or candidate_budget_exhausted or identity_required
                    or ROUTING_UNAVAILABLE_GAP in evidence_gaps
                    or any(item.status not in {"complete", "success", "ok"} for item in attempts)
                    or any(item.capability == CapabilityType.CAPABILITY_GAP for item in plan.subquestions)
                ),
            )
            if clarification is not None:
                status = QueryStatus.NEEDS_INPUT
                summary = clarification
            proposal_items = []
            for item in plan.subquestions:
                if item.capability.value != "controlled-action":
                    continue
                for tool in item.tools:
                    evidence_ids = set()
                    for claim in resolved_claims:
                        evidence_ids.update(claim.evidence_ids)
                    proposal_items.append(ControlledActionProposal(
                        proposal_id=f"proposal-{run_id}-{item.subquestion_id}-{tool}",
                        run_id=run_id,
                        subquestion_id=item.subquestion_id,
                        tool_kind=tool,
                        summary=item.objective,
                        risk=item.action_risk,
                        evidence_ids=tuple(sorted(evidence_ids)),
                    ))
            action_proposals = tuple(proposal_items)
            if action_proposals:
                status = QueryStatus.NEEDS_INPUT
                summary = (
                    "已形成受控动作建议；需经当前身份授权与人工确认后，"
                    "才能移交既有幂等执行链。"
                )
                summary_evidence_ids = tuple(sorted(adopted_ids))
            adjusted_rounds = []
            for round_item in rounds:
                adjusted_previews = tuple(
                    preview.model_copy(
                        update={
                            "status": (
                                "used-in-answer-and-follow-up"
                                if preview.status == "used-for-follow-up"
                                else "used-in-answer"
                            ),
                            "reason": (
                                "既作为最终答案证据，也用于提取下一轮检索线索"
                                if preview.status == "used-for-follow-up"
                                else "作为最终答案的来源证据"
                            ),
                        }
                    )
                    if preview.evidence_id in adopted_ids
                    else preview
                    for preview in round_item.candidate_previews
                )
                adjusted_rounds.append(
                    round_item.model_copy(
                        update={"candidate_previews": adjusted_previews}
                    )
                )
            rounds = adjusted_rounds
            previews_by_round = {
                item.round_id: item.candidate_previews for item in rounds
            }
            adjusted_attempts = []
            for attempt in attempts:
                adopted = sum(
                    preview.status
                    in {
                        "used-in-answer",
                        "used-in-answer-and-follow-up",
                    }
                    and preview.source_kind == attempt.source_kind
                    for preview in previews_by_round.get(attempt.round_id, ())
                )
                adopted = min(attempt.accounting.fused, adopted)
                adjusted_attempts.append(
                    attempt.model_copy(
                        update={
                            "accounting": attempt.accounting.model_copy(
                                update={"adopted": adopted}
                            )
                        }
                    )
                )
            attempts = adjusted_attempts
            sequence += 1
            final_event = _event(
                request.query_id,
                sequence,
                "answer",
                f"查询完成：{len(resolved_claims)} 项事实、{len(conflicts)} 组冲突、{len(gaps)} 个缺口。",
                status=status,
                counts={
                    "claims": len(resolved_claims),
                    "conflicts": len(conflicts),
                    "gaps": len(gaps),
                },
                duration_ms=max(
                    0, int((time.perf_counter() - synthesis_started) * 1000)
                ),
            )
            events.append(final_event)
            self.store.append_event(run_id, final_event)
            execution_elapsed_ms = max(0, int((time.perf_counter() - started) * 1000))
            elapsed_ms = max(
                execution_elapsed_ms + compiler_ms,
                int(
                    (
                        datetime.now(timezone.utc)
                        - datetime.fromisoformat(initial.created_at)
                    ).total_seconds()
                    * 1000
                ),
            )
            synthesis_elapsed_ms = max(
                0, int((time.perf_counter() - synthesis_started) * 1000)
            )
            synthesis_model_ms = sum(
                item.total_ms for item in synthesis_result.model_receipts
            )
            stage_timings.append(
                StageTiming(
                    stage="answer-synthesis",
                    model_ms=synthesis_model_ms,
                    candidate_processing_ms=max(
                        0, synthesis_elapsed_ms - synthesis_model_ms
                    ),
                    total_ms=synthesis_elapsed_ms,
                )
            )
            if synthesis_node_ms is not None:
                stage_timings.append(
                    StageTiming(
                        stage="agent-core:answer-synthesis",
                        total_ms=synthesis_node_ms,
                    )
                )
            stage_timings.append(
                StageTiming(stage="deep-search-total", total_ms=elapsed_ms)
            )
            self.store.finish_execution_node(
                run_id,
                "answer-synthesis",
                worker_id=worker_id,
                context=runtime_context,
                output_refs=tuple(claim.claim_id for claim in resolved_claims),
            )
            persisted_nodes = self.store.list_execution_nodes(run_id, runtime_context)
            answer = AnswerEnvelope(
                query_id=request.query_id,
                run_id=run_id,
                status=status,
                question=request.question,
                summary=summary,
                personal_interpretation=initial.personal_interpretation,
                summary_evidence_ids=summary_evidence_ids,
                plan=plan,
                attempts=tuple(attempts),
                route_receipts=tuple(route_receipts),
                rounds=tuple(rounds),
                entity_decisions=tuple(decisions),
                claims=resolved_claims,
                conflicts=conflicts,
                cross_checks=cross_checks,
                gaps=tuple(item for item in gaps if item),
                unavailable_capabilities=tuple(sorted(unavailable)),
                evidence=tuple(evidence_by_id.values()),
                events=tuple(events),
                versions={
                    **initial.versions,
                    "query_profile": request.profile_version,
                    "problem_compiler": plan.compiler_engine,
                    "plan_policy_gate": plan.policy_gate_version,
                    "resolver": "person-ner-directory-v1",
                    "authority_policy": DEFAULT_POLICY.version,
                    "index": "reference-index-v1",
                    "capability_router": (
                        route_receipts[0].selection_engine
                        if route_receipts
                        else "deterministic-capability-router"
                    ),
                    "reranker": next(
                        (
                            item.reranker_model
                            for item in route_receipts
                            if item.reranker_model
                        ),
                        "none",
                    ),
                    "evidence_gap_planner": next(
                        (
                            item.planning_engine
                            for item in rounds
                            if item.planning_engine != "none"
                        ),
                        str(
                            getattr(
                                self.gap_planner,
                                "engine",
                                type(self.gap_planner).__name__,
                            )
                        ),
                    ),
                    "answer_synthesizer": synthesis_result.engine,
                },
                budget=BudgetReceipt(
                    provider_calls=provider_calls,
                    recalled_candidates=recalled_candidates,
                    elapsed_ms=elapsed_ms,
                    limit_provider_calls=plan.provider_budget,
                    limit_candidates=plan.max_candidates,
                    rounds_used=max((item.round_number for item in rounds), default=1),
                    limit_rounds=plan.max_rounds,
                    stop_reason=(
                        "total-deadline-exceeded"
                        if total_deadline_exhausted
                        else "needs-input"
                        if status == QueryStatus.NEEDS_INPUT
                        else "budget-exhausted"
                        if budget_exhausted
                        else "candidate-budget-exhausted"
                        if candidate_budget_exhausted
                        else "evidence-sufficient"
                        if status == QueryStatus.COMPLETE
                        else "routing-unavailable"
                        if ROUTING_UNAVAILABLE_GAP in evidence_gaps
                        else "evidence-insufficient"
                    ),
                ),
                capability_assessments=initial.capability_assessments,
                model_receipts=self.store.list_model_receipts(run_id, runtime_context),
                execution_nodes=persisted_nodes,
                stage_timings=tuple(stage_timings),
                gap_decisions=tuple(gap_decisions),
                action_proposals=action_proposals,
                completed_at=utc_now(),
            )
            if self.store.update_answer(answer):
                return answer
            return self._cancelled_answer(request)

        ordered_subquestions = execution_order(plan)
        if self.use_native_rounds:
            from .openjiuwen_workflow import invoke_query_main_chain

            return asyncio.run(
                invoke_query_main_chain(
                    ordered_subquestions,
                    execute_subquestion,
                    finalize_answer,
                    run_id=run_id,
                )
            )
        for subquestion in ordered_subquestions:
            if execute_subquestion(subquestion):
                break
        return finalize_answer({})

    @staticmethod
    def _is_sufficient(
        subquestion: SubQuestion, candidates: tuple[SearchCandidate, ...]
    ) -> tuple[bool, str | None]:
        if not candidates:
            return False, "尚未取得可采用候选"
        named_subjects = tuple(
            value.removeprefix("subject:")
            for value in subquestion.entities
            if value.startswith("subject:")
        )
        claims = tuple(
            {**claim, "predicate": (
                "policy_identity" if claim.get("predicate") == "policy_name" and (
                    named_subjects or (
                        subquestion.search_strategy == "evidence-linked"
                        and subquestion.query_groups
                    )
                )
                else claim.get("predicate")
            )}
            for item in candidates
            for claim in item.attributes.get("claims", ())
        )
        claim_subjects = {str(claim.get("subject", "")) for claim in claims}
        required_predicates = tuple(getattr(subquestion, "required_predicates", ()))
        subject_predicates = tuple(
            tuple(value.removeprefix("subject-predicate:").split("|", 1))
            for value in subquestion.entities
            if value.startswith("subject-predicate:") and "|" in value
        )
        labels = {
            "policy_identity": "适用制度",
            "service_hours": "营业时间",
            "booking_method": "会议室预约方式",
            "menu_items": "当天食堂菜品",
            "sharing_requirement": "材料对外共享要求",
            "effective_date": "正式生效日期",
            "remediation_status": "个人整改待办状态",
            "meeting_room_availability": "指定时间范围内的会议室实时空闲记录",
            "canteen_consumption_plan": "可执行的食堂消费清单及推送能力",
        }
        for subject in named_subjects:
            if subject not in claim_subjects:
                return False, f"“{subject}”的对应来源事实"
        if subject_predicates:
            paired_subjects = {subject for subject, _ in subject_predicates}
            for subject in named_subjects:
                if subject not in paired_subjects:
                    return False, f"“{subject}”与所需事实的对应关系"
        # Explicit request-grounded pairs take precedence. Older plans without
        # pair markers fail closed by binding every required fact to the named
        # subject, rather than accepting a fact from a different object.
        pairs_to_check = subject_predicates or tuple(
            (subject, predicate)
            for subject in named_subjects
            for predicate in required_predicates
        )
        for subject, predicate in pairs_to_check:
            if subject not in named_subjects or predicate not in required_predicates:
                return False, "指定对象与所需事实的对应关系"
            if not any(
                str(claim.get("subject", "")) == subject
                and claim.get("predicate") == predicate
                for claim in claims
            ):
                return False, f"“{subject}”的{labels.get(predicate, predicate)}"
        if required_predicates:
            present = {
                str(claim.get("predicate"))
                for claim in claims
                if claim.get("predicate")
            }
            missing = tuple(
                predicate
                for predicate in required_predicates
                if predicate not in present
            )
            if missing:
                return False, "、".join(labels.get(item, item) for item in missing)
        kind = str(getattr(subquestion, "kind", ""))
        if kind == "person-identity":
            source_kinds = {item.source_kind for item in candidates}
            graph_identity = any(
                item.source_kind == "people"
                and any(
                    claim.get("predicate") == "identity"
                    for claim in item.attributes.get("claims", ())
                )
                for item in candidates
            )
            if not graph_identity and len(source_kinds) < 2:
                return False, "身份缺少第二个独立来源"
        if kind == "tenure" and not any(
            claim.get("predicate") == "tenure"
            for item in candidates
            for claim in item.attributes.get("claims", ())
        ):
            return False, "缺少权威任期起止日期"
        return True, None

    @staticmethod
    def _cross_checks(
        claims: tuple[Claim, ...], evidence_sources: dict[str, str]
    ) -> tuple[CrossCheck, ...]:
        checks: list[CrossCheck] = []
        for claim in claims:
            sources = tuple(
                sorted(
                    {
                        evidence_sources[evidence_id]
                        for evidence_id in claim.evidence_ids
                        if evidence_id in evidence_sources
                    }
                )
            )
            checks.append(
                CrossCheck(
                    check_id=f"cross-{claim.claim_id}",
                    subject=claim.subject,
                    predicate=claim.predicate,
                    status="corroborated" if len(sources) > 1 else "single-source",
                    source_kinds=sources,
                    evidence_ids=claim.evidence_ids,
                    summary=(
                        f"由 {len(sources)} 个独立来源交叉支持。"
                        if len(sources) > 1
                        else "当前为单一来源事实，报告中保留来源标识。"
                    ),
                )
            )
        return tuple(checks)

    def decide_conflict(
        self,
        run_id: str,
        conflict_id: str,
        *,
        decision_key: str,
        choice: str,
        selected_claim_id: str | None,
        context: AccessContext,
    ) -> ConflictDecision:
        if choice not in {"adopt", "preserve", "terminate"}:
            raise ValueError("unsupported conflict decision")
        decision, created = self.store.save_conflict_decision(
            run_id,
            conflict_id,
            decision_key,
            choice,
            selected_claim_id,
            context,
        )
        return decision if created else decision.model_copy(update={"replayed": True})


def _default_capability(source_kind: str) -> SourceCapability:
    descriptions = {
        "people": (
            "人员知识图谱",
            "正式员工、机构与岗位",
            "knowledge-graph",
            ("graph", "structured"),
            "authoritative",
        ),
        "news": (
            "网讯",
            "行内新闻、任命与公开活动",
            "database-inverted-index",
            ("keyword", "metadata"),
            "supporting",
        ),
        "logistics": (
            "后勤公众号",
            "食堂、园区、班车与会议室服务",
            "database-inverted-index",
            ("keyword",),
            "supporting",
        ),
        "wiki": (
            "研发准则 Wiki",
            "研发规范、代码准则与上线实践",
            "llm-wiki",
            ("keyword", "semantic"),
            "expert",
        ),
        "document": (
            "制度与专业知识 RAG",
            "制度、专业知识、合规与安全要求",
            "hybrid-rag",
            ("keyword", "vector", "metadata"),
            "authoritative",
        ),
        "calendar": (
            "个人日程",
            "当前用户有权查看的会议与时间安排",
            "structured-api",
            ("structured", "time-range"),
            "authoritative",
        ),
        "todo": (
            "个人待办",
            "当前用户自己的待办、期限与状态",
            "structured-api",
            ("structured", "status"),
            "authoritative",
        ),
        "mail": (
            "个人邮件",
            "当前用户有权查看的邮件、通知与会议纪要",
            "mail-fulltext",
            ("keyword", "metadata"),
            "supporting",
        ),
    }
    title, scope, governance, modes, authority = descriptions.get(
        source_kind,
        (
            source_kind,
            f"authorized {source_kind} data",
            "source-owned",
            ("keyword",),
            "supporting",
        ),
    )
    return SourceCapability(
        connector_id=f"{source_kind}-reference",
        source_kind=source_kind,
        business_description=title,
        data_scope=scope,
        governance_mode=governance,
        retrieval_modes=modes,
        authority_tier=authority,
        freshness_semantics="fixture-observed",
        authorization_mode="source-enforced",
        connection_level=QueryConnectionLevel.REFERENCE,
    )


def _source_candidate(data: dict, capability: SourceCapability) -> SourceQueryCandidate:
    locator = str(data.get("locator", f"{capability.source_kind}/{data['doc_id']}"))
    content_digest = (
        data.get("content_digest")
        or hashlib.sha256(
            f"{data.get('title', '')}|{data.get('summary', '')}".encode("utf-8")
        ).hexdigest()
    )
    return SourceQueryCandidate(
        candidate_id=stable_id("candidate", capability.connector_id, data["doc_id"]),
        doc_id=data["doc_id"],
        connector_id=capability.connector_id,
        source_kind=capability.source_kind,
        title=data.get("title", ""),
        summary=data.get("summary", ""),
        locator=EvidenceLocator(
            source_system=capability.source_kind,
            record_id=data["doc_id"],
            location=locator,
            source_version=data.get("source_version", capability.schema_version),
        ),
        source_version=data.get("source_version", capability.schema_version),
        score=float(data.get("score", 0.0)),
        observed_at=data.get("observed_at"),
        valid_from=data.get("valid_from"),
        valid_to=data.get("valid_to"),
        content_digest=content_digest,
        entities=tuple(data.get("entities", ())),
        attributes=data.get("attributes", {}),
    )


_REFERENCE_DATASET_PROFILES = {
    "people": ("人员/组织节点记录", ("姓名", "员工号", "岗位", "机构", "人员关系")),
    "news": ("网讯文章", ("标题", "摘要", "发布日期", "人物/机构", "DocID")),
    "document": (
        "制度与专业知识文档",
        ("标题", "条款", "发布日期", "有效期", "来源定位"),
    ),
    "calendar": ("日程事件", ("主题", "起止时间", "参与人", "状态", "来源定位")),
    "todo": ("待办事项", ("标题", "责任人", "截止时间", "状态", "来源事项")),
    "mail": ("邮件/附件记录", ("主题", "发件人", "时间", "正文/附件", "会话标识")),
    "logistics": ("服务信息记录", ("服务名称", "地点", "服务时间", "规则", "发布日期")),
    "wiki": ("Wiki 文档/章节", ("标题", "章节", "版本", "发布日期", "适用范围")),
}


def _reference_dataset_metadata(
    capability: SourceCapability,
    records: list[dict],
) -> SourceDatasetMetadata:
    active = [item["candidate"] for item in records if not item.get("withdrawn", False)]
    observed = sorted(
        str(item["observed_at"]) for item in active if item.get("observed_at")
    )
    record_unit, primary_fields = _REFERENCE_DATASET_PROFILES.get(
        capability.source_kind,
        ("来源记录", ("标题", "摘要", "观察时间", "来源定位")),
    )
    return SourceDatasetMetadata(
        snapshot_record_count=len(active),
        record_unit=record_unit,
        primary_fields=primary_fields,
        time_coverage_start=observed[0] if observed else None,
        time_coverage_end=observed[-1] if observed else None,
        update_cadence="REFERENCE 快照随样例版本更新",
        snapshot_version=capability.index_version,
        count_semantics="reference-snapshot-records",
    )


def build_reference_query_service(
    data_dir: str | Path,
    fixture_path: str | Path,
    *,
    ranker: CapabilityRanker | None = None,
    compiler: ProblemCompiler | None = None,
    gap_planner: EvidenceGapPlanner | None = None,
    answer_synthesizer: AnswerSynthesizer | None = None,
    routing_policy: RoutingPolicy | None = None,
    business_rules: BusinessSourceRules | None = None,
    routing_policy_resolver: RoutingPolicyResolver | None = None,
) -> QueryService:
    payload = json.loads(Path(fixture_path).read_text(encoding="utf-8"))
    if not isinstance(payload, dict) or not isinstance(payload.get("sources"), dict):
        raise ValueError("reference query fixture requires a sources object")
    if payload.get("schema_version") not in (None, "reference-query-fixture-v1"):
        raise ValueError("unsupported reference query fixture schema version")
    availability = payload.get("capabilities", {})
    if (
        not isinstance(availability, dict)
        or not set(availability) <= set(payload["sources"])
        or any(not isinstance(value, bool) for value in availability.values())
    ):
        raise ValueError(
            "reference capability availability must use source-kind booleans"
        )
    catalog_entries = payload.get("source_catalog")
    if catalog_entries is None:
        catalog_path = (
            Path(__file__).parents[1] / "webui" / "data" / "source_catalog.json"
        )
        catalog_entries = json.loads(catalog_path.read_text(encoding="utf-8"))[
            "capabilities"
        ]
    if not isinstance(catalog_entries, list):
        raise ValueError("reference source catalog must be a list")
    providers = []
    catalog = {
        item["source_kind"]: SourceCapability.model_validate(item)
        for item in catalog_entries
    }
    if len(catalog) != len(catalog_entries):
        raise ValueError("reference source catalog contains duplicate source kinds")
    if payload.get("source_catalog") is None and not set(payload["sources"]) <= set(
        catalog
    ):
        raise ValueError(
            "reference fixture contains a source absent from the canonical catalog"
        )
    all_identifiers: set[str] = set()
    for source_kind, records in payload["sources"].items():
        if not isinstance(records, list):
            raise ValueError(
                f"reference source {source_kind} must contain a record list"
            )
        for item in records:
            if not isinstance(item, dict) or not isinstance(
                item.get("candidate"), dict
            ):
                raise ValueError(
                    f"reference source {source_kind} has an invalid record"
                )
            candidate = item["candidate"]
            if (
                not isinstance(candidate.get("doc_id"), str)
                or not candidate["doc_id"].strip()
            ):
                raise ValueError(
                    f"reference source {source_kind} requires a nonempty doc_id"
                )
            score = candidate.get("score", 0.0)
            if (
                isinstance(score, bool)
                or not isinstance(score, (int, float))
                or not 0 <= score <= 1
            ):
                raise ValueError(f"reference source {source_kind} has an invalid score")
            attributes = candidate.get("attributes", {})
            if not isinstance(attributes, dict):
                raise ValueError(
                    f"reference source {source_kind} has invalid attributes"
                )
            for field in ("search_terms", "required_query_terms"):
                terms = attributes.get(field, ())
                if not isinstance(terms, (list, tuple)) or any(
                    not isinstance(term, str) or not term.strip() for term in terms
                ):
                    raise ValueError(
                        f"reference source {source_kind} has invalid {field.replace('_', ' ')}"
                    )
            if not isinstance(item.get("withdrawn", False), bool):
                raise ValueError(
                    f"reference source {source_kind} has an invalid withdrawn flag"
                )
            for key, default in (
                ("principals", ["*"]),
                ("purposes", ["task-discovery"]),
                ("tenants", ["*"]),
            ):
                values = item.get(key, default)
                invalid = not isinstance(values, list) or not values
                if not invalid:
                    invalid = any(not isinstance(value, str) or not value.strip() for value in values)
                if not invalid:
                    invalid = len(values) != len(set(values))
                if invalid:
                    raise ValueError(f"reference source {source_kind} has invalid {key}")
        identifiers = [str(item["candidate"]["doc_id"]) for item in records]
        if len(identifiers) != len(set(identifiers)):
            raise ValueError(
                f"reference source {source_kind} contains duplicate doc_id"
            )
        if all_identifiers.intersection(identifiers):
            raise ValueError(
                "reference fixture contains a cross-source duplicate doc_id"
            )
        all_identifiers.update(identifiers)
        if any(
            item["candidate"].get("source_kind", source_kind) != source_kind
            for item in records
        ):
            raise ValueError(
                f"reference source {source_kind} contains a mismatched source_kind"
            )
        base_capability = catalog.get(source_kind) or _default_capability(source_kind)
        capability = base_capability.model_copy(
            update={
                "supported_filter_keys": (
                    NEWS_FILTER_KEYS
                    if source_kind == "news"
                    else base_capability.supported_filter_keys
                ),
                "supported_sort_modes": (
                    ("published_at_desc",)
                    if source_kind == "news"
                    else base_capability.supported_sort_modes
                ),
                "dataset_metadata": _reference_dataset_metadata(
                    base_capability,
                    records,
                ),
            }
        )
        adapter = ReferenceSourceQueryAdapter(
            capability,
            tuple(
                ReferenceSourceRecord(
                    candidate=_source_candidate(item["candidate"], capability),
                    principals=tuple(item.get("principals", ("*",))),
                    purposes=tuple(item.get("purposes", ("task-discovery",))),
                    tenants=tuple(item.get("tenants", ("*",))),
                    withdrawn=bool(item.get("withdrawn", False)),
                )
                for item in records
            ),
            available=availability.get(source_kind, True),
        )
        providers.append(SourcePortProvider(adapter))
    return QueryService(
        QueryRunStore(Path(data_dir) / "queries.sqlite3"),
        ProviderRegistry(tuple(providers)),
        directory=payload.get("directory", {}),
        router=DeterministicCapabilityRouter(
            ranker=ranker, policy=routing_policy, business_rules=business_rules
        ),
        gap_planner=gap_planner,
        compiler=compiler,
        answer_synthesizer=answer_synthesizer,
        routing_policy_resolver=routing_policy_resolver,
    )
