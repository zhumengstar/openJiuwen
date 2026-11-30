# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""HTTP contract of the run observability endpoints."""

from __future__ import annotations

import time
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from api.auth.auth import AuthManager
from api.routes.performance import performance_router
from api.testing import TestApplication
from backend_synthetic_credentials import AUTH_SIGNING_SECRET, BOOTSTRAP_ADMIN_PASSWORD, synthetic_secret
from integration.observability import config as config_module
from integration.observability import lifecycle
from integration.observability.paths import workspace_log_dir
from observability_fact_helpers import summary, write_summaries
from workspace.workspaces import create_workspace

SERVICE_TOKEN = "s" * 32


@pytest.fixture(autouse=True)
def fresh_account_cache(monkeypatch):
    """The account list is cached per process; each test starts without it."""
    from api.routes import performance as performance_routes

    monkeypatch.setattr(
        performance_routes, "_accounts_cache", {"at": float("-inf"), "names": [], "warned_at": float("-inf")}
    )


@pytest.fixture
def app_env(tmp_path, monkeypatch):
    monkeypatch.setenv("PROJECT_ROOT", str(tmp_path / ".onto-runtime"))
    monkeypatch.setenv("MODELING_SERVICE_TOKEN", SERVICE_TOKEN)
    monkeypatch.setattr(config_module, "_current", None)
    monkeypatch.setattr(config_module, "_listeners", [])
    monkeypatch.setattr(lifecycle, "_usage_cache", None)
    create_workspace("Shared", workspace_id="shared", set_as_default=True)
    create_workspace("Private", workspace_id="private", owner="someone-else", enforce_workspace_limit=False)
    now = int(time.time() * 1000)
    write_summaries(workspace_log_dir("shared"), [
        summary("run-shared", workspace_id="shared", start_ms=now - 60_000, user_id="viewer",
                tools={"execute_script": (1, 0, 300)}),
        summary("run-asked", workspace_id="shared", start_ms=now - 50_000, user_id="viewer",
                session_id="session-ask", status="awaiting_input"),
        summary("run-answered", workspace_id="shared", start_ms=now - 40_000, user_id="viewer",
                session_id="session-ask", turn_id=2),
        # Another user's run in a workspace the viewer can access.
        summary("run-admin-shared", workspace_id="shared", start_ms=now - 30_000, user_id="admin",
                model="model-admin-only"),
    ])
    write_summaries(workspace_log_dir("private"), [
        summary("run-private", workspace_id="private", start_ms=now - 60_000, user_id="someone-else",
                session_id="session-p"),
    ])

    app = TestApplication()
    app.state.services["TESTING"] = True
    auth_manager = AuthManager(str(tmp_path / "users.json"), AUTH_SIGNING_SECRET)
    admin = auth_manager.authenticate("admin", BOOTSTRAP_ADMIN_PASSWORD)
    admin = auth_manager.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, "RootStrong123!")
    auth_manager.create_user("viewer", "ReadOnlyStrong123!", role="user")
    auth_manager.create_user("idle-user", "IdleUserStrong123!", role="user")
    viewer = auth_manager.change_password("viewer", "ReadOnlyStrong123!", "ChangedStrong123!")
    app.state.services["AUTH_MANAGER"] = auth_manager
    app.include_router(performance_router)

    def headers(user):
        return {"Authorization": "Bearer {}".format(auth_manager.issue_token(user))}

    return TestClient(app), headers(admin), headers(viewer)


def test_status_is_open_to_users_and_storage_only_to_admins(app_env):
    client, admin, viewer = app_env

    user_body = client.get("/api/local-observability/status", headers=viewer).json()
    admin_body = client.get("/api/local-observability/status", headers=admin).json()

    assert user_body == {"enabled": True, "retention_days": 30}
    assert admin_body["storage"]["used_bytes"] > 0
    assert client.get("/api/local-observability/status").status_code == 401


def test_config_is_admin_only_and_validated(app_env):
    client, admin, viewer = app_env

    assert client.get("/api/local-observability/config", headers=viewer).status_code == 403
    assert client.patch("/api/local-observability/config", headers=viewer, json={"enabled": False}).status_code == 403
    invalid = client.patch("/api/local-observability/config", headers=admin, json={"queue_max_events": 1})
    assert invalid.status_code == 400
    assert client.patch("/api/local-observability/config", headers=admin, json={}).status_code == 400

    saved = client.patch("/api/local-observability/config", headers=admin, json={"retention_days": 7}).json()
    assert (saved["retention_days"], saved["enabled"]) == (7, True)
    assert client.get("/api/local-observability/config", headers=admin).json()["retention_days"] == 7


def test_users_only_read_runs_of_workspaces_they_can_access(app_env):
    client, admin, viewer = app_env

    user_runs = client.get("/api/local-observability/runs?window=1h", headers=viewer).json()
    admin_runs = client.get("/api/local-observability/runs?window=1h", headers=admin).json()
    user_overview = client.get("/api/local-observability/overview?window=1h", headers=viewer).json()

    assert sorted(row["run_id"] for row in user_runs["runs"]) == ["run-answered", "run-asked", "run-shared"]
    assert sorted(row["run_id"] for row in admin_runs["runs"]) == [
        "run-admin-shared", "run-answered", "run-asked", "run-private", "run-shared",
    ]
    assert user_overview["summary"]["run_count"] == 3
    # The unowned default is open to the viewer but not theirs: their runs there
    # count under all workspaces, and the filter lists only their own workspaces.
    assert user_overview["options"]["workspaces"] == []
    assert client.get("/agentic/performance/runs/run-private", headers=viewer).status_code == 404
    private = client.get("/agentic/performance/runs/run-private", headers=admin).json()["run"]
    assert (private["run_id"], private["workspace_name"], private["workspace_owner"]) == ("run-private", "Private", "")


def test_page_sizes_outside_the_range_take_the_nearest_bound(app_env):
    client, _admin, viewer = app_env

    for limit in ("0", "-1"):
        page = client.get("/api/local-observability/runs?window=1h&limit={}".format(limit), headers=viewer).json()
        assert (len(page["runs"]), page["next_cursor"] is not None) == (1, True)
    assert len(client.get("/api/local-observability/runs?window=1h", headers=viewer).json()["runs"]) == 3


def test_users_read_only_their_own_runs_while_admins_read_every_run(app_env):
    client, admin, viewer = app_env

    user_overview = client.get("/api/local-observability/overview?window=1h", headers=viewer).json()
    admin_overview = client.get("/api/local-observability/overview?window=1h", headers=admin).json()
    others = client.get("/api/local-observability/runs?window=1h&user=admin", headers=viewer).json()

    assert user_overview["options"]["users"] == ["viewer"]
    assert "model-admin-only" not in user_overview["options"]["models"]
    assert [row["run_id"] for row in user_overview["recent_runs"]].count("run-admin-shared") == 0
    # A user condition does not apply to non-admin users: they still get their own runs only.
    assert {row["user_id"] for row in others["runs"]} == {"viewer"}
    assert others["filters"]["user"] is None
    assert client.get("/api/local-observability/runs?window=1h&status=failed", headers=viewer).status_code == 400
    assert client.get("/agentic/performance/runs/run-admin-shared", headers=viewer).status_code == 404
    assert client.get("/agentic/performance/runs/run-admin-shared", headers=admin).status_code == 200
    # Every account is offered to the admin, including ones without runs in the window.
    assert {"admin", "viewer", "someone-else", "idle-user"} <= set(admin_overview["options"]["users"])


def test_a_run_that_asked_for_input_links_the_next_run_of_its_session(app_env):
    client, _admin, viewer = app_env

    asked = client.get("/agentic/performance/runs/run-asked", headers=viewer).json()
    answered = client.get("/agentic/performance/runs/run-answered", headers=viewer).json()

    assert (asked["next_run"]["run_id"], asked["next_run"]["status"]) == ("run-answered", "success")
    assert "next_run" not in answered


def test_run_list_passes_drilldown_filters(app_env):
    client, _admin, viewer = app_env

    by_tool = client.get("/api/local-observability/runs?window=1h&tool=execute_script", headers=viewer).json()
    by_status = client.get("/api/local-observability/runs?window=1h&status=error", headers=viewer).json()

    assert by_tool["filters"]["tool"] == "execute_script"
    assert by_tool["total"] == 1
    assert by_status["total"] == 0


def test_disabling_closes_the_pages_but_not_the_modeling_contract(app_env):
    client, admin, viewer = app_env
    assert client.patch("/api/local-observability/config", headers=admin, json={"enabled": False}).status_code == 200

    for path in (
        "/api/local-observability/overview",
        "/api/local-observability/runs",
        "/agentic/performance/runs/run-shared",
    ):
        response = client.get(path, headers=viewer)
        assert response.status_code == 409
        assert response.json()["code"] == "OBSERVABILITY_DISABLED"
    assert client.get("/api/local-observability/status", headers=viewer).json()["enabled"] is False
    modeling = client.get(
        "/agentic/internal/modeling/performance/runs/run-private?session_id=session-p",
        headers={"Authorization": "Bearer " + SERVICE_TOKEN, "X-Workspace-Id": "private"},
    )
    assert modeling.status_code == 200


def test_modeling_fallback_keeps_its_contract(app_env):
    client, _admin, _viewer = app_env
    service = {"Authorization": "Bearer " + SERVICE_TOKEN, "X-Workspace-Id": "private"}

    body = client.get(
        "/agentic/internal/modeling/performance/runs/run-private?session_id=session-p",
        headers=service,
    ).json()

    assert set(body) == {"run_id", "session_id", "status", "tools"}
    assert (body["run_id"], body["session_id"], body["status"]) == ("run-private", "session-p", "success")
    wrong_session = client.get(
        "/agentic/internal/modeling/performance/runs/run-private?session_id=other",
        headers=service,
    )
    assert wrong_session.status_code == 404
    other_workspace = client.get(
        "/agentic/internal/modeling/performance/runs/run-private",
        headers={**service, "X-Workspace-Id": "shared"},
    )
    assert other_workspace.status_code == 404
    forbidden = client.get(
        "/agentic/internal/modeling/performance/runs/run-private",
        headers={
            "Authorization": "Bearer {}".format(synthetic_secret("observability_routes-credential-01")),
            "X-Workspace-Id": "private",
        },
    )
    assert forbidden.status_code == 403


def test_unparsable_numbers_are_rejected_rather_than_widening_the_query(app_env):
    client, _admin, viewer = app_env

    for name, value in (("from", "yesterday"), ("to", "1e3"), ("min_ms", "fast"), ("limit", "all")):
        response = client.get("/api/local-observability/runs", params={"window": "1h", name: value}, headers=viewer)
        assert response.status_code == 400, name


def test_a_failing_account_listing_is_not_retried_on_every_overview(app_env, monkeypatch):
    from api.routes import performance as performance_routes

    client, admin, _viewer = app_env
    calls = []

    def failing(_request):
        calls.append(1)
        raise RuntimeError("synthetic: auth service down")

    monkeypatch.setattr(
        performance_routes,
        "get_auth_manager",
        lambda request: SimpleNamespace(list_users=lambda: failing(request)),
    )
    for _ in range(3):
        assert client.get("/api/local-observability/overview?window=1h", headers=admin).status_code == 200

    assert len(calls) == 1
