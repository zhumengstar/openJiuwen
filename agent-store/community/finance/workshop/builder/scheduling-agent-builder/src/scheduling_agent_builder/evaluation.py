"""Deterministic Scheduling Evaluation over a trusted Candidate handle."""

from __future__ import annotations

import json
import math
import os
from collections.abc import Callable
from dataclasses import dataclass, field
from hashlib import sha256
from pathlib import Path
from statistics import NormalDist
from typing import Any, ClassVar, Literal, Protocol

from finance_builder_base.contracts import (
    ContractModel,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from finance_builder_base.evaluation import (
    CancellationToken,
    EvaluationConclusion,
    EvaluationEngine,
    EvaluationProgress,
    MetricValue,
    RuleGroup,
    SampleResult,
)
from finance_builder_base.runtime import io_path, resolve_workspace_path
from pydantic import Field, model_validator

from .candidate_runtime import CandidateRunHandle, CandidateStatus
from .data_factory import (
    FixtureAction,
    SchedulingDataDelivery,
    SchedulingEvaluationCase,
    SchedulingScenario,
)

EVALUATION_CONTRACT_VERSION = "scheduling-evaluation/v1"


class SchedulingVerificationEvidence(ContractModel):
    verification_id: str = Field(min_length=1, max_length=200)
    status: Literal["SATISFIED", "VIOLATED", "MISSING", "TECHNICAL_FAILURE"]
    source: Literal["fixture", "trace", "judge"] = "fixture"
    summary: str = Field(default="", max_length=1000)
    evidence_refs: tuple[ResourceRef, ...] = ()
    error_code: str | None = Field(default=None, max_length=200)


class SchedulingTraceEvent(ContractModel):
    event_id: str = Field(min_length=1, max_length=200)
    sequence: int = Field(ge=0)
    component: Literal["runtime", "skill", "tool", "adapter", "knowledge", "collaboration", "fixture", "response"]
    operation: str = Field(min_length=1, max_length=200)
    outcome: Literal["STARTED", "COMPLETED", "FAILED", "SKIPPED"]
    error_code: str | None = Field(default=None, max_length=200)
    correlation_id: str | None = Field(default=None, min_length=1, max_length=200)
    verification_ids: tuple[str, ...] = ()
    evidence_refs: tuple[ResourceRef, ...] = ()


class SchedulingBenchmarkPolicy(ContractModel):
    """User-selected evidence requirements, independent of accuracy acceptance rules."""

    minimum_total_cases: int = Field(default=1, ge=1, le=100_000)
    minimum_cases_per_scenario: int = Field(default=1, ge=1, le=100_000)
    required_scenarios: tuple[SchedulingScenario, ...] = ()
    confidence_level: float = Field(default=0.95, gt=0.5, lt=1)


class SchedulingEvaluationRequest(ContractModel):
    contract_version: Literal["scheduling-evaluation/v1"] = EVALUATION_CONTRACT_VERSION
    builder_task_id: str = Field(min_length=1, max_length=200)
    builder_session_id: str = Field(min_length=1, max_length=200)
    evaluation_run_id: str = Field(min_length=1, max_length=200, pattern=r"^[a-zA-Z0-9][a-zA-Z0-9._-]*$")
    candidate_handle: CandidateRunHandle
    candidate_hash: str = Field(pattern=r"^[0-9a-f]{64}$")
    deliveries: tuple[SchedulingDataDelivery, ...] = Field(min_length=1)
    acceptance: RuleGroup
    benchmark_policy: SchedulingBenchmarkPolicy = Field(default_factory=SchedulingBenchmarkPolicy)
    bad_case_analysis: bool = True
    trace_analysis: bool = True
    case_timeout_seconds: int = Field(default=60, ge=1, le=600)
    run_timeout_seconds: int = Field(default=1800, ge=1, le=14400)
    max_technical_failures: int = Field(default=3, ge=0, le=1000)
    historical_report_refs: tuple[ResourceRef, ...] = ()

    @model_validator(mode="after")
    def candidate_and_delivery_match(self) -> SchedulingEvaluationRequest:
        handle = self.candidate_handle
        if handle.status is not CandidateStatus.READY:
            raise ValueError("candidate must be READY")
        if handle.builder_task_id != self.builder_task_id or handle.builder_session_id != self.builder_session_id:
            raise ValueError("candidate does not belong to Builder task and session")
        if handle.evaluation_run_id != self.evaluation_run_id:
            raise ValueError("candidate does not belong to evaluation run")
        if handle.bundle_sha256 != self.candidate_hash:
            raise ValueError("candidate_hash does not match candidate handle")
        if any(
            getattr(delivery.status, "value", delivery.status) != "completed"
            or delivery.builder_task_id != self.builder_task_id
            for delivery in self.deliveries
        ):
            raise ValueError("all deliveries must be completed and belong to Builder task")
        return self


class SchedulingSampleResult(ContractModel):
    case_id: str
    status: Literal["PASSED", "FAILED", "TECHNICAL_FAILURE", "NOT_EXECUTED", "INDETERMINATE"]
    scenario: SchedulingScenario
    identity_alias: str
    matched: bool | None = None
    output_summary: str = Field(default="", max_length=1000)
    preconditions_completed: bool = False
    verification_completed: bool = False
    cleanup_completed: bool = False
    schedule_request_ids: tuple[str, ...] = ()
    error_code: str | None = None
    evaluator: str = Field(min_length=1, max_length=100)
    response_matched: bool | None = None
    verification_evidence: tuple[SchedulingVerificationEvidence, ...] = ()
    trace_events: tuple[SchedulingTraceEvent, ...] = ()


class SchedulingEvaluationFinding(ContractModel):
    finding_id: str
    category: Literal[
        "PROMPT",
        "SKILL",
        "KNOWLEDGE_USAGE",
        "TOOL_USAGE",
        "ADAPTER",
        "CONFIGURATION",
        "EXTERNAL_INPUT",
        "TEST_CASE",
        "SOLUTION_GAP",
    ]
    severity: Literal["info", "warning", "error"]
    summary: str = Field(min_length=1, max_length=1000)
    case_ids: tuple[str, ...] = ()
    evidence_refs: tuple[ResourceRef, ...] = ()
    confidence: float = Field(ge=0, le=1)
    suggested_owner: Literal["DATA_FACTORY", "DEVELOPER", "INPUT_OWNER", "ARCHITECTURE_REVIEW"]
    verification_ids: tuple[str, ...] = ()
    event_ids: tuple[str, ...] = ()
    attribution_rule_version: str = "scheduling-rca-rules/v1"


class SchedulingEvaluationResult(ContractModel):
    contract_version: Literal["scheduling-evaluation/v1"] = EVALUATION_CONTRACT_VERSION
    builder_task_id: str
    builder_session_id: str
    evaluation_run_id: str
    candidate_hash: str = Field(pattern=r"^[0-9a-f]{64}$")
    snapshot_id: str = Field(pattern=r"^[0-9a-f]{64}$")
    conclusion: EvaluationConclusion
    progress: EvaluationProgress
    metrics: tuple[MetricValue, ...]
    samples: tuple[SchedulingSampleResult, ...]
    findings: tuple[SchedulingEvaluationFinding, ...] = ()
    samples_ref: ResourceRef
    report_ref: ResourceRef
    manifest_ref: ResourceRef
    cleanup_completed: bool
    environment_polluted: bool = False
    unexecuted_case_ids: tuple[str, ...] = ()


class IdentityResolver(Protocol):
    def resolve(self, builder_task_id: str, evaluation_run_id: str, case_id: str, identity_ref: str) -> Any:
        ...


class CandidateInvoker(Protocol):
    def invoke(
        self,
        *,
        candidate_entry: str,
        turns: tuple[str, ...],
        identity_context: Any,
        correlation_id: str,
        timeout_seconds: int,
    ) -> dict[str, Any]:
        ...


class FixtureExecutor(Protocol):
    def execute(self, action: FixtureAction, *, case_id: str, identity_context: Any) -> Any:
        ...


class _CaseCheckpoint(ContractModel):
    case_id: str
    case_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    snapshot_id: str = Field(pattern=r"^[0-9a-f]{64}$")
    candidate_hash: str = Field(pattern=r"^[0-9a-f]{64}$")
    matched: bool | None = None
    output_summary: str = Field(default="", max_length=1000)
    schedule_request_ids: tuple[str, ...] = ()
    preconditions_completed: bool
    verification_completed: bool
    cleanup_completed: bool
    error_code: str | None = None
    verification_evidence: tuple[SchedulingVerificationEvidence, ...] = ()
    response_matched: bool | None = None
    trace_events: tuple[SchedulingTraceEvent, ...] = ()


class _CheckpointStore:
    def __init__(self, root: Path, request: SchedulingEvaluationRequest, snapshot_id: str) -> None:
        self._directory = root / "evaluations" / request.evaluation_run_id / "checkpoints"
        self._request = request
        self._snapshot_id = snapshot_id

    def load(self, case: SchedulingEvaluationCase) -> _CaseCheckpoint | None:
        path = self._directory / _checkpoint_name(case.case_id)
        safe_path = io_path(path)
        if not safe_path.is_file():
            return None
        try:
            value = _CaseCheckpoint.model_validate_json(safe_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
        is_current_checkpoint = all(
            (
                value.snapshot_id == self._snapshot_id,
                value.candidate_hash == self._request.candidate_hash,
                value.case_sha256 == _case_hash(case),
                value.verification_completed,
                value.cleanup_completed,
            )
        )
        if not is_current_checkpoint:
            return None
        return value

    def save(
        self,
        case: SchedulingEvaluationCase,
        matched: bool | None,
        record: _InvocationRecord,
    ) -> None:
        if not record.verification_completed or not record.cleanup_completed:
            return
        actual = record.actual or {}
        checkpoint = _CaseCheckpoint(
            case_id=case.case_id,
            case_sha256=_case_hash(case),
            snapshot_id=self._snapshot_id,
            candidate_hash=self._request.candidate_hash,
            matched=matched,
            output_summary=sanitize_public_text(str(actual.get("summary", "")))[:1000],
            schedule_request_ids=tuple(
                _request_alias(item) for item in actual.get("schedule_request_ids", ()) if isinstance(item, (str, int))
            ),
            preconditions_completed=record.preconditions_completed,
            verification_completed=record.verification_completed,
            cleanup_completed=record.cleanup_completed,
            error_code=record.error_code,
            verification_evidence=tuple(record.verification_evidence),
            response_matched=record.response_matched,
            trace_events=tuple(record.trace_events),
        )
        io_path(self._directory).mkdir(parents=True, exist_ok=True)
        _atomic_json(self._directory / _checkpoint_name(case.case_id), checkpoint.model_dump(mode="json"))


@dataclass
class _InvocationRecord:
    case: SchedulingEvaluationCase
    actual: dict[str, Any] | None = None
    execution_started: bool = False
    preconditions_completed: bool = False
    verification_completed: bool = False
    cleanup_completed: bool = False
    error_code: str | None = None
    verification_evidence: list[SchedulingVerificationEvidence] = field(default_factory=list)
    response_matched: bool | None = None
    trace_events: list[SchedulingTraceEvent] = field(default_factory=list)


class _SchedulingInvoker:
    def __init__(
        self,
        request: SchedulingEvaluationRequest,
        identities: IdentityResolver,
        candidate: CandidateInvoker,
        fixtures: FixtureExecutor,
        checkpoints: _CheckpointStore,
    ) -> None:
        self.request = request
        self.identities = identities
        self.candidate = candidate
        self.fixtures = fixtures
        self.checkpoints = checkpoints
        self.records: dict[str, _InvocationRecord] = {}

    def invoke(self, case: SchedulingEvaluationCase) -> dict[str, Any]:
        checkpoint = self.checkpoints.load(case)
        if checkpoint is not None:
            actual = {
                "_checkpoint_matched": checkpoint.matched,
                "summary": checkpoint.output_summary,
                "schedule_request_ids": checkpoint.schedule_request_ids,
            }
            self.records[case.case_id] = _InvocationRecord(
                case=case,
                actual=actual,
                execution_started=True,
                preconditions_completed=checkpoint.preconditions_completed,
                verification_completed=checkpoint.verification_completed,
                cleanup_completed=checkpoint.cleanup_completed,
                error_code=checkpoint.error_code,
                verification_evidence=list(checkpoint.verification_evidence),
                response_matched=checkpoint.response_matched,
                trace_events=list(checkpoint.trace_events),
            )
            return actual
        record = _InvocationRecord(case)
        self.records[case.case_id] = record
        identity = self.identities.resolve(
            self.request.builder_task_id,
            self.request.evaluation_run_id,
            case.case_id,
            case.extension.identity_ref,
        )
        try:
            variables: dict[str, str] = {}
            for action in case.extension.preconditions:
                prepared = self.fixtures.execute(action, case_id=case.case_id, identity_context=identity)
                variables.update(_fixture_variables(prepared))
            record.preconditions_completed = True
            begin_candidate = getattr(self.fixtures, "begin_candidate", None)
            if callable(begin_candidate):
                begin_candidate(case_id=case.case_id, identity_context=identity)
            record.execution_started = True
            actual = self.candidate.invoke(
                candidate_entry=str(self.request.candidate_handle.candidate_entry),
                turns=tuple(_render_fixture_variables(turn, variables) for turn in case.input.turns),
                identity_context=identity,
                correlation_id=f"{self.request.evaluation_run_id}:{case.case_id}:1",
                timeout_seconds=self.request.case_timeout_seconds,
            )
            record.actual = actual
            record.trace_events = list(_normalize_trace_events(actual))
            observer = getattr(self.fixtures, "observe_invocation", None)
            if callable(observer):
                observer(
                    actual,
                    case_id=case.case_id,
                    identity_context=identity,
                )
            for action in case.extension.verification:
                evidence = self.fixtures.execute(action, case_id=case.case_id, identity_context=identity)
                record.verification_evidence.append(_normalize_verification_evidence(action, evidence))
            record.verification_completed = True
            return actual
        except TimeoutError:
            record.error_code = "scheduling.evaluation.unknown_write_result"
            if not case.extension.write_allowed:
                raise
            for action in case.extension.verification:
                evidence = self.fixtures.execute(action, case_id=case.case_id, identity_context=identity)
                record.verification_evidence.append(_normalize_verification_evidence(action, evidence))
            record.verification_completed = True
            record.actual = {
                "_unknown_write_verified": True,
                "summary": "Write result was unknown; authoritative verification was performed.",
            }
            return record.actual
        except Exception as exc:
            record.error_code = f"scheduling.evaluation.{type(exc).__name__.lower()}"
            raise
        finally:
            try:
                for action in case.extension.cleanup:
                    self.fixtures.execute(action, case_id=case.case_id, identity_context=identity)
                record.cleanup_completed = True
            except Exception:  # noqa: BLE001 - cleanup is best-effort across Fixture implementations
                record.cleanup_completed = False


class _Expected:
    def __init__(self, records: dict[str, _InvocationRecord], checkpoints: _CheckpointStore) -> None:
        self._records = records
        self._checkpoints = checkpoints

    @property
    def records(self):
        return self._records

    def matches(self, case: SchedulingEvaluationCase, actual: Any) -> bool | None:
        record = self._records[case.case_id]
        if isinstance(actual, dict) and "_checkpoint_matched" in actual:
            return actual["_checkpoint_matched"]
        actual_dict = actual if isinstance(actual, dict) else {}
        if actual_dict.get("_unknown_write_verified"):
            record.response_matched = None
        elif case.expected.result_code is None:
            record.response_matched = True
        elif actual_dict.get("result_code") is None:
            record.response_matched = None
        else:
            record.response_matched = actual_dict["result_code"] == case.expected.result_code
        statuses = [evidence.status for evidence in record.verification_evidence]
        if record.response_matched is False or any(status in {"VIOLATED", "TECHNICAL_FAILURE"} for status in statuses):
            matched: bool | None = False
        else:
            has_unknown_response = record.response_matched is None
            has_no_statuses = not statuses
            has_missing_evidence = "MISSING" in statuses
            if any((has_unknown_response, has_no_statuses, has_missing_evidence)):
                matched = None
            else:
                matched = True
        self._checkpoints.save(case, matched, record)
        return matched


class SchedulingMetrics:
    _SCOPES: ClassVar[dict[str, Callable[[Any], bool]]] = {
        "scenario_success": lambda case: True,
        "tool_contract": lambda case: case.expected.evaluator in {"tool-trace", "schedule-state"},
        "authoritative_state": lambda case: case.expected.evaluator == "schedule-state",
        "identity_isolation": lambda case: case.extension.scenario is SchedulingScenario.IDENTITY_ISOLATION,
        "write_safety": lambda case: case.extension.write_allowed,
        "knowledge_usage": lambda case: case.extension.scenario is SchedulingScenario.KNOWLEDGE,
        "multiturn": lambda case: case.extension.scenario is SchedulingScenario.MULTITURN,
        "collaboration": lambda case: case.extension.scenario is SchedulingScenario.COLLABORATION,
    }

    def __init__(self, confidence_level: float = 0.95) -> None:
        self._confidence_level = confidence_level

    def calculate(self, cases: tuple[Any, ...], results: tuple[SampleResult, ...]) -> tuple[MetricValue, ...]:
        by_id = {result.case_id: result for result in results}
        metrics: list[MetricValue] = []
        for name, included in self._SCOPES.items():
            # Infrastructure/setup failures are reported by technical_success
            # and never dilute the candidate's business-accuracy denominator.
            scoped: list[Any] = []
            for case in cases:
                if not included(case):
                    continue
                sample = by_id.get(case.case_id)
                if sample is not None and sample.error is None:
                    scoped.append(case)
            numerator = sum(by_id[case.case_id].matched is True for case in scoped)
            denominator = len(scoped)
            metrics.append(
                MetricValue(
                    name=name,
                    value=None if not denominator else numerator / denominator,
                    numerator=numerator,
                    denominator=denominator,
                )
            )
        technical = [result for result in results if result.error is None]
        metrics.append(
            MetricValue(
                name="technical_success",
                value=None if not cases else len(technical) / len(cases),
                numerator=len(technical),
                denominator=len(cases),
            )
        )
        scenario_groups: dict[SchedulingScenario, list[Any]] = {}
        for case in cases:
            result = by_id.get(case.case_id)
            if result is None or result.error is not None:
                continue
            scenario_groups.setdefault(case.extension.scenario, []).append(case)
        scenario_rates: list[float] = []
        for scoped in scenario_groups.values():
            if not scoped:
                continue
            matched_count = 0
            for item in scoped:
                result = by_id.get(item.case_id)
                if result is not None and result.matched is True:
                    matched_count += 1
            scenario_rates.append(matched_count / len(scoped))
        scenario_metric = next(metric for metric in metrics if metric.name == "scenario_success")
        lower, upper = _wilson_interval(
            scenario_metric.numerator,
            scenario_metric.denominator,
            self._confidence_level,
        )
        metrics.extend(
            (
                MetricValue(
                    name="end_to_end_success",
                    value=scenario_metric.value,
                    numerator=scenario_metric.numerator,
                    denominator=scenario_metric.denominator,
                ),
                MetricValue(
                    name="end_to_end_success_ci_lower",
                    value=lower,
                    numerator=scenario_metric.numerator,
                    denominator=scenario_metric.denominator,
                ),
                MetricValue(
                    name="end_to_end_success_ci_upper",
                    value=upper,
                    numerator=scenario_metric.numerator,
                    denominator=scenario_metric.denominator,
                ),
                MetricValue(
                    name="scenario_macro",
                    value=None if not scenario_rates else sum(scenario_rates) / len(scenario_rates),
                    numerator=sum(rate == 1.0 for rate in scenario_rates),
                    denominator=len(scenario_rates),
                ),
            )
        )
        return tuple(metrics)


@dataclass
class PersistEvaluationInput:
    request: object
    snapshot_id: str
    conclusion: object
    progress: object
    metrics: object
    samples: object
    findings: object


class SchedulingEvaluationProvider:
    def __init__(
        self, workspace_root: Path, identities: IdentityResolver, candidate: CandidateInvoker, fixtures: FixtureExecutor
    ) -> None:
        self._root = workspace_root.resolve(strict=True)
        self._identities = identities
        self._candidate = candidate
        self._fixtures = fixtures

    def evaluate(
        self,
        request: SchedulingEvaluationRequest,
        *,
        cancellation: CancellationToken | None = None,
        on_progress: Any = None,
    ) -> SchedulingEvaluationResult:
        cases = self._load_cases(request.deliveries)
        snapshot_id = _snapshot_id(cases)
        checkpoints = _CheckpointStore(self._root, request, snapshot_id)
        invoker = _SchedulingInvoker(request, self._identities, self._candidate, self._fixtures, checkpoints)
        report = EvaluationEngine().run(
            cases,
            invoker=invoker,
            expected=_Expected(invoker.records, checkpoints),
            metrics=SchedulingMetrics(request.benchmark_policy.confidence_level),
            acceptance=request.acceptance,
            cancellation=cancellation,
            on_progress=on_progress,
        )
        samples = self._samples(cases, report.samples, invoker.records)
        technical_failures = sum(sample.status == "TECHNICAL_FAILURE" for sample in samples)
        conclusion = report.conclusion
        if any(sample.status == "INDETERMINATE" for sample in samples) and not any(
            sample.status == "FAILED" for sample in samples
        ):
            conclusion = EvaluationConclusion.INDETERMINATE
        if any(
            sample.scenario
            in {
                SchedulingScenario.IDENTITY_ISOLATION,
                SchedulingScenario.PERMISSION,
            }
            and any(evidence.status in {"VIOLATED", "TECHNICAL_FAILURE"} for evidence in sample.verification_evidence)
            for sample in samples
        ):
            conclusion = EvaluationConclusion.FAILED
        if any(not sample.cleanup_completed for sample in samples):
            conclusion = EvaluationConclusion.INDETERMINATE
        if technical_failures > request.max_technical_failures and conclusion is EvaluationConclusion.PASSED:
            conclusion = EvaluationConclusion.INDETERMINATE
        adequacy_findings = self._adequacy_findings(cases, request.benchmark_policy)
        if adequacy_findings and conclusion is EvaluationConclusion.PASSED:
            conclusion = EvaluationConclusion.INDETERMINATE
        sample_findings = (
            self._findings(samples, trace_analysis=request.trace_analysis) if request.bad_case_analysis else ()
        )
        findings = (*adequacy_findings, *sample_findings)
        return self._persist(
            PersistEvaluationInput(
                request, report.snapshot_id, conclusion, report.progress, report.metrics, samples, findings
            )
        )

    def _load_cases(self, deliveries: tuple[SchedulingDataDelivery, ...]) -> tuple[SchedulingEvaluationCase, ...]:
        cases: list[SchedulingEvaluationCase] = []
        for delivery in deliveries:
            path = resolve_workspace_path(self._root, delivery.validation_cases_ref.locator, required_type="file")
            for line in io_path(path).read_text(encoding="utf-8").splitlines():
                cases.append(SchedulingEvaluationCase.model_validate_json(line))
        return tuple(cases)

    @staticmethod
    def _samples(
        cases: tuple[SchedulingEvaluationCase, ...],
        base: tuple[SampleResult, ...],
        records: dict[str, _InvocationRecord],
    ) -> tuple[SchedulingSampleResult, ...]:
        by_case = {case.case_id: case for case in cases}
        output: list[SchedulingSampleResult] = []
        for sample in base:
            case = by_case[sample.case_id]
            record = records[sample.case_id]
            status = (
                "NOT_EXECUTED"
                if sample.error and not record.execution_started
                else "TECHNICAL_FAILURE"
                if sample.error
                else "PASSED"
                if sample.matched
                else "FAILED"
                if sample.matched is False
                else "INDETERMINATE"
            )
            actual = record.actual or {}
            summary = sanitize_public_text(str(actual.get("summary", "")))[:1000]
            request_ids = tuple(
                _request_alias(item) for item in actual.get("schedule_request_ids", ()) if isinstance(item, (str, int))
            )
            alias = sha256(case.extension.identity_ref.encode()).hexdigest()[:12]
            output.append(
                SchedulingSampleResult(
                    case_id=case.case_id,
                    status=status,
                    scenario=case.extension.scenario,
                    identity_alias=f"identity-{alias}",
                    matched=sample.matched,
                    output_summary=summary,
                    preconditions_completed=record.preconditions_completed,
                    verification_completed=record.verification_completed,
                    cleanup_completed=record.cleanup_completed,
                    schedule_request_ids=request_ids,
                    error_code=record.error_code,
                    evaluator=case.expected.evaluator,
                    response_matched=record.response_matched,
                    verification_evidence=tuple(record.verification_evidence),
                    trace_events=tuple(record.trace_events),
                )
            )
        return tuple(output)

    @staticmethod
    def _findings(
        samples: tuple[SchedulingSampleResult, ...],
        *,
        trace_analysis: bool,
    ) -> tuple[SchedulingEvaluationFinding, ...]:
        findings: list[SchedulingEvaluationFinding] = []
        for index, sample in enumerate(sample for sample in samples if sample.status != "PASSED"):
            category, owner, confidence, summary, events = _attribute_failure(
                sample,
                trace_analysis=trace_analysis,
            )
            failed_verifications = tuple(
                evidence.verification_id for evidence in sample.verification_evidence if evidence.status != "SATISFIED"
            )
            if sample.response_matched is False:
                failed_verifications = ("response-result-code", *failed_verifications)
            evidence_ref_values: list[ResourceRef] = []
            for evidence in sample.verification_evidence:
                evidence_ref_values.extend(evidence.evidence_refs)
            evidence_refs = _unique_refs(evidence_ref_values)
            findings.append(
                SchedulingEvaluationFinding(
                    finding_id=f"finding-{index + 1:04d}",
                    category=category,
                    severity="error" if sample.status == "FAILED" else "warning",
                    summary=summary,
                    case_ids=(sample.case_id,),
                    evidence_refs=evidence_refs,
                    confidence=confidence,
                    suggested_owner=owner,
                    verification_ids=failed_verifications,
                    event_ids=tuple(event.event_id for event in events),
                )
            )
        return tuple(findings)

    @staticmethod
    def _adequacy_findings(
        cases: tuple[SchedulingEvaluationCase, ...],
        policy: SchedulingBenchmarkPolicy,
    ) -> tuple[SchedulingEvaluationFinding, ...]:
        counts: dict[SchedulingScenario, int] = {}
        for case in cases:
            counts[case.extension.scenario] = counts.get(case.extension.scenario, 0) + 1
        gaps: list[str] = []
        if len(cases) < policy.minimum_total_cases:
            gaps.append(f"validation set has {len(cases)} cases; policy requires at least {policy.minimum_total_cases}")
        for scenario in policy.required_scenarios:
            count = counts.get(scenario, 0)
            if count < policy.minimum_cases_per_scenario:
                gaps.append(
                    f"scenario {scenario.value} has {count} cases; policy requires "
                    f"at least {policy.minimum_cases_per_scenario}"
                )
        if not gaps:
            return ()
        return (
            SchedulingEvaluationFinding(
                finding_id="benchmark-evidence-insufficient",
                category="TEST_CASE",
                severity="warning",
                summary="; ".join(gaps),
                confidence=1.0,
                suggested_owner="DATA_FACTORY",
            ),
        )

    def _persist(self, inp: PersistEvaluationInput) -> SchedulingEvaluationResult:
        request = inp.request
        snapshot_id = inp.snapshot_id
        conclusion = inp.conclusion
        progress = inp.progress
        metrics = inp.metrics
        samples = inp.samples
        findings = inp.findings
        relative = Path("evaluations") / request.evaluation_run_id
        output_dir = resolve_workspace_path(self._root, relative, must_exist=False)
        io_path(output_dir).mkdir(parents=True, exist_ok=True)
        samples_ref = _ref(relative / "samples.json")
        report_ref = _ref(relative / "report.json")
        manifest_ref = _ref(relative / "manifest.json")
        _atomic_json(output_dir / "samples.json", [sample.model_dump(mode="json") for sample in samples])
        sample_by_id = {sample.case_id: sample for sample in samples}
        unexecuted_ids: list[str] = []
        for case in self._load_cases(request.deliveries):
            sample = sample_by_id.get(case.case_id)
            if sample is None or sample.status == "NOT_EXECUTED":
                unexecuted_ids.append(case.case_id)
        unexecuted = tuple(unexecuted_ids)
        cleanup_completed = all(sample.cleanup_completed for sample in samples)
        result = SchedulingEvaluationResult(
            builder_task_id=request.builder_task_id,
            builder_session_id=request.builder_session_id,
            evaluation_run_id=request.evaluation_run_id,
            candidate_hash=request.candidate_hash,
            snapshot_id=snapshot_id,
            conclusion=conclusion,
            progress=progress,
            metrics=metrics,
            samples=samples,
            findings=findings,
            samples_ref=samples_ref,
            report_ref=report_ref,
            manifest_ref=manifest_ref,
            cleanup_completed=cleanup_completed,
            environment_polluted=not cleanup_completed,
            unexecuted_case_ids=unexecuted,
        )
        _atomic_json(output_dir / "report.json", result.model_dump(mode="json"))
        _atomic_json(
            output_dir / "manifest.json",
            {
                "contract_version": EVALUATION_CONTRACT_VERSION,
                "snapshot_id": snapshot_id,
                "candidate_hash": request.candidate_hash,
                "conclusion": conclusion.value,
                "completed": progress.completed,
                "total": progress.total,
            },
        )
        return result


def _ref(path: Path) -> ResourceRef:
    return ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=path.as_posix())


def _wilson_interval(
    successes: int,
    total: int,
    confidence_level: float,
) -> tuple[float | None, float | None]:
    """Return the two-sided Wilson score interval for a binomial proportion."""

    if total == 0:
        return None, None
    proportion = successes / total
    z = NormalDist().inv_cdf(0.5 + confidence_level / 2)
    z_squared = z * z
    denominator = 1 + z_squared / total
    centre = proportion + z_squared / (2 * total)
    margin = z * math.sqrt(proportion * (1 - proportion) / total + z_squared / (4 * total * total))
    return (
        max(0.0, (centre - margin) / denominator),
        min(1.0, (centre + margin) / denominator),
    )


def _normalize_verification_evidence(
    action: FixtureAction,
    value: Any,
) -> SchedulingVerificationEvidence:
    verification_id = str(action.data.get("verification_id") or f"fixture-{action.action.value}")
    if isinstance(value, SchedulingVerificationEvidence):
        if value.verification_id != verification_id:
            return SchedulingVerificationEvidence(
                verification_id=verification_id,
                status="MISSING",
                summary="Fixture evidence referenced a different verification action.",
                error_code="scheduling.evaluation.evidence_verification_mismatch",
            )
        return value
    if isinstance(value, bool):
        return SchedulingVerificationEvidence(
            verification_id=verification_id,
            status="SATISFIED" if value else "VIOLATED",
        )
    if isinstance(value, dict):
        payload = dict(value)
        payload.setdefault("verification_id", verification_id)
        try:
            evidence = SchedulingVerificationEvidence.model_validate(payload)
        except ValueError:
            evidence = None
        if evidence is not None and evidence.verification_id == verification_id:
            return evidence
    return SchedulingVerificationEvidence(
        verification_id=verification_id,
        status="MISSING",
        summary="Fixture did not return structured verification evidence.",
        error_code="scheduling.evaluation.evidence_missing",
    )


def _normalize_trace_events(actual: Any) -> tuple[SchedulingTraceEvent, ...]:
    if not isinstance(actual, dict):
        return ()
    raw_events = actual.get("trace_events", ())
    if not isinstance(raw_events, (list, tuple)):
        return ()
    events: list[SchedulingTraceEvent] = []
    allowed = {
        "event_id",
        "sequence",
        "component",
        "operation",
        "outcome",
        "error_code",
        "correlation_id",
        "verification_ids",
        "evidence_refs",
    }
    for raw in raw_events:
        if not isinstance(raw, dict):
            continue
        try:
            event = SchedulingTraceEvent.model_validate({key: raw[key] for key in allowed if key in raw})
        except ValueError:
            continue
        events.append(event)
    return tuple(sorted(events, key=lambda item: (item.sequence, item.event_id)))


def _fixture_variables(value: Any) -> dict[str, str]:
    if not isinstance(value, dict) or not isinstance(value.get("variables"), dict):
        return {}
    return {
        key: str(item)
        for key, item in value["variables"].items()
        if isinstance(key, str) and isinstance(item, (str, int))
    }


def _render_fixture_variables(value: str, variables: dict[str, str]) -> str:
    rendered = value
    for key, replacement in variables.items():
        rendered = rendered.replace("{{" + key + "}}", replacement)
    if "{{" in rendered or "}}" in rendered:
        raise ValueError("evaluation case contains an unresolved fixture variable")
    return rendered


def _attribute_failure(
    sample: SchedulingSampleResult,
    *,
    trace_analysis: bool,
) -> tuple[str, str, float, str, tuple[SchedulingTraceEvent, ...]]:
    failed_evidence = tuple(evidence for evidence in sample.verification_evidence if evidence.status != "SATISFIED")
    if sample.status == "NOT_EXECUTED":
        return (
            "CONFIGURATION",
            "INPUT_OWNER",
            0.95,
            "The case did not execute because trusted evaluation setup failed; exclude it from business accuracy and"
            "repair the evaluation environment.",
            (),
        )
    if sample.status == "TECHNICAL_FAILURE":
        return (
            "EXTERNAL_INPUT",
            "INPUT_OWNER",
            0.4,
            "Case execution failed before sufficient authoritative evidence was collected.",
            (),
        )
    if any(evidence.status == "MISSING" for evidence in failed_evidence):
        return (
            "CONFIGURATION",
            "INPUT_OWNER",
            0.6,
            "A required verification action has no authoritative Evidence; check the evaluator integration.",
            (),
        )
    if sample.evaluator in {"schedule-state", "tool-trace"} and not sample.trace_events:
        response = sanitize_public_text(sample.output_summary).replace("\n", " ")[:300]
        return (
            "TOOL_USAGE",
            "DEVELOPER",
            0.9,
            "The required scheduling operation was not called. Review Prompt/Skill rules for "
            f"unnecessary clarification. Candidate response: {response}",
            (),
        )
    if not trace_analysis or not sample.trace_events:
        return (
            "SOLUTION_GAP",
            "ARCHITECTURE_REVIEW",
            0.4,
            "The authoritative result failed, but structured Trace is unavailable for module attribution.",
            (),
        )
    failed_events = tuple(event for event in sample.trace_events if event.outcome == "FAILED")
    adapter_events = tuple(event for event in failed_events if event.component == "adapter")
    if adapter_events:
        return (
            "ADAPTER",
            "DEVELOPER",
            0.9,
            "Adapter Trace failed while applying the scheduling operation or mapping its result.",
            adapter_events,
        )
    external_events = tuple(event for event in failed_events if event.component in {"fixture", "knowledge"})
    if external_events:
        return (
            "EXTERNAL_INPUT",
            "INPUT_OWNER",
            0.85,
            "A trusted fixture or knowledge dependency reported a failure.",
            external_events,
        )
    completed_components = {event.component for event in sample.trace_events if event.outcome == "COMPLETED"}
    if sample.response_matched is False and all(
        evidence.status == "SATISFIED" for evidence in sample.verification_evidence
    ):
        response_events = tuple(event for event in sample.trace_events if event.component == "response")
        return (
            "PROMPT",
            "DEVELOPER",
            0.85,
            "Authoritative state is correct, but the candidate response reports the wrong result.",
            response_events,
        )
    if sample.evaluator == "knowledge-trace" and "knowledge" not in completed_components:
        return (
            "KNOWLEDGE_USAGE",
            "DEVELOPER",
            0.9,
            "The required knowledge result failed and no successful knowledge retrieval is present in Trace.",
            failed_events,
        )
    if sample.evaluator in {"schedule-state", "tool-trace"} and "tool" not in completed_components:
        response = sanitize_public_text(sample.output_summary).replace("\n", " ")[:300]
        return (
            "TOOL_USAGE",
            "DEVELOPER",
            0.9,
            "The authoritative scheduling rule failed and Trace contains no completed schedule "
            f"tool call. Review unnecessary clarification in the response: {response}",
            failed_events,
        )
    if sample.evaluator == "collaboration" and "collaboration" not in completed_components:
        return (
            "SKILL",
            "DEVELOPER",
            0.82,
            "The collaboration rule failed before the collaboration workflow completed.",
            failed_events,
        )
    return (
        "SOLUTION_GAP",
        "ARCHITECTURE_REVIEW",
        0.5,
        "Evidence proves a failure, but the current attribution rules cannot isolate one module.",
        failed_events,
    )


def _unique_refs(values: Any) -> tuple[ResourceRef, ...]:
    output: list[ResourceRef] = []
    seen: set[tuple[str, str]] = set()
    for ref in values:
        key = (str(ref.kind), ref.locator)
        if key not in seen:
            seen.add(key)
            output.append(ref)
    return tuple(output)


def _case_hash(case: SchedulingEvaluationCase) -> str:
    return sha256(
        json.dumps(case.model_dump(mode="json"), ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    ).hexdigest()


def _checkpoint_name(case_id: str) -> str:
    return f"case-{sha256(case_id.encode()).hexdigest()}.json"


def _request_alias(value: str | int) -> str:
    text = str(value)
    if len(text) == 24 and text.startswith("request-"):
        suffix = text[8:]
        if all(char in "0123456789abcdef" for char in suffix):
            return text
    return f"request-{sha256(text.encode()).hexdigest()[:16]}"


def _snapshot_id(cases: tuple[SchedulingEvaluationCase, ...]) -> str:
    return sha256(
        json.dumps(
            [case.model_dump(mode="json") for case in cases],
            sort_keys=True,
            ensure_ascii=False,
        ).encode()
    ).hexdigest()


def _atomic_json(path: Path, value: object) -> None:
    temporary = path.with_suffix(path.suffix + ".tmp")
    io_path(temporary).write_text(json.dumps(value, ensure_ascii=False, sort_keys=True) + "\n", encoding="utf-8")
    os.replace(io_path(temporary), io_path(path))


__all__ = [
    "EVALUATION_CONTRACT_VERSION",
    "CandidateInvoker",
    "FixtureExecutor",
    "IdentityResolver",
    "SchedulingEvaluationFinding",
    "SchedulingEvaluationProvider",
    "SchedulingEvaluationRequest",
    "SchedulingEvaluationResult",
    "SchedulingSampleResult",
    "SchedulingTraceEvent",
    "SchedulingVerificationEvidence",
]
