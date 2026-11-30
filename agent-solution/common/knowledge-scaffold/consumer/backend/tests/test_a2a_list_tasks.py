# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Contract tests for the standard ListTasks boundary (A2A 1.0.1 §3.1.4)."""

from __future__ import annotations

from fastapi import HTTPException
from fastapi.testclient import TestClient
from google.protobuf.json_format import ParseDict

from a2a.types.a2a_pb2 import ListTasksResponse

from api.auth.auth import require_authenticated_user
from api.dependencies import require_workspace_id
from api.protocols.a2a.models import A2ATaskSnapshot, A2ATaskState
from api.routes import a2a as a2a_routes
from test_a2a_standard_routes import _app


_V1_HEADERS = {"A2A-Version": "1.0"}


def _view(
    task_id: str,
    *,
    session_id: str = "context_demo",
    state: A2ATaskState = A2ATaskState.COMPLETED,
    updated_at: str | None = None,
) -> A2ATaskSnapshot:
    return A2ATaskSnapshot(
        id=task_id,
        session_id=session_id,
        state=state,
        updated_at=updated_at,
    )


class _ListService:
    def __init__(self, views):
        self.views = list(views)

    async def list_tasks(self):
        return list(self.views)


def _client_with_views(monkeypatch, views):
    service = _ListService(views)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)
    return TestClient(_app())


def test_list_tasks_returns_tasks_sorted_by_status_timestamp_desc(monkeypatch):
    views = [
        _view("task_old", updated_at="2026-09-10T09:00:00Z"),
        _view("task_new", updated_at="2026-09-10T11:00:00Z"),
        _view("task_mid", updated_at="2026-09-10T10:00:00Z"),
    ]
    client = _client_with_views(monkeypatch, views)

    response = client.get("/a2a/rest/tasks", headers=_V1_HEADERS)

    assert response.status_code == 200
    body = response.json()
    assert [task["id"] for task in body["tasks"]] == [
        "task_new",
        "task_mid",
        "task_old",
    ]
    first = body["tasks"][0]
    assert first["contextId"] == "context_demo"
    assert first["status"]["state"] == "TASK_STATE_COMPLETED"
    assert first["status"]["timestamp"] == "2026-09-10T11:00:00Z"
    # historyLength default false: history and artifacts are omitted entirely.
    assert "history" not in first
    assert "artifacts" not in first
    # nextPageToken MUST always be present; empty string on the final page.
    assert body["nextPageToken"] == ""
    assert body["pageSize"] == 20
    assert body["totalSize"] == 3
    # The response parses into the official SDK ListTasksResponse proto.
    parsed = ParseDict(body, ListTasksResponse(), ignore_unknown_fields=True)
    assert len(parsed.tasks) == 3
    assert parsed.next_page_token == ""
    assert parsed.page_size == 20
    assert parsed.total_size == 3


def test_list_tasks_paginates_with_opaque_cursor(monkeypatch):
    views = [
        _view("task_a", updated_at="2026-09-10T09:00:00Z"),
        _view("task_b", updated_at="2026-09-10T10:00:00Z"),
        _view("task_c", updated_at="2026-09-10T11:00:00Z"),
    ]
    client = _client_with_views(monkeypatch, views)

    first = client.get(
        "/a2a/rest/tasks", params={"pageSize": 2}, headers=_V1_HEADERS
    )
    assert first.status_code == 200
    first_body = first.json()
    assert [task["id"] for task in first_body["tasks"]] == ["task_c", "task_b"]
    assert first_body["totalSize"] == 3
    assert first_body["pageSize"] == 2
    assert first_body["nextPageToken"]

    second = client.get(
        "/a2a/rest/tasks",
        params={"pageSize": 2, "pageToken": first_body["nextPageToken"]},
        headers=_V1_HEADERS,
    )
    assert second.status_code == 200
    second_body = second.json()
    assert [task["id"] for task in second_body["tasks"]] == ["task_a"]
    assert second_body["totalSize"] == 3
    assert second_body["nextPageToken"] == ""


def test_list_tasks_filters_by_context_id(monkeypatch):
    views = [
        _view("task_a", session_id="context_a", updated_at="2026-09-10T09:00:00Z"),
        _view("task_b", session_id="context_b", updated_at="2026-09-10T10:00:00Z"),
        _view("task_c", session_id="context_a", updated_at="2026-09-10T11:00:00Z"),
    ]
    client = _client_with_views(monkeypatch, views)

    response = client.get(
        "/a2a/rest/tasks", params={"contextId": "context_a"}, headers=_V1_HEADERS
    )

    assert response.status_code == 200
    body = response.json()
    assert [task["id"] for task in body["tasks"]] == ["task_c", "task_a"]
    assert body["totalSize"] == 2


def test_list_tasks_filters_by_status(monkeypatch):
    views = [
        _view("task_done", state=A2ATaskState.COMPLETED, updated_at="2026-09-10T09:00:00Z"),
        _view("task_failed", state=A2ATaskState.FAILED, updated_at="2026-09-10T10:00:00Z"),
    ]
    client = _client_with_views(monkeypatch, views)

    failed = client.get(
        "/a2a/rest/tasks", params={"status": "TASK_STATE_FAILED"}, headers=_V1_HEADERS
    )
    assert failed.status_code == 200
    assert [task["id"] for task in failed.json()["tasks"]] == ["task_failed"]
    assert failed.json()["totalSize"] == 1

    # A valid state this implementation never produces matches zero tasks.
    rejected = client.get(
        "/a2a/rest/tasks", params={"status": "TASK_STATE_REJECTED"}, headers=_V1_HEADERS
    )
    assert rejected.status_code == 200
    body = rejected.json()
    assert body["tasks"] == []
    assert body["totalSize"] == 0
    assert body["nextPageToken"] == ""


def test_list_tasks_filters_by_status_timestamp_after(monkeypatch):
    views = [
        _view("task_morning", updated_at="2026-09-10T09:00:00Z"),
        _view("task_noon", updated_at="2026-09-10T12:00:00Z"),
    ]
    client = _client_with_views(monkeypatch, views)

    response = client.get(
        "/a2a/rest/tasks",
        params={"statusTimestampAfter": "2026-09-10T10:30:00Z"},
        headers=_V1_HEADERS,
    )

    assert response.status_code == 200
    body = response.json()
    assert [task["id"] for task in body["tasks"]] == ["task_noon"]
    assert body["totalSize"] == 1


def test_list_tasks_include_artifacts_true_emits_empty_array(monkeypatch):
    views = [_view("task_demo", updated_at="2026-09-10T09:00:00Z")]
    client = _client_with_views(monkeypatch, views)

    included = client.get(
        "/a2a/rest/tasks", params={"includeArtifacts": "true"}, headers=_V1_HEADERS
    )
    assert included.status_code == 200
    assert included.json()["tasks"][0]["artifacts"] == []

    omitted = client.get(
        "/a2a/rest/tasks", params={"includeArtifacts": "false"}, headers=_V1_HEADERS
    )
    assert omitted.status_code == 200
    assert "artifacts" not in omitted.json()["tasks"][0]


def test_list_tasks_accepts_and_bounds_history_length_vacuously(monkeypatch):
    views = [_view("task_demo", updated_at="2026-09-10T09:00:00Z")]
    client = _client_with_views(monkeypatch, views)

    response = client.get(
        "/a2a/rest/tasks", params={"historyLength": 5}, headers=_V1_HEADERS
    )

    assert response.status_code == 200
    # This projection never includes history, so the bound is vacuously met.
    assert "history" not in response.json()["tasks"][0]


_INVALID_QUERY_CASES = [
    {"status": "TASK_STATE_RUNNING"},
    {"status": "task_state_completed"},
    {"pageSize": "0"},
    {"pageSize": "101"},
    {"pageSize": "-3"},
    {"pageSize": "many"},
    {"historyLength": "-5"},
    {"pageToken": "%%%not-a-cursor%%%"},
    {"statusTimestampAfter": "not-a-timestamp"},
    {"includeArtifacts": "maybe"},
]


def test_list_tasks_rejects_invalid_query_parameters(monkeypatch):
    client = _client_with_views(monkeypatch, [_view("task_demo")])
    for params in _INVALID_QUERY_CASES:
        response = client.get("/a2a/rest/tasks", params=params, headers=_V1_HEADERS)
        assert response.status_code == 400, params
        error = response.json()["error"]
        assert error["code"] == 400
        assert error["status"] == "INVALID_ARGUMENT"
        assert (
            error["details"][0]["@type"]
            == "type.googleapis.com/google.rpc.BadRequest"
        ), params


def test_list_tasks_accepts_boundary_page_sizes(monkeypatch):
    views = [_view("task_demo", updated_at="2026-09-10T09:00:00Z")]
    client = _client_with_views(monkeypatch, views)

    for page_size in ("1", "100"):
        response = client.get(
            "/a2a/rest/tasks", params={"pageSize": page_size}, headers=_V1_HEADERS
        )
        assert response.status_code == 200, page_size
        assert response.json()["pageSize"] == int(page_size)


def test_list_tasks_applies_version_gate_before_service(monkeypatch):
    # An empty-list service would produce HTTP 200; any version-error case that
    # leaks past the gate therefore fails the status assertion below.
    async def resolve_service(*_args):
        return _ListService([])

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)
    client = TestClient(_app())

    missing = client.get("/a2a/rest/tasks")
    assert missing.status_code == 400
    assert (
        missing.json()["error"]["details"][0]["reason"] == "VERSION_NOT_SUPPORTED"
    )

    wrong = client.get("/a2a/rest/tasks", headers={"A2A-Version": "1.0.1"})
    assert wrong.status_code == 400
    assert (
        wrong.json()["error"]["details"][0]["reason"] == "VERSION_NOT_SUPPORTED"
    )

    # §3.6.1: the query parameter is accepted when the header is absent.
    fallback = client.get("/a2a/rest/tasks", params={"A2A-Version": "1.0"})
    assert fallback.status_code == 200
    assert fallback.json()["tasks"] == []


def test_list_tasks_preserves_access_dependencies(monkeypatch):
    def forbidden_service(*_args):
        raise AssertionError("Access denial must short-circuit before service lookup")

    monkeypatch.setattr(a2a_routes, "_service", forbidden_service)

    def make_reject_access(status_code):
        def reject_access():
            raise HTTPException(status_code=status_code, detail="Synthetic denial")
        return reject_access

    for gate, dependency, status in (
        ("auth", require_authenticated_user, 401),
        ("workspace", require_workspace_id, 403),
    ):
        app = _app()
        app.dependency_overrides[dependency] = make_reject_access(status)
        response = TestClient(app).get("/a2a/rest/tasks", headers=_V1_HEADERS)
        assert response.status_code == status, gate


def test_list_tasks_delegates_to_principal_scoped_service(monkeypatch):
    captured = {}

    async def resolve_service(_request, user, workspace_id):
        captured["username"] = user.username
        captured["workspace_id"] = workspace_id
        return _ListService(
            [_view("task_demo", updated_at="2026-09-10T09:00:00Z")]
        )

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)
    client = TestClient(_app())

    response = client.get("/a2a/rest/tasks", headers=_V1_HEADERS)

    assert response.status_code == 200
    assert captured == {
        "username": "operator_a",
        "workspace_id": "workspace_demo",
    }
    assert [task["id"] for task in response.json()["tasks"]] == ["task_demo"]
