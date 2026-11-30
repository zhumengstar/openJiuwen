"""Local WebUI gateway for structured Scheduling Agent builds."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import uuid
from datetime import UTC, datetime
from enum import StrEnum
from pathlib import Path
from typing import Annotated, Any, Protocol

from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from finance_builder_base.core import TaskStatus
from finance_builder_base.data_factory import GenerationMode, GenerationSpec
from finance_builder_base.evaluation import AcceptanceRule, RuleGroup, RuleOperator
from pydantic import (
    AnyHttpUrl,
    BaseModel,
    ConfigDict,
    Field,
    field_validator,
    model_validator,
)

from .candidate_runtime import CandidateRuntimeController
from .data_factory import (
    FixtureActionKind,
    SchedulingGenerationExtension,
    SchedulingGenerationRequest,
    SchedulingKnowledgeProbe,
    SchedulingScenario,
)
from .data_factory_agent import SchedulingDataFactoryProvider
from .developer import SchedulingAgentDeveloper
from .evaluation import (
    SchedulingBenchmarkPolicy,
    SchedulingEvaluationRequest,
    SchedulingEvaluationResult,
)
from .models import (
    BuilderRequest,
    BuildResult,
    BusinessRules,
    ContractMode,
    EditableScope,
    LocalValidationCapability,
    RelationshipGraphDescriptor,
    ResourceRef,
    ScheduleSystemDescriptor,
    SessionStatus,
    ValidationCheck,
)
from .orchestrator import SchedulingAgentOrchestrator
from .remote import A2AEvaluationClient
from .security import UnsafePathError, io_path, require_within, resolved_directory
from .task_orchestrator import (
    SchedulingCorrectionPolicy,
    SchedulingTaskCreateRequest,
    SchedulingTaskOrchestrator,
    SchedulingTaskRecord,
)
from .transport_policy import loopback_service_url, require_permitted_service_url

TERMINAL_STATUSES = {
    SessionStatus.INPUT_REQUIRED.value,
    SessionStatus.READY_FOR_EVALUATION.value,
    SessionStatus.COMPLETED.value,
    SessionStatus.PARTIAL.value,
    SessionStatus.FAILED.value,
    SessionStatus.CANCELLED.value,
    TaskStatus.WAITING_INPUT.value,
}
DEFAULT_OPERATIONS = [
    "query_schedules",
    "get_schedule",
    "create_schedule",
    "update_schedule",
    "delete_schedule",
]
LOGGER = logging.getLogger(__name__)
LOCAL_KNOWLEDGE_SERVICE_URL = loopback_service_url("localhost", 18081)
LOCAL_SCHEDULE_SERVICE_URL = loopback_service_url("localhost", 18080)
LOCAL_EVALUATION_SERVICE_URL = loopback_service_url("localhost", 18090)
LOCAL_AUTH_SERVICE_URL = loopback_service_url("localhost", 18200)
LOCAL_GATEWAY_SERVICE_URL = loopback_service_url("localhost", 18100)


def _now() -> str:
    return datetime.now(UTC).isoformat()


class OrchestratorClient(Protocol):
    async def build(self, request: BuilderRequest) -> BuildResult:
        ...


class TaskOrchestratorClient(Protocol):
    def create(self, request: SchedulingTaskCreateRequest) -> SchedulingTaskRecord:
        ...

    async def run(self, task_id: str) -> SchedulingTaskRecord:
        ...

    def status(self, task_id: str) -> SchedulingTaskRecord:
        ...


class _ConfiguredEvaluationClient:
    """Resolve the remote Evaluation Agent lazily from trusted process config."""

    def __init__(self, base_url: str) -> None:
        self._base_url = base_url

    async def evaluate(self, request: SchedulingEvaluationRequest) -> SchedulingEvaluationResult:
        client = await A2AEvaluationClient.connect(self._base_url)
        return await client.evaluate(request)


class WebBuildStatus(StrEnum):
    QUEUED = "QUEUED"
    RUNNING = "RUNNING"
    FAILED = "FAILED"


class PublicModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class KnowledgeServiceInput(PublicModel):
    base_url: AnyHttpUrl = LOCAL_KNOWLEDGE_SERVICE_URL
    schema_ref: str = Field(default="scheduling-knowledge/v1", min_length=1)
    scope_keys: list[str] = Field(default_factory=lambda: ["principal_id", "tenant_id"], min_length=1)
    capabilities: list[str] = Field(default_factory=lambda: ["search", "profile"])

    @field_validator("base_url")
    @classmethod
    def base_url_is_secure_or_local(cls, value: AnyHttpUrl) -> AnyHttpUrl:
        return AnyHttpUrl(require_permitted_service_url(str(value)))


class ScheduleServiceInput(PublicModel):
    base_url: AnyHttpUrl = LOCAL_SCHEDULE_SERVICE_URL
    contract_mode: ContractMode = ContractMode.STANDARD
    operations: list[str] = Field(default_factory=lambda: list(DEFAULT_OPERATIONS))
    adapter_factory: str | None = None

    @field_validator("base_url")
    @classmethod
    def base_url_is_secure_or_local(cls, value: AnyHttpUrl) -> AnyHttpUrl:
        return AnyHttpUrl(require_permitted_service_url(str(value)))

    @field_validator("operations")
    @classmethod
    def operations_are_complete(cls, value: list[str]) -> list[str]:
        # Reuse the authoritative descriptor validation instead of duplicating
        # the list of required operations in the Web layer.
        ScheduleSystemDescriptor(base_url=loopback_service_url("localhost", 80), operations=value)
        return value

    @model_validator(mode="after")
    def adapter_matches_mode(self) -> ScheduleServiceInput:
        if self.contract_mode == ContractMode.ADAPTER_REQUIRED and not self.adapter_factory:
            raise ValueError("adapter_factory is required for ADAPTER_REQUIRED")
        if self.contract_mode == ContractMode.STANDARD and self.adapter_factory:
            raise ValueError("adapter_factory is only accepted for ADAPTER_REQUIRED")
        return self


class WebBuildRequest(PublicModel):
    build_goal: str = Field(default="适配个人与团队日程管理服务", min_length=1, max_length=1000)
    knowledge_service: KnowledgeServiceInput = Field(default_factory=KnowledgeServiceInput)
    schedule_service: ScheduleServiceInput = Field(default_factory=ScheduleServiceInput)
    business_rules: list[str] = Field(default_factory=list, max_length=50)
    editable_areas: list[Annotated[str, Field(pattern="^(configuration|adapter|skills|prompt)$")]] = Field(
        default_factory=lambda: ["configuration", "adapter", "skills"], min_length=1
    )
    validation_checks: list[ValidationCheck] = Field(default_factory=lambda: [ValidationCheck.COMPILE], min_length=1)
    validation_timeout_seconds: Annotated[int, Field(ge=1, le=600)] = 120
    verify_service_connectivity: bool = False
    evaluation_case_count: Annotated[int, Field(ge=1, le=200)] = 60
    evaluation_seed: int = 7
    evaluation_scenarios: list[SchedulingScenario] = Field(
        default_factory=lambda: [
            SchedulingScenario.QUERY,
            SchedulingScenario.CREATE,
            SchedulingScenario.KNOWLEDGE,
            SchedulingScenario.IDENTITY_ISOLATION,
        ],
        min_length=1,
    )
    evaluation_identity_refs: list[str] = Field(
        default_factory=lambda: ["employee-e001", "employee-e002"], min_length=1
    )
    evaluation_knowledge_probes: list[SchedulingKnowledgeProbe] = Field(
        default_factory=list,
        max_length=10_000,
    )
    acceptance_threshold: Annotated[float, Field(ge=0, le=1)] = 0.8
    acceptance: RuleGroup | None = None
    evaluation_minimum_validation_cases: Annotated[int, Field(ge=1, le=100_000)] = 20
    evaluation_minimum_cases_per_scenario: Annotated[int, Field(ge=1, le=100_000)] = 5
    evaluation_confidence_level: Annotated[float, Field(gt=0.5, lt=1)] = 0.95
    correction_budget: Annotated[int, Field(ge=0, le=20)] = 2
    technical_retry_budget: Annotated[int, Field(ge=0, le=20)] = 2
    max_evaluation_rounds: Annotated[int, Field(ge=1, le=20)] = 5
    correction_policy: SchedulingCorrectionPolicy = Field(default_factory=SchedulingCorrectionPolicy)


class WebSettings(PublicModel):
    host: str = "127.0.0.1"
    port: Annotated[int, Field(ge=1, le=65535)] = 18112
    built_in_solution_root: Path
    workspace_root: Path
    state_root: Path

    @classmethod
    def from_env(cls) -> WebSettings:
        project_root = Path(__file__).resolve().parents[2]
        runtime_root = project_root / "runtime"
        built_in = os.getenv("SCHEDULING_BUILDER_BUILT_IN_SOLUTION")
        workspace = os.getenv("SCHEDULING_BUILDER_WORKSPACE_ROOT")
        state = os.getenv("SCHEDULING_BUILDER_WEB_STATE_ROOT")
        return cls(
            host=os.getenv("SCHEDULING_BUILDER_WEB_HOST", "127.0.0.1"),
            port=int(os.getenv("SCHEDULING_BUILDER_WEB_PORT", "18112")),
            built_in_solution_root=Path(built_in or project_root / "scheduling-agent-solution"),
            workspace_root=Path(workspace or runtime_root / "builder"),
            state_root=Path(state or runtime_root / "webui"),
        )

    def prepare(self) -> WebSettings:
        built_in = resolved_directory(self.built_in_solution_root)
        workspace = self.workspace_root.resolve(strict=False)
        state = self.state_root.resolve(strict=False)
        io_path(workspace).mkdir(parents=True, exist_ok=True)
        io_path(state).mkdir(parents=True, exist_ok=True)
        workspace = resolved_directory(workspace)
        state = resolved_directory(state)
        for writable in (workspace, state):
            matches_built_in = writable == built_in
            is_below_built_in = built_in in writable.parents
            contains_built_in = writable in built_in.parents
            if any((matches_built_in, is_below_built_in, contains_built_in)):
                raise ValueError("Built-in Solution must not overlap writable WebUI directories")
        paths_match = workspace == state
        workspace_is_below_state = workspace in state.parents
        state_is_below_workspace = state in workspace.parents
        if any((paths_match, workspace_is_below_state, state_is_below_workspace)):
            raise ValueError("Builder Workspace and WebUI state directory must not overlap")
        return self.model_copy(
            update={
                "built_in_solution_root": built_in,
                "workspace_root": workspace,
                "state_root": state,
            }
        )


class WebBuildStore:
    """Small single-process JSON store for user-visible build state."""

    def __init__(self, root: Path) -> None:
        self._root = root
        self._jobs = root / "jobs"
        io_path(self._jobs).mkdir(parents=True, exist_ok=True)
        self._records: dict[str, dict[str, Any]] = {}
        for path in io_path(self._jobs).glob("*.json"):
            try:
                value = json.loads(path.read_text(encoding="utf-8"))
                if value.get("status") in {WebBuildStatus.QUEUED, WebBuildStatus.RUNNING}:
                    value.update(
                        status=WebBuildStatus.FAILED,
                        error={
                            "code": "WEB_PROCESS_INTERRUPTED",
                            "message": "WebUI process stopped before the build returned.",
                        },
                        updated_at=_now(),
                    )
                    self._write(value)
                self._records[value["web_session_id"]] = value
            except (OSError, ValueError, KeyError, TypeError):
                continue

    @property
    def records(self):
        return self._records

    def create(self, request: WebBuildRequest) -> dict[str, Any]:
        session_id = uuid.uuid4().hex
        now = _now()
        record: dict[str, Any] = {
            "schema_version": "1.0",
            "web_session_id": session_id,
            "status": WebBuildStatus.QUEUED,
            "created_at": now,
            "updated_at": now,
            "request": request.model_dump(mode="json"),
            "builder_session_id": None,
            "result": None,
            "error": None,
        }
        self._records[session_id] = record
        self._write(record)
        return self.public(record)

    def update(self, session_id: str, **changes: Any) -> dict[str, Any]:
        record = self._records[session_id]
        record.update(changes, updated_at=_now())
        self._write(record)
        return self.public(record)

    def get(self, session_id: str) -> dict[str, Any]:
        try:
            return self.public(self._records[session_id])
        except KeyError as exc:
            raise HTTPException(status_code=404, detail="build session not found") from exc

    def list(self) -> list[dict[str, Any]]:
        records = sorted(self._records.values(), key=lambda item: item["created_at"], reverse=True)
        return [self.public(item, summary=True) for item in records[:100]]

    @staticmethod
    def public(record: dict[str, Any], *, summary: bool = False) -> dict[str, Any]:
        value = json.loads(json.dumps(record))
        if summary:
            value.pop("result", None)
            value.pop("error", None)
            value["build_goal"] = value.pop("request")["build_goal"]
        return value

    def _write(self, record: dict[str, Any]) -> None:
        destination = self._jobs / f"{record['web_session_id']}.json"
        temporary = self._jobs / f".{record['web_session_id']}.tmp"
        io_path(temporary).write_text(json.dumps(record, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        io_path(temporary).replace(io_path(destination))


def _public_result(result: BuildResult) -> dict[str, Any]:
    changes: list[Any] = []
    for item in result.delegations:
        changes.extend(item.changes)
    return {
        "status": result.status.value,
        "recommended_next_action": result.recommended_next_action.value,
        "changes": changes,
        "validations": [
            {
                "check": item.check.value,
                "passed": item.passed,
                "duration_ms": item.duration_ms,
                "summary": item.summary,
            }
            for item in result.validations
        ],
        "input_issues": [item.model_dump(mode="json") for item in result.input_issues],
        "solution_gaps": [item.model_dump(mode="json") for item in result.solution_gaps],
        "unverified_items": result.unverified_items,
        "risks": result.risks,
        "extension_bundle": (
            {
                "extension_id": result.extension_bundle.extension_id,
                "provider_id": result.extension_bundle.provider_id,
                "profiles": result.extension_bundle.profiles,
                "archive_format": result.extension_bundle.archive_format,
            }
            if result.extension_bundle
            else None
        ),
        "artifact_roots": {
            "solution": result.adapted_solution_ref is not None,
            "extension": result.extension_bundle is not None,
            "reports": result.report_ref is not None,
        },
    }


def _public_task_result(record: SchedulingTaskRecord) -> dict[str, Any]:
    evaluation = record.evaluation or (record.evaluation_history[-1] if record.evaluation_history else None)

    def public_evaluation(value: Any) -> dict[str, Any]:
        return {
            "run_id": value.evaluation_run_id,
            "conclusion": value.conclusion.value,
            "progress": value.progress.model_dump(mode="json"),
            "metrics": [item.model_dump(mode="json") for item in value.metrics],
            "findings": [item.model_dump(mode="json") for item in value.findings],
            "cleanup_completed": value.cleanup_completed,
            "environment_polluted": value.environment_polluted,
        }

    return {
        "status": _web_task_status(record),
        "phase": record.phase.value,
        "recommended_next_action": (record.actions[-1].action.kind.value if record.actions else "call_data_factory"),
        "changes": [],
        "validations": [],
        "input_issues": [],
        "solution_gaps": [],
        "unverified_items": [],
        "risks": [record.blocked_reason] if record.blocked_reason else [],
        "extension_bundle": (
            {
                "extension_id": "scheduling-agent-profile-provider",
                "provider_id": "scheduling",
                "profiles": ["direct", "room_participant", "room_host"],
                "archive_format": "zip",
            }
            if record.extension_bundle_ref is not None
            else None
        ),
        "data_factory": (
            {
                "delivery_id": record.delivery.delivery_id,
                "status": getattr(record.delivery.status, "value", record.delivery.status),
                "case_count": record.delivery.case_count,
                "coverage": record.delivery.coverage,
            }
            if record.delivery is not None
            else None
        ),
        "evaluation": (public_evaluation(evaluation) if evaluation is not None else None),
        "evaluation_history": [public_evaluation(item) for item in record.evaluation_history],
        "actions": [item.model_dump(mode="json") for item in record.actions],
        "evaluation_round_count": record.evaluation_round_count,
        "correction_budget_remaining": record.correction_budget_remaining,
        "technical_retry_budget_remaining": record.technical_retry_budget_remaining,
        "artifact_roots": {
            "solution": record.current_solution_ref is not None,
            "extension": record.extension_bundle_ref is not None,
            "reports": evaluation is not None,
        },
    }


def _web_task_status(record: SchedulingTaskRecord) -> str:
    return record.task.status.value.upper().replace("-", "_")


def _to_builder_request(public: WebBuildRequest, settings: WebSettings) -> BuilderRequest:
    return BuilderRequest(
        build_goal=public.build_goal,
        built_in_solution_ref=ResourceRef(uri=str(settings.built_in_solution_root)),
        workspace_root=str(settings.workspace_root),
        relationship_graph_descriptor=RelationshipGraphDescriptor(**public.knowledge_service.model_dump()),
        schedule_system_descriptor=ScheduleSystemDescriptor(**public.schedule_service.model_dump()),
        editable_scope=EditableScope(areas=public.editable_areas),
        local_validation_capability=LocalValidationCapability(
            checks=public.validation_checks,
            timeout_seconds=public.validation_timeout_seconds,
        ),
        business_rules=(BusinessRules(rules=public.business_rules) if public.business_rules else None),
        verify_service_connectivity=public.verify_service_connectivity,
    )


def _to_task_request(
    public: WebBuildRequest,
    settings: WebSettings,
    *,
    task_id: str,
) -> SchedulingTaskCreateRequest:
    builder_request = _to_builder_request(public, settings)
    extension = SchedulingGenerationExtension(
        coverage_targets=tuple(public.evaluation_scenarios),
        identity_refs=tuple(public.evaluation_identity_refs),
        fixture_capabilities=tuple(FixtureActionKind),
        knowledge_probes=tuple(public.evaluation_knowledge_probes),
    )
    generation = SchedulingGenerationRequest(
        builder_task_id=task_id,
        generation_id=f"{task_id}-generation-1",
        goal=public.build_goal,
        reference_time=datetime.now(UTC),
        spec=GenerationSpec(
            task_id=task_id,
            mode=GenerationMode.STRUCTURED_RULE,
            sample_count=public.evaluation_case_count,
            seed=public.evaluation_seed,
            extension=extension,
        ),
        relationship_graph=builder_request.relationship_graph_descriptor,
        schedule_system=builder_request.schedule_system_descriptor,
        business_rules=builder_request.business_rules,
        extension=extension,
    )
    return SchedulingTaskCreateRequest(
        task_id=task_id,
        builder_request=builder_request,
        generation_request=generation,
        acceptance=public.acceptance or _default_acceptance(public.acceptance_threshold),
        benchmark_policy=SchedulingBenchmarkPolicy(
            minimum_total_cases=public.evaluation_minimum_validation_cases,
            minimum_cases_per_scenario=public.evaluation_minimum_cases_per_scenario,
            required_scenarios=tuple(public.evaluation_scenarios),
            confidence_level=public.evaluation_confidence_level,
        ),
        correction_budget=public.correction_budget,
        technical_retry_budget=public.technical_retry_budget,
        max_evaluation_rounds=public.max_evaluation_rounds,
        correction_policy=public.correction_policy,
    )


def _default_acceptance(threshold: float) -> RuleGroup:
    """Return the editable starter profile used only when the user supplies no rules."""

    return RuleGroup(
        logic="all",
        rules=(
            AcceptanceRule(
                metric="scenario_success",
                operator=RuleOperator.GTE,
                threshold=threshold,
            ),
            AcceptanceRule(
                metric="technical_success",
                operator=RuleOperator.EQ,
                threshold=1.0,
            ),
        ),
    )


def _artifact_roots(settings: WebSettings, record: dict[str, Any]) -> dict[str, Path]:
    builder_session_id = record.get("builder_session_id")
    task_id = record.get("task_id")
    result = record.get("result") or {}
    if record.get("status") not in TERMINAL_STATUSES:
        return {}
    if task_id:
        try:
            task_path = require_within(
                settings.workspace_root / "tasks" / task_id / "task.json",
                settings.workspace_root,
            )
            task = SchedulingTaskRecord.model_validate_json(io_path(task_path).read_text(encoding="utf-8"))
            refs = {
                "solution": task.current_solution_ref,
                "extension": task.extension_bundle_ref,
                "reports": task.evaluation.report_ref if task.evaluation else None,
            }
            roots: dict[str, Path] = {}
            for name, ref in refs.items():
                if ref is None:
                    continue
                path = require_within(settings.workspace_root / ref.locator, settings.workspace_root)
                root = path if io_path(path).is_dir() else path.parent
                root_io = io_path(root)
                if root_io.is_dir() and not root_io.is_symlink():
                    roots[name] = root
            return roots
        except (OSError, ValueError, UnsafePathError):
            return {}
    if not builder_session_id:
        return {}
    session = settings.workspace_root / "sessions" / builder_session_id
    roots: dict[str, Path] = {}
    if result.get("artifact_roots", {}).get("solution"):
        roots["solution"] = session / "artifacts" / "adapted-solution"
    if result.get("artifact_roots", {}).get("extension"):
        roots["extension"] = session / "artifacts" / "extension-package"
    if result.get("artifact_roots", {}).get("reports"):
        roots["reports"] = session / "reports"
    return {name: path for name, path in roots.items() if io_path(path).is_dir() and not io_path(path).is_symlink()}


def _list_artifacts(roots: dict[str, Path]) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    for root_name, root in roots.items():
        root_io = io_path(root)
        for path in sorted(root_io.rglob("*")):
            if path.is_symlink():
                continue
            relative = path.relative_to(root_io).as_posix()
            items.append(
                {
                    "root": root_name,
                    "path": relative,
                    "kind": "directory" if path.is_dir() else "file",
                    "size": path.stat().st_size if path.is_file() else None,
                }
            )
            if len(items) >= 2000:
                return items
    return items


def create_web_app(
    *,
    settings: WebSettings | None = None,
    orchestrator: OrchestratorClient | None = None,
    task_orchestrator: TaskOrchestratorClient | None = None,
) -> FastAPI:
    configured = (settings or WebSettings.from_env()).prepare()
    client = orchestrator or SchedulingAgentOrchestrator(SchedulingAgentDeveloper())
    effective_task_orchestrator = task_orchestrator
    if effective_task_orchestrator is None and orchestrator is None:
        evaluation_url = os.getenv("SCHEDULING_EVALUATION_A2A_URL")
        if evaluation_url:
            evaluation_client: Any = _ConfiguredEvaluationClient(evaluation_url)
        else:
            from .evaluation_live import LiveEvaluationClient

            evaluation_client = LiveEvaluationClient(
                configured.workspace_root,
                schedule_url=os.getenv(
                    "SCHEDULING_EVALUATION_SCHEDULE_BASE_URL",
                    LOCAL_EVALUATION_SERVICE_URL,
                ),
                knowledge_url=os.getenv("SCHEDULING_KNOWLEDGE_BASE_URL", LOCAL_KNOWLEDGE_SERVICE_URL),
                auth_url=os.getenv("AUTH_SERVICE_URL", LOCAL_AUTH_SERVICE_URL),
                gateway_url=os.getenv("COLLABORATION_GATEWAY_URL", LOCAL_GATEWAY_SERVICE_URL),
                evaluator_token=os.getenv("SCHEDULING_EVALUATOR_TOKEN"),
            )
        effective_task_orchestrator = SchedulingTaskOrchestrator(
            configured.workspace_root,
            builder=client,
            data_factory=SchedulingDataFactoryProvider(configured.workspace_root),
            evaluation=evaluation_client,
            runtime=CandidateRuntimeController(configured.workspace_root),
        )
    store = WebBuildStore(configured.state_root)
    static_root = Path(__file__).with_name("web")
    app = FastAPI(title="Scheduling Agent Builder WebUI", version="1.0")
    app.state.settings = configured
    app.state.store = store
    app.state.tasks = set()
    app.mount("/assets", StaticFiles(directory=static_root), name="assets")

    async def execute(web_session_id: str, public_request: WebBuildRequest) -> None:
        store.update(web_session_id, status=WebBuildStatus.RUNNING)
        try:
            if effective_task_orchestrator is None:
                result = await client.build(_to_builder_request(public_request, configured))
                store.update(
                    web_session_id,
                    status=result.status.value,
                    builder_session_id=result.builder_session_id,
                    result=_public_result(result),
                )
                return

            task_id = f"web-{web_session_id}"
            record = effective_task_orchestrator.create(_to_task_request(public_request, configured, task_id=task_id))
            store.update(
                web_session_id,
                task_id=task_id,
                phase=record.phase.value,
                result=_public_task_result(record),
            )
            while record.task.status not in {
                TaskStatus.COMPLETED,
                TaskStatus.FAILED,
                TaskStatus.CANCELLED,
                TaskStatus.WAITING_INPUT,
            }:
                try:
                    record = await effective_task_orchestrator.run(task_id)
                except Exception:
                    record = effective_task_orchestrator.status(task_id)
                    store.update(
                        web_session_id,
                        status=_web_task_status(record),
                        phase=record.phase.value,
                        result=_public_task_result(record),
                    )
                    if record.task.status is TaskStatus.RUNNING:
                        await asyncio.sleep(0)
                        continue
                    raise
                store.update(
                    web_session_id,
                    status=_web_task_status(record),
                    phase=record.phase.value,
                    result=_public_task_result(record),
                )
                await asyncio.sleep(0)
        except asyncio.CancelledError:
            store.update(
                web_session_id,
                status=WebBuildStatus.FAILED,
                error={
                    "code": "WEB_TASK_CANCELLED",
                    "message": "Builder background task was cancelled.",
                },
            )
            raise
        except Exception as exc:  # noqa: BLE001 - background task must persist terminal failure
            store.update(
                web_session_id,
                status=WebBuildStatus.FAILED,
                error={
                    "code": "ORCHESTRATOR_FAILED",
                    "message": f"Orchestrator failed: {type(exc).__name__}",
                },
            )

    def task_finished(task: asyncio.Task[Any]) -> None:
        app.state.tasks.discard(task)
        if task.cancelled():
            LOGGER.error("Builder Web background task was cancelled")
            return
        error = task.exception()
        if error is not None:
            LOGGER.error(
                "Builder Web background task exited with an exception",
                exc_info=(type(error), error, error.__traceback__),
            )

    @app.get("/api/v1/health")
    async def health() -> dict[str, Any]:
        return {
            "status": "ok",
            "built_in_solution_ready": io_path(configured.built_in_solution_root).is_dir(),
            "workspace_ready": io_path(configured.workspace_root).is_dir(),
            "task_orchestration_ready": effective_task_orchestrator is not None,
        }

    @app.post("/api/v1/builds", status_code=202)
    async def create_build(request: WebBuildRequest) -> JSONResponse:
        record = store.create(request)
        task = asyncio.create_task(execute(record["web_session_id"], request))
        app.state.tasks.add(task)
        task.add_done_callback(task_finished)
        return JSONResponse(
            status_code=202,
            content={
                **record,
                "events_url": f"/api/v1/builds/{record['web_session_id']}/events",
            },
        )

    @app.get("/api/v1/builds")
    async def list_builds() -> dict[str, Any]:
        return {"items": store.list()}

    @app.get("/api/v1/builds/{web_session_id}")
    async def get_build(web_session_id: str) -> dict[str, Any]:
        return store.get(web_session_id)

    @app.get("/api/v1/builds/{web_session_id}/events")
    async def build_events(web_session_id: str) -> StreamingResponse:
        store.get(web_session_id)

        async def stream():
            last = ""
            heartbeats = 0
            while True:
                record = store.get(web_session_id)
                payload = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
                if payload != last:
                    event = "terminal" if record["status"] in TERMINAL_STATUSES else "snapshot"
                    yield f"event: {event}\ndata: {payload}\n\n"
                    last = payload
                    if event == "terminal":
                        return
                await asyncio.sleep(1)
                heartbeats += 1
                if heartbeats % 15 == 0:
                    yield f'event: heartbeat\ndata: {{"server_time":"{_now()}"}}\n\n'

        return StreamingResponse(
            stream(),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    @app.get("/api/v1/builds/{web_session_id}/artifacts")
    async def list_artifacts(web_session_id: str) -> dict[str, Any]:
        record = store.get(web_session_id)
        return {"items": _list_artifacts(_artifact_roots(configured, record))}

    @app.get("/api/v1/builds/{web_session_id}/artifacts/{root_name}/{relative_path:path}")
    async def download_artifact(web_session_id: str, root_name: str, relative_path: str) -> FileResponse:
        record = store.get(web_session_id)
        roots = _artifact_roots(configured, record)
        root = roots.get(root_name)
        if root is None:
            raise HTTPException(status_code=404, detail="artifact root not found")
        try:
            relative = Path(relative_path)
            if relative.is_absolute() or ".." in relative.parts:
                raise UnsafePathError("invalid artifact path")
            lexical_target = root
            for part in relative.parts:
                lexical_target /= part
                if io_path(lexical_target).is_symlink():
                    raise UnsafePathError("symbolic links are not downloadable")
            target = require_within(lexical_target, root)
        except (OSError, UnsafePathError):
            raise HTTPException(status_code=404, detail="artifact not found") from None
        target_io = io_path(target)
        if not target_io.is_file() or target_io.is_symlink():
            raise HTTPException(status_code=404, detail="artifact not found")
        return FileResponse(target_io, filename=target.name)

    @app.get("/", include_in_schema=False)
    async def index() -> FileResponse:
        return FileResponse(static_root / "index.html")

    return app


def serve_webui() -> None:
    import uvicorn

    settings = WebSettings.from_env()
    uvicorn.run(
        create_web_app(settings=settings),
        host=settings.host,
        port=settings.port,
        log_level="info",
    )
