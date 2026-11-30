"""Persistent dynamic task loop for the fixed Scheduling Builder modules."""

from __future__ import annotations

import asyncio
import inspect
import json
import os
import uuid
import zipfile
from enum import StrEnum
from hashlib import sha256
from pathlib import Path
from typing import Any, Literal, Protocol

from finance_builder_base.contracts import ContractModel, ResourceKind, ResourceRef
from finance_builder_base.core import (
    Artifact,
    ArtifactManifest,
    BuilderTask,
    TaskStatus,
    WorkspaceContext,
)
from finance_builder_base.evaluation import EvaluationConclusion, RuleGroup
from finance_builder_base.runtime import io_path
from pydantic import Field

from .candidate_runtime import (
    CandidateRunHandle,
    CandidateRuntimeController,
    StartCandidateRequest,
)
from .data_factory import SchedulingDataDelivery, SchedulingGenerationRequest
from .evaluation import (
    SchedulingBenchmarkPolicy,
    SchedulingEvaluationRequest,
    SchedulingEvaluationResult,
)
from .models import BuilderRequest, EvaluationFinding, SchedulingBuilderExtension
from .models import ResourceRef as InternalResourceRef
from .orchestrator import SchedulingAgentOrchestrator


class SchedulingTaskPhase(StrEnum):
    CREATED = "CREATED"
    DATA_READY = "DATA_READY"
    SOLUTION_READY = "SOLUTION_READY"
    CANDIDATE_READY = "CANDIDATE_READY"
    EVALUATED = "EVALUATED"
    WAITING_INPUT = "WAITING_INPUT"
    COMPLETED = "COMPLETED"
    FAILED = "FAILED"
    CANCELLED = "CANCELLED"


class SchedulingActionKind(StrEnum):
    CALL_DATA_FACTORY = "call_data_factory"
    CALL_DEVELOPER = "call_developer"
    LAUNCH_CANDIDATE = "launch_candidate"
    CALL_EVALUATION = "call_evaluation"
    ASK_USER = "ask_user"
    FINISH = "finish"


class SchedulingNextAction(ContractModel):
    action_id: str = Field(min_length=1)
    kind: SchedulingActionKind
    reason: str = Field(min_length=1, max_length=1000)
    idempotency_key: str = Field(min_length=1, max_length=300)


class SchedulingActionRecord(ContractModel):
    action: SchedulingNextAction
    status: Literal["intent", "completed", "failed", "cancelled"]
    result_summary: str = Field(default="", max_length=1000)


class SchedulingCorrectionPolicy(ContractModel):
    enabled: bool = True
    min_confidence: float = Field(default=0.8, ge=0, le=1)
    categories: tuple[
        Literal["PROMPT", "SKILL", "KNOWLEDGE_USAGE", "TOOL_USAGE", "ADAPTER"],
        ...,
    ] = ("PROMPT", "SKILL", "KNOWLEDGE_USAGE", "TOOL_USAGE", "ADAPTER")


class SchedulingTaskCreateRequest(ContractModel):
    task_id: str | None = Field(default=None, min_length=1, max_length=200)
    builder_request: BuilderRequest
    generation_request: SchedulingGenerationRequest
    acceptance: RuleGroup
    benchmark_policy: SchedulingBenchmarkPolicy = Field(default_factory=SchedulingBenchmarkPolicy)
    correction_budget: int = Field(default=2, ge=0, le=20)
    technical_retry_budget: int = Field(default=2, ge=0, le=20)
    max_evaluation_rounds: int = Field(default=5, ge=1, le=20)
    correction_policy: SchedulingCorrectionPolicy = Field(default_factory=SchedulingCorrectionPolicy)


class SchedulingBuilderTask(BuilderTask):
    extension: SchedulingBuilderExtension


class SchedulingTaskRecord(ContractModel):
    task: SchedulingBuilderTask
    phase: SchedulingTaskPhase = SchedulingTaskPhase.CREATED
    correction_budget_remaining: int = Field(ge=0)
    technical_retry_budget_remaining: int = Field(ge=0)
    built_in_solution_hash: str = Field(pattern=r"^[0-9a-f]{64}$")
    evaluation_round_count: int = Field(default=0, ge=0)
    builder_diagnosis: tuple[str, ...] = ()
    delivery: SchedulingDataDelivery | None = None
    current_solution_ref: ResourceRef | None = None
    extension_bundle_ref: ResourceRef | None = None
    deployment_manifest_ref: ResourceRef | None = None
    active_candidate: CandidateRunHandle | None = None
    evaluation: SchedulingEvaluationResult | None = None
    evaluation_history: tuple[SchedulingEvaluationResult, ...] = ()
    actions: tuple[SchedulingActionRecord, ...] = ()
    blocked_reason: str | None = None


class DataFactoryClient(Protocol):
    @staticmethod
    async def generate(request: SchedulingGenerationRequest) -> SchedulingDataDelivery:
        ...


class EvaluationClient(Protocol):
    @staticmethod
    def evaluate(request: SchedulingEvaluationRequest) -> SchedulingEvaluationResult:
        ...


class SchedulingTaskOrchestrator:
    """Execute one persisted, idempotent action per ``run`` call."""

    _DEVELOPER_CATEGORIES = frozenset({"PROMPT", "SKILL", "KNOWLEDGE_USAGE", "TOOL_USAGE", "ADAPTER"})

    def __init__(
        self,
        workspace_root: Path,
        *,
        builder: SchedulingAgentOrchestrator,
        data_factory: DataFactoryClient,
        evaluation: EvaluationClient,
        runtime: CandidateRuntimeController,
    ) -> None:
        self._root = workspace_root.resolve()
        io_path(self._root).mkdir(parents=True, exist_ok=True)
        self._builder = builder
        self._data_factory = data_factory
        self._evaluation = evaluation
        self._runtime = runtime
        self._cancelled: set[str] = set()

    def create(self, request: SchedulingTaskCreateRequest) -> SchedulingTaskRecord:
        if Path(request.builder_request.workspace_root).resolve() != self._root:
            raise ValueError("Builder workspace must match Task Orchestrator workspace")
        task_id = request.task_id or uuid.uuid4().hex
        task_dir = self._task_dir(task_id)
        if io_path(task_dir).exists():
            raise ValueError("Builder Task already exists")
        io_path(task_dir).mkdir(parents=True)
        generation = request.generation_request.model_copy(
            update={
                "builder_task_id": task_id,
                "generation_id": f"{task_id}-generation-1",
                "spec": request.generation_request.spec.model_copy(update={"task_id": task_id}),
            }
        )
        normalized = request.model_copy(update={"task_id": task_id, "generation_request": generation})
        _atomic_json(task_dir / "inputs.json", normalized.model_dump(mode="json"))
        base_task = SchedulingBuilderTask(
            task_id=task_id,
            workspace=WorkspaceContext(
                session_id=task_id,
                workspace=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="."),
                default_subdirectory=f"tasks/{task_id}",
            ),
            extension=request.builder_request.to_base_extension(),
        )
        record = SchedulingTaskRecord(
            task=base_task,
            correction_budget_remaining=request.correction_budget,
            technical_retry_budget_remaining=request.technical_retry_budget,
            built_in_solution_hash=_directory_hash(Path(request.builder_request.built_in_solution_ref.uri)),
        )
        return self._save(record)

    async def run(self, task_id: str) -> SchedulingTaskRecord:
        record = self.status(task_id)
        self._verify_fixed_solution(record)
        if record.task.status in {
            TaskStatus.COMPLETED,
            TaskStatus.FAILED,
            TaskStatus.CANCELLED,
            TaskStatus.WAITING_INPUT,
        }:
            return record
        if task_id in self._cancelled:
            return self._cancel_record(record)
        action = self._decide(record)
        intent = SchedulingActionRecord(action=action, status="intent")
        record = record.model_copy(
            update={
                "task": record.task.model_copy(update={"status": TaskStatus.RUNNING}),
                "actions": (*record.actions, intent),
            }
        )
        self._save(record)
        try:
            updated = await self._execute(record, action)
            completed = SchedulingActionRecord(action=action, status="completed", result_summary=updated.phase.value)
            updated = updated.model_copy(update={"actions": (*record.actions[:-1], completed)})
            return self._save(updated)
        except Exception as exc:
            cleanup_failed = False
            active_candidate = record.active_candidate
            if action.kind is SchedulingActionKind.CALL_EVALUATION and active_candidate is not None:
                try:
                    await asyncio.to_thread(
                        self._runtime.stop,
                        active_candidate.handle_id,
                        "Evaluation Run failed",
                    )
                    active_candidate = None
                except Exception:  # noqa: BLE001 - cleanup failure is terminal and remains auditable
                    cleanup_failed = True
            error_code = getattr(exc, "code", type(exc).__name__)
            failed = SchedulingActionRecord(
                action=action,
                status="failed",
                result_summary=f"{error_code}: action failed",
            )
            retryable = record.technical_retry_budget_remaining > 0 and not cleanup_failed
            record = record.model_copy(
                update={
                    "task": record.task.model_copy(
                        update={"status": TaskStatus.RUNNING if retryable else TaskStatus.FAILED}
                    ),
                    "phase": record.phase if retryable else SchedulingTaskPhase.FAILED,
                    "actions": (*record.actions[:-1], failed),
                    "active_candidate": active_candidate,
                    "technical_retry_budget_remaining": (
                        record.technical_retry_budget_remaining - 1
                        if retryable
                        else record.technical_retry_budget_remaining
                    ),
                    "blocked_reason": (
                        "A trusted module action failed and may be retried."
                        if retryable
                        else (
                            "Candidate cleanup failed; human cleanup is required."
                            if cleanup_failed
                            else "A trusted module action failed; inspect its structured record."
                        )
                    ),
                }
            )
            self._save(record)
            raise

    def status(self, task_id: str) -> SchedulingTaskRecord:
        return SchedulingTaskRecord.model_validate_json(
            io_path(self._task_dir(task_id) / "task.json").read_text(encoding="utf-8")
        )

    async def resume(self, task_id: str) -> SchedulingTaskRecord:
        record = self.status(task_id)
        if record.actions and record.actions[-1].status == "intent":
            action = record.actions[-1].action
            if action.kind is SchedulingActionKind.LAUNCH_CANDIDATE and record.active_candidate is None:
                reconciled = self._runtime.reconcile(task_id)
                ready = [item for item in reconciled.handles if item.status.value == "READY"]
                if ready:
                    completed = SchedulingActionRecord(
                        action=action, status="completed", result_summary=SchedulingTaskPhase.CANDIDATE_READY.value
                    )
                    record = record.model_copy(
                        update={
                            "active_candidate": ready[0],
                            "phase": SchedulingTaskPhase.CANDIDATE_READY,
                            "actions": (*record.actions[:-1], completed),
                        }
                    )
                    return self._save(record)
            if action.kind is not SchedulingActionKind.LAUNCH_CANDIDATE:
                updated = await self._execute(record, action)
                completed = SchedulingActionRecord(
                    action=action, status="completed", result_summary=updated.phase.value
                )
                return self._save(updated.model_copy(update={"actions": (*record.actions[:-1], completed)}))
        if record.active_candidate is not None:
            reconciled = self._runtime.reconcile(task_id)
            matching = [item for item in reconciled.handles if item.handle_id == record.active_candidate.handle_id]
            if not matching or matching[0].status.value == "NEEDS_HUMAN_CLEANUP":
                record = record.model_copy(
                    update={
                        "task": record.task.model_copy(update={"status": TaskStatus.WAITING_INPUT}),
                        "phase": SchedulingTaskPhase.WAITING_INPUT,
                        "blocked_reason": "Candidate ownership requires human cleanup before resume.",
                    }
                )
                return self._save(record)
        return await self.run(task_id)

    def cancel(self, task_id: str) -> SchedulingTaskRecord:
        self._cancelled.add(task_id)
        record = self.status(task_id)
        if record.active_candidate is not None:
            self._runtime.stop(record.active_candidate.handle_id, "Builder Task cancelled")
        return self._cancel_record(record)

    def export(self, task_id: str) -> ResourceRef:
        record = self.status(task_id)
        output = self._task_dir(task_id) / "export.zip"
        refs = self._artifact_refs(record)
        with zipfile.ZipFile(io_path(output), "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr(
                "task.json", json.dumps(self._public_export_record(record), ensure_ascii=False, sort_keys=True)
            )
            for ref in refs:
                source = self._root / ref.locator
                source_io = io_path(source)
                if source_io.is_file():
                    archive.write(source_io, f"artifacts/{ref.locator}")
                elif source_io.is_dir():
                    root_io = io_path(self._root)
                    for child in source_io.rglob("*"):
                        relative = child.relative_to(root_io)
                        if child.is_file() and "runtime" not in relative.parts:
                            archive.write(child, f"artifacts/{relative.as_posix()}")
        return self._relative(output)

    @staticmethod
    def _decide(record: SchedulingTaskRecord) -> SchedulingNextAction:
        task_id = record.task.task_id
        ordinal = len(record.actions) + 1
        if record.delivery is None:
            kind, reason = SchedulingActionKind.CALL_DATA_FACTORY, "No completed Data Delivery exists."
        elif record.extension_bundle_ref is None:
            kind, reason = SchedulingActionKind.CALL_DEVELOPER, "No packaged Scheduling Candidate exists."
        elif record.active_candidate is None and record.evaluation is None:
            kind, reason = SchedulingActionKind.LAUNCH_CANDIDATE, "Candidate must be launched for a new Evaluation Run."
        elif record.active_candidate is not None:
            kind, reason = SchedulingActionKind.CALL_EVALUATION, "A READY Candidate and Data Delivery are available."
        elif record.evaluation is not None and record.evaluation.conclusion is EvaluationConclusion.PASSED:
            kind, reason = SchedulingActionKind.FINISH, "Authoritative Evaluation passed."
        elif record.evaluation is not None and record.evaluation.conclusion is EvaluationConclusion.INDETERMINATE:
            kind, reason = SchedulingActionKind.ASK_USER, "Evaluation is indeterminate; blind correction is forbidden."
        else:
            kind, reason = SchedulingActionKind.FINISH, "No safe evidence-routed correction remains."
        return SchedulingNextAction(
            action_id=f"action-{ordinal:04d}",
            kind=kind,
            reason=reason,
            idempotency_key=f"{task_id}:{ordinal}:{kind.value}",
        )

    async def _execute(self, record: SchedulingTaskRecord, action: SchedulingNextAction) -> SchedulingTaskRecord:
        if record.task.task_id in self._cancelled:
            return self._cancel_record(record)
        inputs = self._inputs(record.task.task_id)
        if action.kind is SchedulingActionKind.CALL_DATA_FACTORY:
            generation = inputs.generation_request.model_copy(
                update={"generation_id": f"{record.task.task_id}-generation-{len(record.actions)}"}
            )
            delivery = await self._data_factory.generate(generation)
            if getattr(delivery.status, "value", delivery.status) != "completed":
                issue_summary = "; ".join(f"{issue.code}: {issue.message}" for issue in delivery.issues) or "unknown"
                raise RuntimeError(f"Data Factory did not complete: {issue_summary}")
            return self._with_manifest(
                record.model_copy(update={"delivery": delivery, "phase": SchedulingTaskPhase.DATA_READY})
            )
        if action.kind is SchedulingActionKind.CALL_DEVELOPER:
            builder_request = inputs.builder_request
            if record.current_solution_ref is not None:
                builder_request = builder_request.model_copy(
                    update={
                        "current_solution_ref": InternalResourceRef(
                            uri=str(self._root / record.current_solution_ref.locator)
                        ),
                        "evaluation_findings": self._developer_findings(
                            record,
                            inputs.correction_policy,
                        ),
                    }
                )
            result = await self._builder.build(builder_request)
            if result.extension_bundle is None or result.adapted_solution_ref is None:
                raise RuntimeError("Developer did not produce a packaged candidate")
            return self._with_manifest(
                record.model_copy(
                    update={
                        "current_solution_ref": self._relative(Path(result.adapted_solution_ref.uri)),
                        "extension_bundle_ref": self._relative(Path(result.extension_bundle.package_ref.uri)),
                        "deployment_manifest_ref": self._relative(
                            Path(result.extension_bundle.deployment_manifest_ref.uri)
                        ),
                        "evaluation": None,
                        "phase": SchedulingTaskPhase.SOLUTION_READY,
                    }
                )
            )
        if action.kind is SchedulingActionKind.LAUNCH_CANDIDATE:
            if not record.extension_bundle_ref or not record.deployment_manifest_ref:
                raise RuntimeError("candidate launch requires a bundle and deployment manifest")
            bundle = self._root / record.extension_bundle_ref.locator
            run_id = f"{record.task.task_id}-eval-{len(record.actions)}"
            request = StartCandidateRequest(
                builder_task_id=record.task.task_id,
                builder_session_id=record.task.task_id,
                evaluation_run_id=run_id,
                extension_bundle_ref=record.extension_bundle_ref,
                deployment_manifest_ref=record.deployment_manifest_ref,
                expected_bundle_hash=_file_hash(bundle),
                profiles=("direct", "room_participant", "room_host"),
            )
            handle = await asyncio.to_thread(self._runtime.start, request)
            return record.model_copy(update={"active_candidate": handle, "phase": SchedulingTaskPhase.CANDIDATE_READY})
        if action.kind is SchedulingActionKind.CALL_EVALUATION:
            if not record.active_candidate or not record.delivery:
                raise RuntimeError("evaluation requires an active candidate and generated delivery")
            request = SchedulingEvaluationRequest(
                builder_task_id=record.task.task_id,
                builder_session_id=record.task.task_id,
                evaluation_run_id=record.active_candidate.evaluation_run_id,
                candidate_handle=record.active_candidate,
                candidate_hash=record.active_candidate.bundle_sha256,
                deliveries=(record.delivery,),
                acceptance=inputs.acceptance,
                benchmark_policy=inputs.benchmark_policy,
            )
            result = await _await_if_needed(self._evaluation.evaluate(request))
            await asyncio.to_thread(
                self._runtime.stop,
                record.active_candidate.handle_id,
                "Evaluation Run completed",
            )
            updated = self._with_manifest(
                record.model_copy(
                    update={
                        "active_candidate": None,
                        "evaluation": result,
                        "evaluation_history": (*record.evaluation_history, result),
                        "evaluation_round_count": record.evaluation_round_count + 1,
                        "phase": SchedulingTaskPhase.EVALUATED,
                    }
                )
            )
            return self._route_evaluation(updated, inputs.correction_policy)
        if action.kind is SchedulingActionKind.ASK_USER:
            return record.model_copy(
                update={
                    "task": record.task.model_copy(update={"status": TaskStatus.WAITING_INPUT}),
                    "phase": SchedulingTaskPhase.WAITING_INPUT,
                    "blocked_reason": action.reason,
                }
            )
        return record.model_copy(
            update={
                "task": record.task.model_copy(
                    update={
                        "status": TaskStatus.COMPLETED
                        if record.evaluation and record.evaluation.conclusion is EvaluationConclusion.PASSED
                        else TaskStatus.FAILED
                    }
                ),
                "phase": SchedulingTaskPhase.COMPLETED
                if record.evaluation and record.evaluation.conclusion is EvaluationConclusion.PASSED
                else SchedulingTaskPhase.FAILED,
            }
        )

    def _route_evaluation(
        self,
        record: SchedulingTaskRecord,
        correction_policy: SchedulingCorrectionPolicy,
    ) -> SchedulingTaskRecord:
        if record.evaluation is None:
            raise RuntimeError("evaluation routing requires an evaluation result")
        if record.evaluation.conclusion is EvaluationConclusion.PASSED:
            return record
        if record.evaluation.conclusion is EvaluationConclusion.INDETERMINATE:
            return record.model_copy(
                update={
                    "task": record.task.model_copy(update={"status": TaskStatus.WAITING_INPUT}),
                    "phase": SchedulingTaskPhase.WAITING_INPUT,
                    "blocked_reason": "Evaluation is indeterminate.",
                }
            )
        inputs = self._inputs(record.task.task_id)
        if record.evaluation_round_count >= inputs.max_evaluation_rounds:
            return record.model_copy(
                update={
                    "builder_diagnosis": _builder_diagnosis(record.evaluation),
                    "blocked_reason": (
                        "The fixed Solution missed the acceptance target for "
                        f"{record.evaluation_round_count} evaluated rounds; review Builder modules."
                    ),
                }
            )
        categories = {finding.category for finding in record.evaluation.findings}
        if "EXTERNAL_INPUT" in categories:
            return record.model_copy(
                update={
                    "task": record.task.model_copy(update={"status": TaskStatus.WAITING_INPUT}),
                    "phase": SchedulingTaskPhase.WAITING_INPUT,
                    "blocked_reason": "External input is required.",
                }
            )
        if "CONFIGURATION" in categories:
            return record.model_copy(
                update={
                    "task": record.task.model_copy(update={"status": TaskStatus.WAITING_INPUT}),
                    "phase": SchedulingTaskPhase.WAITING_INPUT,
                    "blocked_reason": "Evaluation evidence integration is incomplete.",
                }
            )
        unreachable = _unreachable_scenario_target(
            record.evaluation,
            inputs.acceptance,
            correction_policy,
        )
        if unreachable is not None:
            upper_bound, target = unreachable
            return record.model_copy(
                update={
                    "builder_diagnosis": _builder_diagnosis(record.evaluation),
                    "blocked_reason": (
                        "Acceptance target is unreachable with the available automatic "
                        f"corrections: scenario_success upper bound {upper_bound:.4f} "
                        f"is below target {target:.4f}."
                    ),
                }
            )
        if record.correction_budget_remaining <= 0:
            return record.model_copy(update={"blocked_reason": "Correction budget exhausted."})
        budget = record.correction_budget_remaining - 1
        developer_categories = {
            finding.category
            for finding in record.evaluation.findings
            if _correction_allowed(finding, correction_policy)
        }
        if developer_categories & self._DEVELOPER_CATEGORIES:
            return record.model_copy(
                update={
                    "extension_bundle_ref": None,
                    "deployment_manifest_ref": None,
                    "correction_budget_remaining": budget,
                }
            )
        if "TEST_CASE" in categories:
            return record.model_copy(
                update={
                    "delivery": None,
                    "evaluation": None,
                    "correction_budget_remaining": budget,
                }
            )
        return record.model_copy(update={"blocked_reason": "No safe correction route is available."})

    @staticmethod
    def _with_manifest(record: SchedulingTaskRecord) -> SchedulingTaskRecord:
        latest_evaluation = record.evaluation or (record.evaluation_history[-1] if record.evaluation_history else None)
        artifact_refs = (
            ("tuning-cases", record.delivery.tuning_cases_ref if record.delivery else None),
            ("validation-cases", record.delivery.validation_cases_ref if record.delivery else None),
            ("canary-cases", record.delivery.canary_cases_ref if record.delivery else None),
            ("solution", record.current_solution_ref),
            ("extension-bundle", record.extension_bundle_ref),
            ("deployment-manifest", record.deployment_manifest_ref),
            ("evaluation-report", latest_evaluation.report_ref if latest_evaluation else None),
        )
        artifacts: list[Artifact] = []
        for name, ref in artifact_refs:
            if ref is not None:
                artifacts.append(Artifact(artifact_id=name, role=name, resource=ref))
        manifest = ArtifactManifest(
            manifest_id=f"manifest-{len(record.actions)}",
            artifacts=tuple(artifacts),
        )
        return record.model_copy(update={"task": record.task.model_copy(update={"manifests": (manifest,)})})

    def _save(self, record: SchedulingTaskRecord) -> SchedulingTaskRecord:
        _atomic_json(self._task_dir(record.task.task_id) / "task.json", record.model_dump(mode="json"))
        return record

    def _inputs(self, task_id: str) -> SchedulingTaskCreateRequest:
        return SchedulingTaskCreateRequest.model_validate_json(
            io_path(self._task_dir(task_id) / "inputs.json").read_text(encoding="utf-8")
        )

    def _verify_fixed_solution(self, record: SchedulingTaskRecord) -> None:
        inputs = self._inputs(record.task.task_id)
        current = _directory_hash(Path(inputs.builder_request.built_in_solution_ref.uri))
        if current != record.built_in_solution_hash:
            raise RuntimeError("Built-in Scheduling Agent Solution changed during the optimization loop")

    def _task_dir(self, task_id: str) -> Path:
        if not task_id or any(
            char not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-" for char in task_id
        ):
            raise ValueError("invalid Builder Task id")
        return self._root / "tasks" / task_id

    def _relative(self, path: Path) -> ResourceRef:
        raw = str(path)
        if raw.startswith("\\\\?\\UNC\\"):
            raw = raw.replace("\\\\?\\UNC\\", "\\\\", 1)
        elif raw.startswith("\\\\?\\"):
            raw = raw.removeprefix("\\\\?\\")
        resolved = Path(raw).resolve()
        try:
            relative = resolved.relative_to(self._root)
        except ValueError as exc:
            raise ValueError("artifact is outside Builder workspace") from exc
        return ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=relative.as_posix())

    def _cancel_record(self, record: SchedulingTaskRecord) -> SchedulingTaskRecord:
        return self._save(
            record.model_copy(
                update={
                    "task": record.task.model_copy(update={"status": TaskStatus.CANCELLED}),
                    "phase": SchedulingTaskPhase.CANCELLED,
                    "active_candidate": None,
                }
            )
        )

    def _developer_findings(
        self,
        record: SchedulingTaskRecord,
        correction_policy: SchedulingCorrectionPolicy,
    ) -> list[EvaluationFinding]:
        if record.evaluation is None:
            return []
        findings: list[EvaluationFinding] = []
        for item in record.evaluation.findings:
            is_developer_finding = item.category in self._DEVELOPER_CATEGORIES
            if is_developer_finding and _correction_allowed(item, correction_policy):
                findings.append(
                    EvaluationFinding(
                        finding_id=item.finding_id,
                        category=item.category,
                        summary=item.summary,
                    )
                )
        return findings

    @staticmethod
    def _artifact_refs(record: SchedulingTaskRecord) -> tuple[ResourceRef, ...]:
        refs: list[ResourceRef] = []
        for manifest in record.task.manifests:
            refs.extend(artifact.resource for artifact in manifest.artifacts)
        unique: dict[tuple[str, str], ResourceRef] = {}
        for ref in refs:
            unique.setdefault((ref.kind.value, ref.locator), ref)
        return tuple(unique.values())

    @staticmethod
    def _public_export_record(record: SchedulingTaskRecord) -> dict[str, Any]:
        value = record.model_dump(mode="json")
        value.pop("active_candidate", None)
        # Service endpoints belong to the trusted input snapshot, not the
        # reproducible delivery. Configuration templates are exported through
        # explicit Manifest artifacts instead.
        value["task"]["extension"] = None
        return value


async def _await_if_needed(value: Any) -> Any:
    return await value if inspect.isawaitable(value) else value


def _correction_allowed(
    finding: Any,
    policy: SchedulingCorrectionPolicy,
) -> bool:
    return (
        policy.enabled
        and finding.suggested_owner == "DEVELOPER"
        and finding.category in policy.categories
        and finding.confidence >= policy.min_confidence
    )


def _file_hash(path: Path) -> str:
    digest = sha256()
    with io_path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _directory_hash(root: Path) -> str:
    root = root.resolve(strict=False)
    root_io = io_path(root)
    if not root_io.is_dir():
        raise ValueError("built-in Scheduling Agent Solution must be a directory")
    digest = sha256()
    excluded = {".git", ".pytest_cache", ".ruff_cache", ".venv", "__pycache__"}
    for path in sorted(root_io.rglob("*"), key=lambda item: item.relative_to(root_io).as_posix()):
        relative = path.relative_to(root_io)
        if path.is_symlink() or any(part in excluded for part in relative.parts):
            continue
        if path.is_file() and path.suffix not in {".pyc", ".pyo"}:
            digest.update(relative.as_posix().encode("utf-8"))
            digest.update(b"\0")
            with path.open("rb") as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(chunk)
            digest.update(b"\0")
    return digest.hexdigest()


def _builder_diagnosis(evaluation: SchedulingEvaluationResult) -> tuple[str, ...]:
    modules: set[str] = set()
    for finding in evaluation.findings:
        if finding.category == "TEST_CASE" or finding.suggested_owner == "DATA_FACTORY":
            modules.add("DATA_FACTORY")
        elif finding.category in {"CONFIGURATION", "EXTERNAL_INPUT"}:
            modules.add("EVALUATION_INTEGRATION")
        elif finding.category in {"ADAPTER", "TOOL_USAGE"}:
            modules.add("DEVELOPER_ADAPTATION")
        elif finding.category == "SOLUTION_GAP":
            modules.add("ARCHITECTURE_REVIEW")
        elif finding.category in {"PROMPT", "SKILL", "KNOWLEDGE_USAGE"}:
            modules.add("DEVELOPER")
        else:
            modules.add("ORCHESTRATOR")
    return tuple(sorted(modules or {"EVALUATION"}))


def _unreachable_scenario_target(
    evaluation: SchedulingEvaluationResult,
    acceptance: RuleGroup,
    policy: SchedulingCorrectionPolicy,
) -> tuple[float, float] | None:
    """Prove a target unreachable without guessing that architecture gaps are fixable."""

    def required_thresholds(group: RuleGroup) -> list[float]:
        if group.logic != "all":
            return []
        thresholds: list[float] = []
        for rule in group.rules:
            operator = getattr(rule.operator, "value", rule.operator)
            if rule.metric == "scenario_success" and operator in {">", ">="}:
                thresholds.append(rule.threshold)
        for child in group.groups:
            thresholds.extend(required_thresholds(child))
        return thresholds

    thresholds = required_thresholds(acceptance)
    metric = next(
        (item for item in evaluation.metrics if item.name == "scenario_success"),
        None,
    )
    has_thresholds = bool(thresholds)
    has_metric = metric is not None
    has_metric_denominator = has_metric and metric.denominator != 0
    if not all((has_thresholds, has_metric, has_metric_denominator)):
        return None
    fixable_case_ids: set[str] = set()
    for finding in evaluation.findings:
        if _correction_allowed(finding, policy):
            fixable_case_ids.update(finding.case_ids)
    upper_bound = min(
        1.0,
        (metric.numerator + len(fixable_case_ids)) / metric.denominator,
    )
    target = max(thresholds)
    return (upper_bound, target) if upper_bound < target else None


def _atomic_json(path: Path, value: object) -> None:
    io_path(path.parent).mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    io_path(temporary).write_text(
        json.dumps(value, ensure_ascii=False, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    os.replace(io_path(temporary), io_path(path))


__all__ = [
    "SchedulingActionKind",
    "SchedulingCorrectionPolicy",
    "SchedulingNextAction",
    "SchedulingTaskCreateRequest",
    "SchedulingTaskOrchestrator",
    "SchedulingTaskPhase",
    "SchedulingTaskRecord",
]
