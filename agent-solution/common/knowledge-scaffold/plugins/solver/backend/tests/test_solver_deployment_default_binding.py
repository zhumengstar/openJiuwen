# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

from copy import deepcopy

import pytest
from solver_coordination.assembly import build_solver_coordination_service
from solver_coordination.binding_provisioning import DeploymentDefaultBindingProvisioner
from solver_coordination.bindings import (
    BINDING_INCOMPATIBLE,
    BINDING_NOT_CONFIGURED,
    BINDING_UNAVAILABLE,
    DEPLOYMENT_DEFAULT_REVISION_PREFIX,
    BindingContractError,
    DurableSolverBindingResolver,
)
from solver_coordination.connectors.endpoint_policy import EndpointPolicy
from solver_coordination.connectors.helpers import capability_fingerprint
from solver_coordination.connectors.ortools import OrToolsConnector
from solver_coordination.job_store import SolverJobStore
from solver_coordination.readiness import CREDENTIAL_UNAVAILABLE, SolverReadinessProbe

_ENDPOINT = "http://service.example.net:8080"
_CREDENTIAL_REF = "secret-ref://solver/connector-a"
_ROUTE_IDENTITY = {
    "operation_key": "solve_route",
    "problem_family": "binary_ordered_route",
    "family_version": "1.0",
}
_DEFAULT_BINDING_ENVIRONMENT = (
    "SOLVER_BINDING_REVISION_ID",
    "SOLVER_DEFAULT_BINDING_ENABLED",
    "SOLVER_DEFAULT_BINDING_ENDPOINT",
    "SOLVER_SERVICE_CREDENTIAL_REF",
    "SOLVER_SERVICE_ALLOWED_HOSTS",
    "SOLVER_SERVICE_ALLOWED_PORTS",
    "SOLVER_SERVICE_ALLOW_HTTP",
    "SOLVER_SERVICE_ALLOW_LOCALHOST",
)


def _endpoint_policy() -> EndpointPolicy:
    return EndpointPolicy(
        allowed_hosts=("service.example.net",),
        allowed_ports=(8080,),
        allow_http=True,
        allow_localhost=False,
    )


def _service_capabilities(build_digit: str = "1") -> dict:
    return {
        "api_versions": ["ortools.solver.v1"],
        "service": {
            "name": "ortools-solver-service",
            "version": "1.0.0",
            "build": "sha256:" + build_digit * 64,
        },
        "engine": {"name": "ortools-cp-sat", "version": "synthetic"},
        "execution": {
            "async_jobs": True,
            "cancellation": True,
            "prefer_wait": True,
            "job_retention_seconds": 600,
            "max_concurrent_jobs": 1,
        },
        "problem_types": [
            {
                "name": "binary_ordered_route",
                "versions": ["1.0"],
                "features": ["lexicographic_objective"],
                "result_assurances": ["feasible_solution", "best_bound", "gap"],
                "limits": {
                    "max_payload_bytes": 1048576,
                    "max_solve_time_ms": 60000,
                    "max_search_workers": 1,
                },
            }
        ],
    }


class _CapabilityTransport:
    def __init__(self) -> None:
        self.document: dict | None = _service_capabilities()
        self.calls: list[tuple[str, dict, str]] = []

    def request(self, *, method: str, binding: dict, path: str, **_options) -> dict:
        self.calls.append((method, dict(binding), path))
        if self.document is None:
            raise ConnectionError("synthetic solver outage")
        return deepcopy(self.document)


def _fixture(tmp_path):
    store = SolverJobStore(tmp_path / "jobs.sqlite3")
    transport = _CapabilityTransport()
    connector = OrToolsConnector(transport=transport)
    provisioner = DeploymentDefaultBindingProvisioner(
        store=store,
        connector=connector,
        endpoint=_ENDPOINT,
        credential_ref=_CREDENTIAL_REF,
        endpoint_policy=_endpoint_policy(),
    )
    resolver = DurableSolverBindingResolver(
        store=store,
        endpoint_policy=_endpoint_policy(),
        default_provisioner=provisioner,
    )
    return store, transport, connector, resolver


def _administrator_configuration(*, enabled: bool) -> dict:
    return {
        "endpoint": _ENDPOINT,
        "connector_type": "ortools",
        "service_api_version": "ortools.solver.v1",
        "service_credential_ref": _CREDENTIAL_REF,
        "capability_fingerprint": "sha256:" + "a" * 64,
        "allowed_families": {"binary_ordered_route": ["1.0"]},
        "neutral_limits": {
            "max_payload_bytes": 1048576,
            "max_solve_time_ms": 60000,
            "max_workers": 1,
        },
        "execution_profile_ref": None,
        "enabled": enabled,
    }


def _revision_ids(store: SolverJobStore, workspace_id: str = "workspace-a") -> list[str]:
    records = store.list_binding_revisions(workspace_id=workspace_id)
    return [record["binding_revision_id"] for record in records]


def test_default_binding_registers_one_live_revision_for_an_empty_scope(tmp_path):
    store, transport, connector, resolver = _fixture(tmp_path)

    first = resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
    second = resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)

    assert first == second
    assert first["binding_revision_id"].startswith(DEPLOYMENT_DEFAULT_REVISION_PREFIX)
    assert _revision_ids(store) == [first["binding_revision_id"]]
    configuration = first["configuration"]
    live = connector.capabilities(binding=configuration)
    assert configuration["capability_fingerprint"] == capability_fingerprint(live)
    assert configuration["neutral_limits"] == {
        "max_payload_bytes": 1048576,
        "max_solve_time_ms": 60000,
        "max_workers": 1,
    }
    assert configuration["endpoint"] == _ENDPOINT
    assert configuration["service_credential_ref"] == _CREDENTIAL_REF
    assert transport.calls[0] == (
        "GET",
        {"endpoint": _ENDPOINT, "service_credential_ref": _CREDENTIAL_REF},
        "/api/v1/capabilities",
    )
    connector.assert_binding_capabilities(configuration, required_capabilities=("lexicographic_objective",))


def test_default_binding_adds_a_revision_when_the_live_service_changes(tmp_path):
    store, transport, _connector, resolver = _fixture(tmp_path)
    original = resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)

    transport.document = _service_capabilities(build_digit="2")
    upgraded = resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)

    assert upgraded["binding_revision_id"] != original["binding_revision_id"]
    assert sorted(_revision_ids(store)) == sorted(
        [original["binding_revision_id"], upgraded["binding_revision_id"]]
    )
    stored = store.get_binding_revision(original["binding_revision_id"], workspace_id="workspace-a")
    assert stored["configuration"] == original["configuration"]


def test_default_binding_is_scoped_to_each_workspace(tmp_path):
    store, _transport, _connector, resolver = _fixture(tmp_path)

    resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)

    assert len(_revision_ids(store)) == 1
    assert _revision_ids(store, "workspace-b") == []

    resolver.resolve(workspace_id="workspace-b", **_ROUTE_IDENTITY)

    assert len(_revision_ids(store, "workspace-b")) == 1


@pytest.mark.parametrize("enabled", [True, False])
def test_any_administrator_revision_takes_over_the_scope(tmp_path, enabled):
    store, transport, _connector, resolver = _fixture(tmp_path)
    store.register_connector_binding_revision(
        workspace_id="workspace-a",
        binding_revision_id="binding-revision-admin",
        configuration=_administrator_configuration(enabled=enabled),
        endpoint_policy=_endpoint_policy(),
    )

    if enabled:
        resolved = resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
        assert resolved["binding_revision_id"] == "binding-revision-admin"
    else:
        with pytest.raises(BindingContractError) as excinfo:
            resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
        assert excinfo.value.code == BINDING_NOT_CONFIGURED
    assert transport.calls == []
    assert _revision_ids(store) == ["binding-revision-admin"]


def test_administrator_revision_replaces_an_earlier_default_binding(tmp_path):
    store, _transport, _connector, resolver = _fixture(tmp_path)
    resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
    store.register_connector_binding_revision(
        workspace_id="workspace-a",
        binding_revision_id="binding-revision-admin",
        configuration=_administrator_configuration(enabled=True),
        endpoint_policy=_endpoint_policy(),
    )

    resolved = resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)

    assert resolved["binding_revision_id"] == "binding-revision-admin"


def test_default_revisions_stop_resolving_when_the_switch_is_off(tmp_path):
    store, _transport, _connector, resolver = _fixture(tmp_path)
    resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
    switched_off = DurableSolverBindingResolver(store=store, endpoint_policy=_endpoint_policy())

    with pytest.raises(BindingContractError) as excinfo:
        switched_off.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
    assert excinfo.value.code == BINDING_NOT_CONFIGURED


def test_default_binding_fails_closed_when_the_live_service_is_unavailable(tmp_path):
    store, transport, _connector, resolver = _fixture(tmp_path)
    transport.document = None

    with pytest.raises(BindingContractError, match="unavailable") as excinfo:
        resolver.resolve(workspace_id="workspace-a", **_ROUTE_IDENTITY)
    assert excinfo.value.code == BINDING_UNAVAILABLE
    assert _revision_ids(store) == []


def test_default_binding_requires_dynamic_selection(tmp_path):
    store, _transport, connector, _resolver = _fixture(tmp_path)
    provisioner = DeploymentDefaultBindingProvisioner(
        store=store,
        connector=connector,
        endpoint=_ENDPOINT,
        credential_ref=_CREDENTIAL_REF,
        endpoint_policy=_endpoint_policy(),
    )

    with pytest.raises(BindingContractError, match="dynamic selection"):
        DurableSolverBindingResolver(
            store=store,
            revision_id="binding-revision-pinned",
            endpoint_policy=_endpoint_policy(),
            default_provisioner=provisioner,
        )


@pytest.mark.parametrize(
    ("endpoint", "credential_ref", "message"),
    [
        ("http://plain.example.com:8080", _CREDENTIAL_REF, "allowlist"),
        (_ENDPOINT, "token-value", "credential reference"),
    ],
)
def test_default_binding_rejects_unsafe_deployment_settings(tmp_path, endpoint, credential_ref, message):
    with pytest.raises(BindingContractError, match=message):
        DeploymentDefaultBindingProvisioner(
            store=SolverJobStore(tmp_path / "jobs.sqlite3"),
            connector=OrToolsConnector(transport=_CapabilityTransport()),
            endpoint=endpoint,
            credential_ref=credential_ref,
            endpoint_policy=_endpoint_policy(),
        )


def _readiness_probe(store, resolver, *, credential_ref: str = _CREDENTIAL_REF) -> SolverReadinessProbe:
    return SolverReadinessProbe(
        store=store,
        binding_resolver=resolver,
        credential_available=lambda reference: reference == credential_ref,
    )


def _operation_code(probe: SolverReadinessProbe, *, problem_family: str = "binary_ordered_route.v1") -> str:
    capability = {"operation_key": "solve_route", "problem_family": problem_family}
    report = probe.check(workspace_id="workspace-a", capabilities=(capability,))
    return report.operations["solve_route"].code


def test_readiness_reports_the_default_binding_ready_without_contacting_the_service(tmp_path):
    store, transport, _connector, resolver = _fixture(tmp_path)
    probe = _readiness_probe(store, resolver)

    assert _operation_code(probe) == ""
    assert probe.workspace_readiness("workspace-a").ready is True
    assert transport.calls == []
    assert _revision_ids(store) == []


def test_readiness_classifies_the_default_binding_locally(tmp_path):
    store, _transport, _connector, resolver = _fixture(tmp_path)

    assert _operation_code(_readiness_probe(store, resolver), problem_family="other_family.v1") == BINDING_INCOMPATIBLE
    missing_credential = _readiness_probe(store, resolver, credential_ref="secret-ref://solver/other")
    assert _operation_code(missing_credential) == CREDENTIAL_UNAVAILABLE
    assert missing_credential.workspace_readiness("workspace-a").code == CREDENTIAL_UNAVAILABLE


def test_readiness_follows_an_administrator_revision_over_the_default(tmp_path):
    store, _transport, _connector, resolver = _fixture(tmp_path)
    store.register_connector_binding_revision(
        workspace_id="workspace-a",
        binding_revision_id="binding-revision-admin",
        configuration=_administrator_configuration(enabled=False),
        endpoint_policy=_endpoint_policy(),
    )
    probe = _readiness_probe(store, resolver)

    assert _operation_code(probe) == BINDING_NOT_CONFIGURED
    assert probe.workspace_readiness("workspace-a").code == BINDING_NOT_CONFIGURED


def _clear_default_binding_environment(monkeypatch) -> None:
    for name in _DEFAULT_BINDING_ENVIRONMENT:
        monkeypatch.delenv(name, raising=False)


def _enable_default_binding(monkeypatch) -> None:
    _clear_default_binding_environment(monkeypatch)
    monkeypatch.setenv("SOLVER_DEFAULT_BINDING_ENABLED", "true")
    monkeypatch.setenv("SOLVER_DEFAULT_BINDING_ENDPOINT", "https://solver.example.com:8443")
    monkeypatch.setenv("SOLVER_SERVICE_CREDENTIAL_REF", "secret://solver/primary")
    monkeypatch.setenv("SOLVER_SERVICE_ALLOWED_HOSTS", "solver.example.com")
    monkeypatch.setenv("SOLVER_SERVICE_ALLOWED_PORTS", "8443")


def test_runtime_assembly_keeps_the_default_binding_off_by_default(tmp_path, monkeypatch):
    _clear_default_binding_environment(monkeypatch)

    service = build_solver_coordination_service(runtime_root=tmp_path)

    assert service.binding_resolver.default_provisioner is None


def test_runtime_assembly_wires_the_default_binding_to_the_live_connector(tmp_path, monkeypatch):
    _enable_default_binding(monkeypatch)

    service = build_solver_coordination_service(runtime_root=tmp_path)

    provisioner = service.binding_resolver.default_provisioner
    assert provisioner.connector is service.job_orchestrator.backend
    assert provisioner.store is service.store
    assert provisioner.endpoint == "https://solver.example.com:8443"
    assert provisioner.credential_ref == "secret://solver/primary"
    assert provisioner.endpoint_policy is service.endpoint_policy
    assert service.readiness.binding_resolver is service.binding_resolver


@pytest.mark.parametrize(
    ("override", "error", "message"),
    [
        (("SOLVER_DEFAULT_BINDING_ENABLED", "sometimes"), RuntimeError, "true or false"),
        (("SOLVER_DEFAULT_BINDING_ENDPOINT", ""), RuntimeError, "SOLVER_DEFAULT_BINDING_ENDPOINT"),
        (("SOLVER_SERVICE_CREDENTIAL_REF", ""), RuntimeError, "SOLVER_SERVICE_CREDENTIAL_REF"),
        (("SOLVER_DEFAULT_BINDING_ENDPOINT", "https://other.example.com:8443"), BindingContractError, "allowlist"),
        (("SOLVER_BINDING_REVISION_ID", "binding-revision-pinned"), BindingContractError, "dynamic selection"),
    ],
)
def test_runtime_assembly_rejects_an_incomplete_default_binding(
    tmp_path,
    monkeypatch,
    override,
    error,
    message,
):
    _enable_default_binding(monkeypatch)
    name, value = override
    monkeypatch.setenv(name, value)

    with pytest.raises(error, match=message):
        build_solver_coordination_service(runtime_root=tmp_path)
