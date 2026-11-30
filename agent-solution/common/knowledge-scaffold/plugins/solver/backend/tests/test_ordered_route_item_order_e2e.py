# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Batch order must survive the sorted-key copies made on every solver boundary.

Canonical JSON (artifact store, job store, engine attempt store) sorts mapping
keys, so batch IDs such as BATCH_10 precede BATCH_2 in every persisted or wire
copy of a candidate assignment.  These tests drive the real engine evaluation
on such copies; all identifiers and values are synthetic.
"""

from __future__ import annotations

import json
from datetime import datetime, timezone
from typing import Any, Mapping

from backend_synthetic_credentials import synthetic_secret
from solver_coordination.candidate_results import (
    CandidateResultsArtifact,
    build_candidate_results,
)
from solver_coordination.canonical import (
    canonical_json_bytes,
    json_schema_digest,
    sha256_digest,
)
from solver_coordination.compiler import ProblemIRCompiler
from solver_coordination.contracts import NormalizedInput, ProblemIR, SolverResult
from solver_coordination.fact_snapshot import FactSnapshotBuilder
from solver_coordination.input_binding import SolverInputBinder
from solver_coordination.job_orchestrator import DurableJobOrchestrator
from solver_coordination.job_store import SolverJobStore
from solver_coordination.presentation import ProfilePresentationService
from solver_coordination.problem_families.candidate_selection import (
    CandidateSelectionAdapter,
)
from solver_coordination.problem_families.registry import ProblemFamilyRegistry
from solver_coordination.profiles import build_default_solver_profile_registry
from solver_coordination.result_projection import AuthoritativeResultProjector
from solver_coordination.service import SolverCoordinationService
from solver_coordination.verification.ordered_binary_route import (
    OrderedBinaryRouteIndependentVerifier,
)
from solver_coordination.verification.profile_dispatch import ProfileDispatchVerifier
from solver_coordination.verification.service import (
    ContentAddressedSolverArtifactStore,
    IndependentVerificationService,
)

from ortools_service.engine.refinery_route import solve_refinery_ordered_route
from ortools_service.result_serializer import serialize_result
from ortools_service.tests.test_refinery_route_engine import _context as _synthetic_solver_context

WORKSPACE = "workspace-synthetic"
OWNER = "owner-synthetic"
RUN_ID = "run-synthetic-route"
PACKAGE_ID = "package-synthetic-route"
PACKAGE_REVISION = "revision-synthetic-route"
OPERATION_KEY = "solve_synthetic_route"
CONTRACT_DIGEST = "sha256:" + "b" * 64
# Sorted order is BATCH_1, BATCH_10, BATCH_11, BATCH_2, ... while batch order is 1..11.
ITEM_IDS = tuple("BATCH_{}".format(index) for index in range(1, 12))
EXPECTED_CANDIDATE = "OPTION_0_TO_OPTION_1_K0002"
EXPECTED_ROUTES = ["DESTINATION_A"] * 2 + ["DESTINATION_B"] * 9
_OBJECTIVES = (
    {"metric": "primary_score", "sense": "maximize"},
    {"metric": "transition_count", "sense": "minimize"},
    {"metric": "safety_margin", "sense": "maximize"},
    {"metric": "candidate_rank", "sense": "minimize"},
)
_ITEM_FIELDS = ("item_order", "item_id", "crude_origin", "quantity_wan_tons", "process_days")
INPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "plan_month": {"type": "string", "minLength": 7, "maxLength": 7},
        "diesel_unit_no": {"type": "string", "minLength": 1},
        "items": {
            "type": "array",
            "minItems": 1,
            "maxItems": 64,
            "items": {
                "type": "object",
                "properties": {
                    "item_order": {"type": "integer", "minimum": 1},
                    "item_id": {"type": "string", "minLength": 1},
                    "crude_origin": {"type": "string", "minLength": 1},
                    "quantity_wan_tons": {"type": "string", "minLength": 1},
                    "process_days": {"type": "string", "minLength": 1},
                },
                "required": list(_ITEM_FIELDS),
                "additionalProperties": False,
            },
        },
    },
    "required": ["plan_month", "diesel_unit_no", "items"],
    "additionalProperties": False,
}
RESULT_SCHEMA = {
    "type": "object",
    "properties": {"candidate_id": {"type": "string", "minLength": 1, "maxLength": 128}},
    "required": ["candidate_id"],
    "additionalProperties": {"type": "string", "enum": ["OPTION_0", "OPTION_1"]},
    "minProperties": 2,
    "maxProperties": 65,
}


def _fixed_clock() -> datetime:
    return datetime(2026, 8, 17, tzinfo=timezone.utc)


def _sorted_copy(payload: Mapping[str, Any]) -> dict[str, Any]:
    """Reload a payload the way persisted artifacts and wire documents arrive."""

    return json.loads(canonical_json_bytes(payload))


def _arguments() -> dict[str, Any]:
    items = []
    for item_order, item_id in enumerate(ITEM_IDS, start=1):
        items.append(
            {
                "item_order": item_order,
                "item_id": item_id,
                "crude_origin": "SYNTHETIC_FEED_A" if item_order <= 2 else "SYNTHETIC_FEED_B",
                # 0.01 wan tons equals the 100 tons used by the synthetic domain context.
                "quantity_wan_tons": "0.01",
                "process_days": "1.00",
            }
        )
    return {"plan_month": "2099-03", "diesel_unit_no": "2#", "items": items}


def _route_facts() -> dict[str, Any]:
    # These locked metrics restate the synthetic domain context: batches 1-2
    # earn 1000 on OPTION_0 and 100 on OPTION_1, later batches the reverse,
    # and the special tanks keep a 50% inventory margin.
    items = {}
    for item_order, item_id in enumerate(ITEM_IDS, start=1):
        favoured, other = ("1000.00", "100.00") if item_order <= 2 else ("100.00", "1000.00")
        items[item_id] = {
            "OPTION_0": {"primary_score": favoured, "load": "0.00", "safety": "50.00"},
            "OPTION_1": {"primary_score": other, "load": "0.00", "safety": "50.00"},
        }
    return {
        "metric_scale": 100,
        "rounding": "ROUND_HALF_EVEN",
        "capacity_limit": "100.00",
        "items": items,
    }


def _facts() -> list[dict[str, Any]]:
    return [
        {"name": "route_metrics", "value": _route_facts()},
        {
            "name": "refinery_route_context",
            "value": _synthetic_solver_context(month="2099-03", item_ids=ITEM_IDS),
        },
    ]


def _model() -> dict[str, Any]:
    return {
        "profile_id": "ordered_binary_route.v1",
        "required_facts": ["route_metrics", "refinery_route_context"],
        "display_mapping": {"OPTION_0": "DESTINATION_A", "OPTION_1": "DESTINATION_B"},
        "objectives": [dict(objective) for objective in _OBJECTIVES],
        "text_presentation": {
            "kind": "ordered_route_plan_zh.v1",
            "process_name": "合成加工装置",
            "stream_name": "合成中间物流",
        },
    }


def _capability() -> dict[str, Any]:
    model = _model()
    return {
        "package_id": PACKAGE_ID,
        "package_revision": PACKAGE_REVISION,
        "operation_key": OPERATION_KEY,
        "decision_model_id": "model-synthetic-route",
        "problem_family": "candidate_selection.v1",
        "contract_digest": CONTRACT_DIGEST,
        "validator_revision": "verifier-synthetic-1",
        "input_schema": INPUT_SCHEMA,
        "result_schema": RESULT_SCHEMA,
        "result_schema_digest": json_schema_digest(RESULT_SCHEMA),
        "decision_model": model,
        "decision_model_digest": sha256_digest(model),
    }


def _expected_lines() -> list[str]:
    lines = []
    for item_order, route in enumerate(EXPECTED_ROUTES, start=1):
        origin = "SYNTHETIC_FEED_A" if item_order <= 2 else "SYNTHETIC_FEED_B"
        lines.append(
            "第 {} 批：{}，0.01 万吨，周期为 1 天，合成中间物流→{}；".format(item_order, origin, route)
        )
    return lines


def _engine_solver_result(problem: ProblemIR) -> SolverResult:
    """Solve a sorted wire copy with the real engine, mirroring the OR-Tools connector."""

    payload = problem.to_dict()
    data = _sorted_copy(
        {
            "decision_space": payload["decision_space"],
            "parameters": payload["parameters"],
            "constraints": payload["constraints"],
            "objectives": payload["objectives"],
            "limits": payload["limits"],
        }
    )
    engine_result = solve_refinery_ordered_route(
        {
            "schema_version": "solver.problem.v1",
            "problem_family": "binary_ordered_route",
            "family_version": "1.0",
            "payload": data,
        },
        solve_time_ms=10_000,
        workers=1,
    )
    # The engine attempt store persists every result as sorted canonical JSON.
    result = _sorted_copy(
        serialize_result(
            job_id="job_SYNTHETIC0001",
            request_id="req_SYNTHETIC0001",
            problem={"type": "binary_ordered_route", "version": "1.0"},
            engine_result=engine_result,
            service_build="sha256:" + "0" * 64,
        )
    )
    return SolverResult(
        problem_id=problem.problem_id,
        status=result["solve_outcome"],
        assignment=result["assignments"],
        objective_values=result["objective_values"],
        diagnostics=({"kind": "connector_assurance", **result["assurance"]},),
        engine={"name": result["engine"]["name"], "version": result["engine"]["version"]},
    )


def _expected_sequence(candidate_id: str) -> list[str]:
    count = len(ITEM_IDS)
    if candidate_id == "ALL_0":
        return ["OPTION_0"] * count
    if candidate_id == "ALL_1":
        return ["OPTION_1"] * count
    first, remainder = candidate_id.split("_TO_")
    second, switch_text = remainder.rsplit("_K", 1)
    switch = int(switch_text)
    return [first] * switch + [second] * (count - switch)


def _assert_batch_ordered_candidate_results(payload: Mapping[str, Any]) -> None:
    artifact = CandidateResultsArtifact.from_dict(payload)
    assert artifact.item_ids == ITEM_IDS
    assert artifact.selected_candidate_id == EXPECTED_CANDIDATE
    for row in artifact.candidates:
        assert list(row["assignment"]) == _expected_sequence(row["candidate_id"])


def _assert_batch_ordered_summary(summary: Mapping[str, Any]) -> None:
    assert summary["candidate_id"] == EXPECTED_CANDIDATE
    assert [item["item_id"] for item in summary["items"]] == list(ITEM_IDS)
    assert [item["route"] for item in summary["items"]] == EXPECTED_ROUTES
    assert list(summary["lines"]) == _expected_lines()


def test_engine_backed_chain_keeps_batch_order_on_persisted_copies():
    values = _arguments()
    normalized_input = NormalizedInput(operation_key=OPERATION_KEY, values=values)
    fact_snapshot = FactSnapshotBuilder().build(
        workspace_id=WORKSPACE,
        owner_id=OWNER,
        package_id=PACKAGE_ID,
        package_revision=PACKAGE_REVISION,
        normalized_input=normalized_input,
        facts=_facts(),
        bindings={"solver_binding_revision": "binding-synthetic-1"},
        as_of="2026-08-17T00:00:00+00:00",
        source_evidence=({"kind": "synthetic_locked_fixture"},),
        required_facts=("refinery_route_context", "route_metrics"),
    )
    capability = _capability()
    profiles = build_default_solver_profile_registry()
    compiler = ProblemIRCompiler(registry=ProblemFamilyRegistry([CandidateSelectionAdapter(profiles)]))
    problem = compiler.compile(
        capability=capability,
        normalized_input=normalized_input,
        fact_snapshot=fact_snapshot,
    )
    persisted_problem = ProblemIR(**_sorted_copy(problem.to_dict()))
    persisted_candidate = persisted_problem.parameters["candidate_selection"]["candidates"][0]
    assert tuple(persisted_candidate["assignment"]) != ITEM_IDS
    solver_result = _engine_solver_result(persisted_problem)
    assert solver_result.assignment["candidate_id"] == EXPECTED_CANDIDATE

    artifacts = []
    for frozen_problem in (problem, persisted_problem):
        verification = OrderedBinaryRouteIndependentVerifier().verify(
            problem=frozen_problem,
            capability=capability,
            normalized_input=normalized_input,
            fact_snapshot=fact_snapshot,
            solver_result=solver_result,
        )
        assert verification.status == "verified"
        assert verification.optimality == "proven_optimal"
        artifact = build_candidate_results(
            problem=frozen_problem,
            capability=capability,
            normalized_input=normalized_input,
            solver_result=solver_result,
            verification=verification,
        )
        _assert_batch_ordered_candidate_results(artifact.to_dict())
        artifacts.append(artifact)
        summary = ProfilePresentationService(profiles).present(
            capability=capability,
            normalized_input=normalized_input,
            solver_result=solver_result,
            verification=verification,
        )
        _assert_batch_ordered_summary(summary)
    assert artifacts[0].digest == artifacts[1].digest


class _CapabilityResolver:
    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def resolve(self, **kwargs):
        assert kwargs["workspace_id"] == WORKSPACE
        return _capability()


class _FactResolver:
    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def resolve(self, **kwargs):
        assert kwargs["required_facts"] == ("refinery_route_context", "route_metrics")
        return {
            "facts": _facts(),
            "bindings": {"solver_binding_revision": "binding-synthetic-1"},
            "as_of": "2026-08-17T00:00:00Z",
            "source_evidence": [{"kind": "synthetic_fixture", "ref": "fact-source-synthetic"}],
        }


class _FailIfCalledFactResolver:
    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def resolve(self, **kwargs):
        raise AssertionError("recovery must reuse the frozen fact snapshot")


class _BindingResolver:
    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def resolve(self, **kwargs):
        return {
            "binding_revision_id": "binding-synthetic-1",
            "configuration": {
                "endpoint": "https://solver.example.net",
                "connector_type": "ortools",
                "service_api_version": "ortools.solver.v1",
                "service_credential_ref": "secret://solver/synthetic",
                "capability_fingerprint": "sha256:" + "a" * 64,
                "allowed_families": {"binary_ordered_route": ["1.0"]},
                "neutral_limits": {
                    "max_payload_bytes": 1048576,
                    "max_solve_time_ms": 60000,
                    "max_workers": 1,
                },
                "execution_profile_ref": None,
                "enabled": True,
            },
        }


class _EngineBackedBackend:
    """Connector double whose result comes from the real engine evaluation."""

    def __init__(self, *, status: str = "completed_optimal") -> None:
        self.status = status
        self.submitted: list[ProblemIR] = []
        self.solver_result: SolverResult | None = None

    def submit(self, *, problem, idempotency_key, deadline):
        del idempotency_key, deadline
        self.submitted.append(problem)
        self.solver_result = _engine_solver_result(problem)
        return {"job_id": "backend-job-synthetic", "status": "running"}

    def poll(self, *, job_id):
        return {"job_id": job_id, "status": self.status, "progress": {"percent": 100}}

    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def cancel(self, *, job_id):
        return {"job_id": job_id, "status": "cancelled"}

    def result(self, *, job_id):
        del job_id
        return self.solver_result


def _service(root, backend: _EngineBackedBackend) -> SolverCoordinationService:
    store = SolverJobStore(root / "jobs.sqlite3")
    profiles = build_default_solver_profile_registry()
    orchestrator = DurableJobOrchestrator(
        store=store,
        backend=backend,
        idempotency_secret=synthetic_secret("ordered_route_item_order-credential-01").encode("utf-8"),
        lease_owner="worker-synthetic",
        clock=_fixed_clock,
    )
    return SolverCoordinationService(
        capability_resolver=_CapabilityResolver(),
        binding_resolver=_BindingResolver(),
        fact_resolver=_FactResolver(),
        input_binder=SolverInputBinder(),
        snapshot_builder=FactSnapshotBuilder(),
        compiler=ProblemIRCompiler(registry=ProblemFamilyRegistry([CandidateSelectionAdapter(profiles)])),
        job_orchestrator=orchestrator,
        verifier=IndependentVerificationService(verifier=ProfileDispatchVerifier(profiles)),
        artifact_store=ContentAddressedSolverArtifactStore(root / "artifacts"),
        result_projector=AuthoritativeResultProjector(),
        clock=_fixed_clock,
        deadline_seconds=30,
        max_polls=3,
        sleep=lambda _seconds: None,
        presenter=ProfilePresentationService(profiles),
        candidate_results_builder=build_candidate_results,
    )


def _start(service: SolverCoordinationService) -> dict[str, Any]:
    return service.start_or_resume(
        workspace_id=WORKSPACE,
        owner_id=OWNER,
        run_id=RUN_ID,
        turn_id=1,
        tool_call_id="tool-call-synthetic-route",
        card_name="solve_synthetic_route_aaaaaaaa",
        package_id=PACKAGE_ID,
        package_revision=PACKAGE_REVISION,
        operation_key=OPERATION_KEY,
        contract_digest=CONTRACT_DIGEST,
        schema_digest=json_schema_digest(INPUT_SCHEMA),
        arguments=_arguments(),
        progress_callback=lambda _type, _payload: None,
    )


def _candidate_results_payload(service: SolverCoordinationService, outcome: Mapping[str, Any]):
    return service.artifact_store.get(outcome["candidate_results_artifact_ref"])


def test_service_start_and_recovery_publish_batch_ordered_results(tmp_path):
    fresh_backend = _EngineBackedBackend()
    fresh_service = _service(tmp_path / "fresh", fresh_backend)

    fresh = _start(fresh_service)

    assert fresh["status"] == "completed"
    assert fresh["authoritative"] is True
    submitted_candidate = fresh_backend.submitted[0].parameters["candidate_selection"]["candidates"][0]
    assert tuple(submitted_candidate["assignment"]) != ITEM_IDS
    _assert_batch_ordered_summary(fresh["summary"])
    _assert_batch_ordered_candidate_results(_candidate_results_payload(fresh_service, fresh))

    # A crash after submission resumes from the persisted (sorted-key) ProblemIR.
    recovered_backend = _EngineBackedBackend(status="running")
    recovered_service = _service(tmp_path / "recovered", recovered_backend)
    recovered_service.max_polls = 1
    started = _start(recovered_service)
    assert started["status"] == "running"
    recovered_service.fact_resolver = _FailIfCalledFactResolver()
    recovered_backend.status = "completed_optimal"

    recovered = recovered_service.recover_job(started["job_id"], workspace_id=WORKSPACE, owner_id=OWNER)

    assert recovered["status"] == "completed"
    assert recovered["authoritative"] is True
    _assert_batch_ordered_summary(recovered["summary"])
    _assert_batch_ordered_candidate_results(_candidate_results_payload(recovered_service, recovered))
    assert recovered["problem_digest"] == fresh["problem_digest"]
    assert recovered["candidate_results_artifact_digest"] == fresh["candidate_results_artifact_digest"]
