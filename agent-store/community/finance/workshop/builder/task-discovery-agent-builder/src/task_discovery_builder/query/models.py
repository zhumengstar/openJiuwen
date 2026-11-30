"""Versioned public models for ``query-evidence-result-v1``."""

from __future__ import annotations

from datetime import datetime, timezone
from enum import StrEnum
from typing import Any

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    field_validator,
    model_serializer,
    model_validator,
)

from task_discovery_builder.routing_policy import RoundRoutingContext
from task_discovery_builder.source.models import RetrievalStageReceipt


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class QueryStatus(StrEnum):
    RUNNING = "running"
    COMPLETE = "complete"
    DEGRADED = "degraded"
    INSUFFICIENT = "insufficient"
    NEEDS_INPUT = "needs-input"
    FAILED = "failed"
    CANCELLED = "cancelled"


class CapabilityType(StrEnum):
    """Stable capability classes understood by the production harness."""

    INFORMATION_RETRIEVAL = "information-retrieval"
    CONTENT_PROCESSING = "content-processing"
    PERSONAL_WORK = "personal-work"
    CONTROLLED_ACTION = "controlled-action"
    CAPABILITY_GAP = "capability-gap"


class CapabilityAssessment(StrictModel):
    assessment_id: str
    capability: CapabilityType
    confidence: float = Field(ge=0.0, le=1.0)
    rationale: str
    engine: str
    model_receipt_id: str | None = None


class ModelInvocationStatus(StrEnum):
    COMPLETE = "complete"
    INVALID_OUTPUT = "invalid-output"
    TIMEOUT = "timeout"
    RATE_LIMITED = "rate-limited"
    UNAVAILABLE = "unavailable"
    DENIED = "denied"
    CANCELLED = "cancelled"


class ModelInvocationReceipt(StrictModel):
    receipt_id: str
    invocation_id: str
    run_id: str
    node_id: str
    task_kind: str
    provider: str
    model: str
    prompt_version: str
    schema_version: str
    connection_level: str
    status: ModelInvocationStatus
    attempt: int = Field(default=1, ge=1)
    queue_ms: int = Field(default=0, ge=0)
    network_ms: int = Field(default=0, ge=0)
    total_ms: int = Field(default=0, ge=0)
    input_tokens: int | None = Field(default=None, ge=0)
    output_tokens: int | None = Field(default=None, ge=0)
    cached_tokens: int | None = Field(default=None, ge=0)
    cost: float | None = Field(default=None, ge=0.0)
    retry_count: int = Field(default=0, ge=0)
    reason_code: str = "ok"


class StageTiming(StrictModel):
    stage: str
    queue_ms: int = Field(default=0, ge=0)
    model_ms: int = Field(default=0, ge=0)
    provider_ms: int = Field(default=0, ge=0)
    candidate_processing_ms: int = Field(default=0, ge=0)
    evidence_judge_ms: int = Field(default=0, ge=0)
    human_wait_ms: int = Field(default=0, ge=0)
    total_ms: int = Field(default=0, ge=0)
    started_at: str | None = None
    completed_at: str | None = None


class ExecutionNodeStatus(StrEnum):
    PENDING = "pending"
    RUNNING = "running"
    CHECKPOINTED = "checkpointed"
    COMPLETE = "complete"
    SKIPPED = "skipped"
    FAILED = "failed"
    CANCELLED = "cancelled"


class EvidenceGapAction(StrEnum):
    STOP = "stop"
    CLARIFY = "clarify"
    CONTINUE = "continue"


class EvidenceGapDecision(StrictModel):
    decision_id: str
    run_id: str
    subquestion_id: str
    round_id: str
    action: EvidenceGapAction
    missing_predicates: tuple[str, ...] = ()
    input_evidence_ids: tuple[str, ...] = ()
    target_sources: tuple[str, ...] = ()
    query_groups: tuple[str, ...] = ()
    summary: str
    engine: str
    model_receipt_id: str | None = None
    proposal_status: str = "not-applicable"


class ControlledActionProposal(StrictModel):
    proposal_id: str
    run_id: str
    subquestion_id: str
    tool_kind: str
    summary: str
    risk: str
    evidence_ids: tuple[str, ...] = ()
    requires_confirmation: bool = True
    confirmation_contract: str = "controlled-action-execution-v1"


class ExecutionNode(StrictModel):
    node_id: str
    run_id: str
    node_kind: str
    status: ExecutionNodeStatus = ExecutionNodeStatus.PENDING
    depends_on: tuple[str, ...] = ()
    attempt: int = Field(default=0, ge=0)
    lease_owner: str | None = None
    lease_expires_at: str | None = None
    checkpoint_digest: str | None = None
    input_refs: tuple[str, ...] = ()
    output_refs: tuple[str, ...] = ()
    started_at: str | None = None
    completed_at: str | None = None
    timing: StageTiming | None = None


class PersonalTermChoice(StrictModel):
    clarification_run_id: str
    term: str
    person_id: str


class PersonalTermCandidate(StrictModel):
    person_id: str
    label: str


class PersonalTermInterpretation(StrictModel):
    status: str
    term: str
    scope: str
    label: str | None = None
    person_id: str | None = None
    candidates: tuple[PersonalTermCandidate, ...] = ()
    reason: str | None = None


class QueryRequest(StrictModel):
    query_id: str
    idempotency_key: str = Field(min_length=3, max_length=128)
    question: str = Field(max_length=4000)
    tenant_id: str
    principal_id: str
    purpose: str
    scopes: tuple[str, ...]
    policy_version: str = "query-policy-v1"
    locale: str = "zh-CN"
    timezone: str = "Asia/Shanghai"
    time_range: tuple[str, str] | None = None
    included_source_kinds: tuple[str, ...] | None = Field(
        default=None,
        min_length=1,
        max_length=64,
    )
    profile_id: str = "trustworthy-work-search"
    profile_version: str = "1.0.0"
    personal_scope: str = "general"
    personal_choice: PersonalTermChoice | None = None
    created_at: str = Field(default_factory=utc_now)
    ingress_started_at: str | None = None

    @field_validator("included_source_kinds", mode="before")
    @classmethod
    def normalize_included_source_kinds(
        cls, value: tuple[str, ...] | list[str] | None
    ) -> tuple[str, ...] | None:
        if value is None:
            return None
        normalized = tuple(
            sorted({str(item).strip() for item in value if str(item).strip()})
        )
        if not normalized:
            raise ValueError("at least one source kind must be included")
        return normalized


class SubQuestion(StrictModel):
    subquestion_id: str
    objective: str
    kind: str
    keywords: tuple[str, ...]
    allowed_sources: tuple[str, ...]
    completion_criteria: str
    depends_on: tuple[str, ...] = ()
    search_strategy: str = "direct"
    query_groups: tuple[str, ...] = ()
    required_predicates: tuple[str, ...] = ()
    capability: CapabilityType = CapabilityType.INFORMATION_RETRIEVAL
    expected_result: str = ""
    entities: tuple[str, ...] = ()
    time_constraints: tuple[str, ...] = ()
    tools: tuple[str, ...] = ()
    action_risk: str = "none"
    source_rationale: dict[str, str] = Field(default_factory=dict)


class QueryPlan(StrictModel):
    plan_id: str
    version: str = "query-plan-v1"
    subquestions: tuple[SubQuestion, ...]
    max_candidates: int = Field(default=120, ge=1, le=1000)
    timeout_ms: int = Field(default=15000, ge=100, le=120000)
    provider_budget: int = Field(default=24, ge=1, le=100)
    max_rounds: int = Field(default=2, ge=1, le=5)
    per_attempt_timeout_ms: int = Field(default=3000, ge=500, le=30000)
    compiler_engine: str = "deterministic-problem-compiler-v2"
    policy_gate_version: str = "plan-policy-gate-v1"
    capability_assessments: tuple[CapabilityAssessment, ...] = ()

    @model_validator(mode="after")
    def validate_dag(self) -> "QueryPlan":
        identifiers = {item.subquestion_id for item in self.subquestions}
        if len(identifiers) != len(self.subquestions):
            raise ValueError("subquestion ids must be unique")
        incoming = {item.subquestion_id: set(item.depends_on) for item in self.subquestions}
        if any(not deps <= identifiers for deps in incoming.values()):
            raise ValueError("unknown subquestion dependency")
        ready = [node for node, deps in incoming.items() if not deps]
        visited: set[str] = set()
        while ready:
            node = ready.pop()
            if node in visited:
                continue
            visited.add(node)
            for other, deps in incoming.items():
                if node in deps and deps <= visited:
                    ready.append(other)
        if visited != identifiers:
            raise ValueError("query plan must be acyclic")
        if len(self.subquestions) > self.provider_budget:
            raise ValueError("query plan exceeds provider budget")
        return self


class CandidateAccounting(StrictModel):
    authorized_recalled: int = 0
    docid_unique: int = 0
    near_duplicate_unique: int = 0
    relevance_retained: int = 0
    fused: int = 0
    adopted: int = 0

    @model_validator(mode="after")
    def validate_funnel(self) -> "CandidateAccounting":
        values = [
            self.authorized_recalled,
            self.docid_unique,
            self.near_duplicate_unique,
            self.relevance_retained,
            self.fused,
            self.adopted,
        ]
        if any(current < following for current, following in zip(values, values[1:])):
            raise ValueError("candidate accounting must be monotonic")
        return self


class SearchCandidate(StrictModel):
    doc_id: str
    provider: str
    source_kind: str
    connector_id: str | None = None
    title: str
    summary: str
    locator: str
    score: float = 0.0
    observed_at: str | None = None
    valid_from: str | None = None
    valid_to: str | None = None
    source_version: str = "reference-source-v1"
    content_digest: str = ""
    entities: tuple[str, ...] = ()
    attributes: dict[str, Any] = Field(default_factory=dict)


class RoundCandidatePreview(StrictModel):
    """Authorized, bounded candidate projection retained for round explainability."""

    evidence_id: str
    source_kind: str
    connector_id: str
    title: str
    snippet: str
    locator: str
    source_version: str | None = None
    content_digest: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")
    status: str
    reason: str

    @model_serializer(mode="wrap")
    def omit_unknown_identity(self, handler):
        data = handler(self)
        if self.source_version is None:
            data.pop("source_version", None)
        if self.content_digest is None:
            data.pop("content_digest", None)
        return data


class SearchAttempt(StrictModel):
    attempt_id: str
    subquestion_id: str
    provider: str
    query_groups: tuple[str, ...]
    status: str
    accounting: CandidateAccounting
    elapsed_ms: int = 0
    capability_note: str | None = None
    round_id: str = "round-1"
    source_kind: str = ""
    connector_id: str = ""
    receipt_id: str | None = None
    connection_level: str = "reference"
    reason_code: str = "ok"
    retrieval_stages: tuple[RetrievalStageReceipt, ...] = ()


class SourceSelection(StrictModel):
    connector_id: str
    source_kind: str
    score: float
    reason: str
    required: bool = False


class SourceRouteEvaluation(StrictModel):
    connector_id: str
    source_kind: str
    model_score: float = 0.0
    score: float = 0.0
    selected: bool = False
    reason: str
    required: bool = False
    planned: bool = False
    attempted_before: bool = False
    policy_action: str | None = None
    policy_reason_code: str | None = None
    policy_rule_ids: tuple[str, ...] = ()


class RouteReceipt(StrictModel):
    route_id: str
    subquestion_id: str
    round_id: str
    selected: tuple[SourceSelection, ...]
    evaluated: tuple[SourceRouteEvaluation, ...] = ()
    evaluated_count: int = 0
    eligible_count: int
    selection_threshold: float = 0.0
    fallback: str = "none"
    summary: str
    selection_engine: str = "deterministic-capability-router"
    reranker_model: str | None = None
    rerank_elapsed_ms: int = 0
    routing_elapsed_ms: int = 0
    model_status: str = "not-configured"
    policy_version: str = "routing-policy-v1"
    routing_query: str = ""
    input_evidence_ids: tuple[str, ...] = ()
    business_rule_id: str | None = None
    business_rules_version: str | None = None
    business_policy_id: str | None = None
    business_policy_version: str | None = None
    business_policy_digest: str | None = None
    routing_context: RoundRoutingContext | None = None


class QueryRound(StrictModel):
    round_id: str
    round_number: int
    subquestion_id: str
    status: str
    selected_sources: tuple[str, ...]
    attempt_ids: tuple[str, ...]
    retained_candidates: int
    evidence_gap: str | None = None
    next_action: str | None = None
    input_queries: tuple[str, ...] = ()
    output_evidence_ids: tuple[str, ...] = ()
    candidate_previews: tuple[RoundCandidatePreview, ...] = ()
    discovered_clues: tuple[str, ...] = ()
    input_evidence_ids: tuple[str, ...] = ()
    planning_summary: str | None = None
    planning_engine: str = "none"
    proposal_status: str = "not-applicable"
    next_target_sources: tuple[str, ...] = ()
    next_query_groups: tuple[str, ...] = ()
    retrieval_elapsed_ms: int = 0
    planning_elapsed_ms: int = 0


class CrossCheck(StrictModel):
    check_id: str
    subject: str
    predicate: str
    status: str
    source_kinds: tuple[str, ...]
    evidence_ids: tuple[str, ...]
    summary: str


class EntityDecision(StrictModel):
    mention: str
    candidates: tuple[str, ...]
    selected_entity: str | None
    status: str
    confidence: float
    features: dict[str, Any]
    evidence_ids: tuple[str, ...]
    resolver_version: str = "person-ner-directory-v1"
    reason: str


class EvidenceLink(StrictModel):
    evidence_id: str
    source_kind: str
    connector_id: str | None = None
    title: str
    locator: str
    snippet: str
    observed_at: str | None = None
    source_version: str | None = None
    content_digest: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")

    @model_serializer(mode="wrap")
    def omit_unknown_identity(self, handler):
        data = handler(self)
        if self.source_version is None:
            data.pop("source_version", None)
        if self.content_digest is None:
            data.pop("content_digest", None)
        return data


class Claim(StrictModel):
    claim_id: str
    subject: str
    predicate: str
    value: Any
    status: str = "confirmed"
    valid_from: str | None = None
    valid_to: str | None = None
    observed_at: str | None = None
    evidence_ids: tuple[str, ...]
    derivation_summary: str
    policy_version: str = "authority-policy-v1"


class ConflictSet(StrictModel):
    conflict_id: str
    predicate: str
    claim_ids: tuple[str, ...]
    difference: str
    impact: str
    resolution: str | None = None
    needs_input: str | None = None


class ConflictDecision(StrictModel):
    decision_id: str
    run_id: str
    conflict_id: str
    decision_key: str
    choice: str
    selected_claim_id: str | None = None
    decided_by: str
    decided_at: str = Field(default_factory=utc_now)
    replayed: bool = False


class QueryProgressEvent(StrictModel):
    query_id: str
    sequence: int
    event_id: str
    stage: str
    status: str
    summary: str
    subquestion_id: str | None = None
    attempt_id: str | None = None
    counts: dict[str, int] = Field(default_factory=dict)
    duration_ms: int = 0
    created_at: str = Field(default_factory=utc_now)


class BudgetReceipt(StrictModel):
    provider_calls: int
    recalled_candidates: int
    elapsed_ms: int
    limit_provider_calls: int
    limit_candidates: int
    counts_finalized: bool = True
    rounds_used: int = 1
    limit_rounds: int = 1
    stop_reason: str = "complete"


class AnswerEnvelope(StrictModel):
    contract_version: str = "query-evidence-result-v1"
    query_id: str
    run_id: str
    status: QueryStatus
    question: str
    summary: str
    personal_interpretation: PersonalTermInterpretation | None = None
    summary_evidence_ids: tuple[str, ...] = ()
    plan: QueryPlan | None = None
    attempts: tuple[SearchAttempt, ...] = ()
    route_receipts: tuple[RouteReceipt, ...] = ()
    rounds: tuple[QueryRound, ...] = ()
    entity_decisions: tuple[EntityDecision, ...] = ()
    claims: tuple[Claim, ...] = ()
    conflicts: tuple[ConflictSet, ...] = ()
    cross_checks: tuple[CrossCheck, ...] = ()
    conflict_decisions: tuple[ConflictDecision, ...] = ()
    gaps: tuple[str, ...] = ()
    unavailable_capabilities: tuple[str, ...] = ()
    evidence: tuple[EvidenceLink, ...] = ()
    events: tuple[QueryProgressEvent, ...] = ()
    versions: dict[str, str] = Field(default_factory=dict)
    budget: BudgetReceipt | None = None
    capability_assessments: tuple[CapabilityAssessment, ...] = ()
    model_receipts: tuple[ModelInvocationReceipt, ...] = ()
    execution_nodes: tuple[ExecutionNode, ...] = ()
    stage_timings: tuple[StageTiming, ...] = ()
    gap_decisions: tuple[EvidenceGapDecision, ...] = ()
    action_proposals: tuple[ControlledActionProposal, ...] = ()
    created_at: str = Field(default_factory=utc_now)
    completed_at: str | None = None
    replayed: bool = False
