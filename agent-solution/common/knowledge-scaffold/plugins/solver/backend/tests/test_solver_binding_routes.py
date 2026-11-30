# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Workspace binding administration and readiness endpoints."""

from __future__ import annotations

import secrets
from types import SimpleNamespace

import pytest
from api.auth.auth import AuthManager
from api.testing import TestApplication
from fastapi.testclient import TestClient
from solver_coordination.api.routes import solver_coordination_public_router
from solver_coordination.bindings import DurableSolverBindingResolver
from solver_coordination.connectors.endpoint_policy import EndpointPolicy
from solver_coordination.job_store import SolverJobStore
from solver_coordination.readiness import SolverReadinessProbe
from workspace.workspaces import create_workspace

WORKSPACE = "solver-bindings-synthetic"
ADMIN = "synthetic_global_admin"
OWNER = "synthetic_workspace_owner"
MEMBER = "synthetic_workspace_member"
OUTSIDER = "synthetic_outsider"
GOOD_REF = "secret-ref://solver/primary"
SYNTHETIC_TOKEN = "synthetic-token-never-returned"


def _policy() -> EndpointPolicy:
    return EndpointPolicy(allowed_hosts=("solver.example.net",), allowed_ports=(443,))


def _body(**overrides) -> dict:
    body = {
        "binding_revision_id": "rev-synthetic-a",
        "endpoint": "https://solver.example.net/",
        "connector_type": "ortools",
        "service_api_version": "ortools.solver.v1",
        "service_credential_ref": GOOD_REF,
        "capability_fingerprint": "sha256:" + "a" * 64,
        "allowed_families": {"binary_ordered_route": ["1.0"]},
        "neutral_limits": {"max_payload_bytes": 1024, "max_solve_time_ms": 1000, "max_workers": 1},
        "execution_profile_ref": None,
    }
    body.update(overrides)
    return body


class _Harness:
    def __init__(self, tmp_path, monkeypatch, *, with_service=True, with_probe=True):
        monkeypatch.setenv("PROJECT_ROOT", str(tmp_path / ".onto-runtime"))
        create_workspace("Default synthetic", workspace_id="default-synthetic", set_as_default=True)
        create_workspace(
            "Solver bindings synthetic",
            workspace_id=WORKSPACE,
            owner=OWNER,
            auto_set_default=False,
        )
        from workspace.workspaces import update_workspace

        update_workspace(WORKSPACE, members=[MEMBER])
        self.app = TestApplication()
        self.auth = AuthManager(str(tmp_path / "users.json"), secrets.token_urlsafe(32))
        self.app.state.services["AUTH_MANAGER"] = self.auth
        self.tokens = {}
        self.store = SolverJobStore(tmp_path / "solver-jobs.sqlite3")
        self.resolved_refs = []
        self.probe = None
        if with_service:
            policy = _policy()
            if with_probe:
                resolver = DurableSolverBindingResolver(store=self.store, endpoint_policy=policy)
                self.probe = SolverReadinessProbe(
                    store=self.store,
                    binding_resolver=resolver,
                    credential_available=self._credential_available,
                )
            self.app.state.services["SOLVER_COORDINATION_SERVICE"] = SimpleNamespace(
                store=self.store,
                endpoint_policy=policy,
                readiness=self.probe,
            )
        self.app.include_router(solver_coordination_public_router)
        self.client = TestClient(self.app)

    def _credential_available(self, reference):
        self.resolved_refs.append(reference)
        return reference == GOOD_REF

    def _token(self, username):
        # Users are created on first use: password hashing dominates runtime.
        if username not in self.tokens:
            initial = secrets.token_urlsafe(32) + "Aa1!"
            replacement = secrets.token_urlsafe(32) + "Bb2!"
            self.auth.create_user(username, initial, role="admin" if username == ADMIN else "user")
            user = self.auth.change_password(username, initial, replacement)
            self.tokens[username] = self.auth.issue_token(user)
        return self.tokens[username]

    def headers(self, username=OWNER):
        return {
            "Authorization": "Bearer {}".format(self._token(username)),
            "X-Workspace-Id": WORKSPACE,
        }

    def url(self, name, **params):
        return self.app.url_path_for(name, **params)

    def register(self, username=OWNER, **overrides):
        return self.client.post(
            self.url("register_solver_binding_api"),
            headers=self.headers(username),
            json=_body(**overrides),
        )

    def disable(self, revision, username=OWNER, **kwargs):
        return self.client.post(
            self.url("disable_solver_binding_api", binding_revision_id=revision),
            headers=self.headers(username),
            **kwargs,
        )

    def readiness(self, username=MEMBER):
        return self.client.get(self.url("get_solver_readiness_api"), headers=self.headers(username))

    def listing(self, username=OWNER):
        return self.client.get(self.url("list_solver_bindings_api"), headers=self.headers(username))


@pytest.fixture
def harness(tmp_path, monkeypatch):
    return _Harness(tmp_path, monkeypatch)


def test_owner_registers_and_replays_a_binding_for_the_whole_workspace(harness):
    assert harness.readiness().json()["code"] == "solver_binding_not_configured"

    created = harness.register()
    replay = harness.register(username=ADMIN)

    assert created.status_code == 201
    body = created.json()
    binding = body["binding"]
    assert binding["binding_revision_id"] == "rev-synthetic-a"
    assert binding["status"] == "enabled"
    assert binding["registered_by"] == OWNER
    assert binding["configuration"]["endpoint"] == "https://solver.example.net"
    assert binding["configuration"]["enabled"] is True
    assert binding["configuration"]["service_credential_ref"] == GOOD_REF
    assert body["readiness"] == {"ready": True, "code": None}
    assert replay.status_code == 200
    assert replay.json()["binding"]["registered_by"] == OWNER
    assert SYNTHETIC_TOKEN not in created.text
    assert "token" not in str(binding).lower()
    readiness = harness.readiness()
    assert readiness.status_code == 200
    assert readiness.json() == {"workspace_id": WORKSPACE, "ready": True, "code": None, "reason": None}
    assert harness.store.binding_generation(WORKSPACE) == 1


def test_registration_generates_an_id_when_omitted(harness):
    body = _body()
    body.pop("binding_revision_id")
    body.pop("execution_profile_ref")

    response = harness.client.post(
        harness.url("register_solver_binding_api"), headers=harness.headers(), json=body
    )

    assert response.status_code == 201
    revision = response.json()["binding"]["binding_revision_id"]
    assert revision.startswith("sbr_")
    assert len(revision) == len("sbr_") + 32


def test_conflicting_reregistration_is_rejected(harness):
    assert harness.register().status_code == 201

    conflict = harness.register(capability_fingerprint="sha256:" + "b" * 64)

    assert conflict.status_code == 409
    assert conflict.json()["code"] == "solver_binding_conflict"


@pytest.mark.parametrize(
    "overrides",
    [
        {"binding_revision_id": "connector-binding-unconfigured"},
        {"binding_revision_id": "deployment-default-synthetic"},
        {"binding_revision_id": "-leading-dash"},
        {"binding_revision_id": "x" * 129},
        {"binding_revision_id": 7},
        {"enabled": False},
        {"token": SYNTHETIC_TOKEN},
        {"endpoint": "https://not-allowlisted.example.org"},
        {"service_credential_ref": "plain-token-value"},
        {"connector_type": "vendor"},
        {"neutral_limits": {"max_payload_bytes": 0, "max_solve_time_ms": 1, "max_workers": 1}},
    ],
)
def test_invalid_registrations_return_fixed_texts(harness, overrides):
    response = harness.register(**overrides)

    assert response.status_code == 422
    payload = response.json()
    assert payload["code"] == "solver_binding_invalid"
    assert SYNTHETIC_TOKEN not in response.text
    assert "not-allowlisted" not in response.text
    assert "plain-token-value" not in response.text
    assert harness.store.list_binding_revisions(workspace_id=WORKSPACE) == []


def test_missing_required_field_is_invalid(harness):
    body = _body()
    body.pop("endpoint")

    response = harness.client.post(
        harness.url("register_solver_binding_api"), headers=harness.headers(), json=body
    )

    assert response.status_code == 422
    assert response.json()["code"] == "solver_binding_invalid"


def test_unresolvable_credential_is_accepted_and_reported_by_readiness(harness):
    response = harness.register(service_credential_ref="secret-ref://solver/not-mounted")

    assert response.status_code == 201
    assert response.json()["readiness"] == {"ready": False, "code": "solver_credential_unavailable"}
    member_view = harness.readiness().json()
    assert member_view["code"] == "solver_credential_unavailable"
    assert member_view["reason"]


def test_disable_is_idempotent_and_invalidates_readiness(harness):
    harness.register()
    assert harness.readiness().json()["ready"] is True

    first = harness.disable("rev-synthetic-a", json={"reason": "rotating endpoint"})
    second = harness.disable("rev-synthetic-a", username=ADMIN)

    assert first.status_code == 200
    disabled = first.json()["binding"]
    assert disabled["status"] == "disabled"
    assert disabled["disabled_by"] == OWNER
    assert disabled["disabled_reason"] == "rotating endpoint"
    assert first.json()["readiness"] == {"ready": False, "code": "solver_binding_not_configured"}
    assert second.status_code == 200
    assert second.json()["binding"]["disabled_by"] == OWNER
    assert harness.readiness().json()["code"] == "solver_binding_not_configured"
    # Re-registering the same configuration never re-enables it.
    replay = harness.register()
    assert replay.status_code == 200
    assert replay.json()["binding"]["status"] == "disabled"
    listed = harness.listing().json()
    assert [item["status"] for item in listed["bindings"]] == ["disabled"]


def test_disable_rejects_unknown_revisions_and_long_reasons(harness):
    harness.register()

    missing = harness.disable("rev-missing")
    too_long = harness.disable("rev-synthetic-a", json={"reason": "x" * 201})
    extra = harness.disable("rev-synthetic-a", json={"reason": "ok", "enabled": True})

    assert missing.status_code == 404
    assert missing.json()["code"] == "solver_binding_not_found"
    assert too_long.status_code == 422
    assert too_long.json()["code"] == "solver_binding_invalid"
    assert extra.status_code == 422
    assert harness.store.get_binding_revision("rev-synthetic-a", workspace_id=WORKSPACE)["disabled_at"] is None


def test_rotation_registers_new_then_disables_old(harness):
    harness.register()
    second = harness.register(binding_revision_id="rev-synthetic-b")
    assert second.json()["readiness"] == {"ready": False, "code": "solver_binding_ambiguous"}

    disabled = harness.disable("rev-synthetic-a")

    assert disabled.json()["readiness"] == {"ready": True, "code": None}
    listed = harness.listing(username=ADMIN).json()
    assert [(item["binding_revision_id"], item["status"]) for item in listed["bindings"]] == [
        ("rev-synthetic-a", "disabled"),
        ("rev-synthetic-b", "enabled"),
    ]


def test_members_and_outsiders_cannot_administer_bindings(harness):
    for username in (MEMBER, OUTSIDER):
        for response in (
            harness.register(username=username),
            harness.disable("rev-synthetic-a", username=username),
            harness.listing(username=username),
        ):
            assert response.status_code == 403
    assert harness.readiness(username=MEMBER).status_code == 200
    assert harness.readiness(username=OUTSIDER).status_code == 403
    assert harness.store.list_binding_revisions(workspace_id=WORKSPACE) == []


def test_binding_routes_without_a_service_are_unavailable(tmp_path, monkeypatch):
    harness = _Harness(tmp_path, monkeypatch, with_service=False)

    assert harness.register().status_code == 503
    assert harness.register().json()["code"] == "solver_unavailable"
    assert harness.disable("rev-synthetic-a").status_code == 503
    assert harness.listing().status_code == 503
    readiness = harness.readiness()
    assert readiness.status_code == 200
    assert readiness.json()["ready"] is False
    assert readiness.json()["code"] == "solver_unavailable"


def test_service_without_probe_reports_ready(tmp_path, monkeypatch):
    harness = _Harness(tmp_path, monkeypatch, with_probe=False)

    response = harness.register()

    assert response.status_code == 201
    assert response.json()["readiness"] == {"ready": True, "code": None}
    assert harness.readiness().json()["ready"] is True
