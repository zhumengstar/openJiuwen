"""Execute protected evaluation cases through the online QueryService path."""

from __future__ import annotations

import hashlib
import json
import time
from typing import Protocol

from task_discovery_builder.query import QueryRequest, QueryService
from task_discovery_builder.query.models import AnswerEnvelope, SourceRouteEvaluation

from .models import (
    ReplayCase,
    ReplayCaseFact,
    ReplayManifest,
    ReplayRunFact,
    ReplaySourceDecision,
    ReplayStatus,
    ResolvedReplayInput,
)
from .answer_quality import AnswerObserver


class ProtectedCaseResolver(Protocol):
    def resolve(self, case: ReplayCase) -> ResolvedReplayInput:
        ...


class ReplayUnavailable(RuntimeError):
    def __init__(self, public_reason_code: str, *, not_run: bool = False) -> None:
        super().__init__(public_reason_code)
        self.public_reason_code = public_reason_code
        self.not_run = not_run


def _public_ref(prefix: str, value: str) -> str:
    return f"{prefix}:{hashlib.sha256(value.encode('utf-8')).hexdigest()[:24]}"


def public_evidence_ref(
    *,
    source_id: str,
    source_version: str | None,
    content_digest: str | None,
    evidence_id: str,
) -> str:
    """Build a stable public identity without exposing locator or content."""

    payload = "\x1f".join((
        source_id.strip(),
        (source_version or "unknown-version").strip(),
        (content_digest or "unknown-content").strip(),
        evidence_id.strip(),
    ))
    return _public_ref("evidence", payload)


def _decision_reason(item: SourceRouteEvaluation) -> str:
    if item.policy_action == "excluded":
        return "rule-excluded"
    if item.policy_action == "required" and item.selected:
        return "rule-required-selected"
    if item.attempted_before and not item.selected:
        return "already-attempted"
    if item.selected:
        return "ranking-selected"
    if "预算" in item.reason or "Top-K" in item.reason:
        return "budget-not-selected"
    return "ranking-not-selected"


def _deterministic_digest(payload: dict[str, object]) -> str:
    encoded = json.dumps(
        payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


class RealPathReplayExecutor:
    """A replay harness that refuses precomputed AnswerEnvelope injection."""

    def __init__(self, query_service: QueryService, resolver: ProtectedCaseResolver,
                 *, answer_observer: AnswerObserver | None = None) -> None:
        if not isinstance(query_service, QueryService):
            raise TypeError("real-path replay requires QueryService")
        self.query_service = query_service
        self.resolver = resolver
        self.answer_observer = answer_observer

    def execute(
        self,
        manifest: ReplayManifest,
        *,
        operation_key: str,
    ) -> ReplayRunFact:
        facts = tuple(
            self._execute_case(manifest, case, operation_key=operation_key)
            for case in manifest.cases
        )
        completed = sum(item.status is ReplayStatus.COMPLETE for item in facts)
        blocked = sum(item.status is ReplayStatus.BLOCKED for item in facts)
        not_run = sum(item.status is ReplayStatus.NOT_RUN for item in facts)
        status = (
            ReplayStatus.BLOCKED
            if blocked
            else ReplayStatus.NOT_RUN
            if not_run
            else ReplayStatus.COMPLETE
        )
        return ReplayRunFact(
            replay_id=_public_ref(
                "replay", f"{manifest.digest}:{operation_key}"
            ),
            manifest_id=manifest.manifest_id,
            manifest_digest=manifest.digest,
            status=status,
            case_facts=facts,
            completed_cases=completed,
            blocked_cases=blocked,
            not_run_cases=not_run,
        )

    def _execute_case(
        self,
        manifest: ReplayManifest,
        case: ReplayCase,
        *,
        operation_key: str,
    ) -> ReplayCaseFact:
        try:
            resolved = self.resolver.resolve(case)
        except ReplayUnavailable as exc:
            status = ReplayStatus.NOT_RUN if exc.not_run else ReplayStatus.BLOCKED
            deterministic = {
                "case_id": case.case_id,
                "status": status.value,
                "public_reason_code": exc.public_reason_code,
            }
            return ReplayCaseFact(
                **deterministic,
                deterministic_digest=_deterministic_digest(deterministic),
            )
        if resolved.case_id != case.case_id:
            raise ValueError("protected resolver returned the wrong case")
        identity = _public_ref(
            "query", f"{manifest.digest}:{case.case_id}:{operation_key}"
        )
        started = time.perf_counter()
        try:
            answer = self.query_service.execute(QueryRequest(
                query_id=identity,
                idempotency_key=identity,
                question=resolved.question,
                tenant_id=manifest.tenant_id,
                principal_id=resolved.principal_id,
                purpose=manifest.purpose,
                scopes=resolved.scopes,
                locale=resolved.locale,
                timezone=resolved.timezone,
            ))
        except Exception:
            deterministic = {
                "case_id": case.case_id,
                "status": ReplayStatus.BLOCKED.value,
                "public_reason_code": "query-runtime-failed",
            }
            return ReplayCaseFact(
                **deterministic,
                deterministic_digest=_deterministic_digest(deterministic),
            )
        elapsed_ms = max(0, int((time.perf_counter() - started) * 1000))
        return self._project(case, answer, elapsed_ms=elapsed_ms,
                             answer_observer=self.answer_observer)

    @staticmethod
    def _project(
        case: ReplayCase,
        answer: AnswerEnvelope,
        *,
        elapsed_ms: int,
        answer_observer: AnswerObserver | None = None,
    ) -> ReplayCaseFact:
        decisions = tuple(
            ReplaySourceDecision(
                round_number=round_index,
                source_id=evaluation.source_kind,
                selected=evaluation.selected,
                policy_action=evaluation.policy_action,
                reason_code=_decision_reason(evaluation),
                score=evaluation.score,
            )
            for round_index, receipt in enumerate(answer.route_receipts, start=1)
            for evaluation in receipt.evaluated
        )
        evidence_by_id = {item.evidence_id: item for item in answer.evidence}
        preview_by_id = {
            item.evidence_id: item
            for round_item in answer.rounds
            for item in round_item.candidate_previews
        }

        def evidence_ref(evidence_id: str) -> str:
            item = evidence_by_id.get(evidence_id) or preview_by_id.get(evidence_id)
            if item is None:
                return _public_ref("evidence", evidence_id)
            return public_evidence_ref(
                source_id=item.source_kind,
                source_version=item.source_version,
                content_digest=item.content_digest,
                evidence_id=evidence_id,
            )

        retained_refs = {}
        for round_item in answer.rounds:
            for item in round_item.candidate_previews:
                if item.status != "not-carried-forward":
                    retained_refs[evidence_ref(item.evidence_id)] = None
        retained = tuple(retained_refs)
        adopted = tuple(
            evidence_ref(item)
            for item in answer.summary_evidence_ids
        )
        selected = tuple(
            tuple(item.source_kind for item in receipt.selected)
            for receipt in answer.route_receipts
        )
        deterministic = {
            "case_id": case.case_id,
            "status": ReplayStatus.COMPLETE.value,
            "public_reason_code": "real-path-query-completed",
            "answer_status": answer.status.value,
            "selected_sources_by_round": selected,
            "source_decisions": tuple(item.model_dump(mode="json") for item in decisions),
            "retained_evidence_refs": retained,
            "adopted_evidence_refs": adopted,
            "provider_calls": answer.budget.provider_calls if answer.budget else 0,
            "recalled_candidates": (
                answer.budget.recalled_candidates if answer.budget else 0
            ),
            "degraded": answer.status.value in {"degraded", "failed"},
        }
        if answer_observer is not None:
            deterministic["answer_assessment"] = answer_observer(case, answer).model_dump(
                mode="json"
            )
        return ReplayCaseFact(
            **deterministic,
            total_ms=elapsed_ms,
            stage_ms=tuple(
                (item.stage, item.total_ms) for item in answer.stage_timings
            ),
            deterministic_digest=_deterministic_digest(deterministic),
        )
