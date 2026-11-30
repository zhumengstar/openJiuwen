# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Contract tests for the standard HTTP+JSON A2A boundary."""

from __future__ import annotations

from types import SimpleNamespace

from fastapi.testclient import TestClient
from google.protobuf.json_format import ParseDict
from google.protobuf.timestamp_pb2 import Timestamp

from a2a.types.a2a_pb2 import Task

from agent.runtime.errors import RunConflictError, RunNotFoundError
from api.auth.auth import AuthUser, require_authenticated_user
from api.dependencies import require_workspace_id
from api.protocols.a2a.models import A2ATaskSnapshot, A2ATaskState
from api.protocols.a2a.service import TaskNotCancelableError
from api.routes import a2a as a2a_routes
from api.testing import TestApplication


_V1_HEADERS = {"A2A-Version": "1.0"}


class _Service:
    def __init__(self, *, view: A2ATaskSnapshot, snapshot=None):
        self.view = view
        self.snapshot = snapshot
        self.created_request = None

    async def create_task(self, request):
        self.created_request = request
        return self.view, self.snapshot

    async def get_task(self, _task_id, *, session_id=None):
        del session_id
        return self.view, self.snapshot

    async def wait_for_task_state(self, *_args, **_kwargs):
        # Blocking semantics are covered by test_a2a_send_blocking.py; this
        # stub keeps the fake service usable for mapping/gating tests.
        return self.view, self.snapshot

    async def cancel_task(self, _task_id, *, reject_terminal=False):
        del reject_terminal
        return self.view


def _override_authenticated_user() -> AuthUser:
    return AuthUser(username="operator_a", role="user")


def _override_workspace_id() -> str:
    return "workspace_demo"


def _app():
    app = TestApplication()
    app.include_router(a2a_routes.a2a_router)
    app.dependency_overrides[require_authenticated_user] = _override_authenticated_user
    app.dependency_overrides[require_workspace_id] = _override_workspace_id
    app.state.runtime_container = SimpleNamespace()
    return app


def test_standard_agent_card_declares_only_implemented_capabilities():
    response = TestClient(_app()).get("/.well-known/agent-card.json")

    assert response.status_code == 200
    card = response.json()
    assert card["supportedInterfaces"] == [
        {
            "url": "http://testserver/a2a/rest",
            "protocolBinding": "HTTP+JSON",
            "protocolVersion": "1.0",
        }
    ]
    assert card["capabilities"] == {
        "streaming": False,
        "pushNotifications": False,
    }
    assert card["defaultInputModes"] == ["text/plain"]
    assert card["defaultOutputModes"] == ["text/plain"]
    assert card["securitySchemes"] == {
        "bearerAuth": {
            "httpAuthSecurityScheme": {
                "scheme": "bearer",
                "description": "Bearer authentication; task requests also require X-Workspace-Id.",
            }
        }
    }
    assert card["securityRequirements"] == [
        {"schemes": {"bearerAuth": {"list": []}}}
    ]
    assert "security" not in card


def test_standard_agent_card_includes_caching_headers():
    # §8.6: card endpoints SHOULD include Cache-Control with max-age and an
    # ETag derived from the card content (Last-Modified is a MAY).
    response = TestClient(_app()).get("/.well-known/agent-card.json")

    assert response.status_code == 200
    cache_control = response.headers.get("cache-control", "")
    assert "max-age" in cache_control.lower()
    assert response.headers.get("etag")
    assert response.headers.get("last-modified")


def test_standard_agent_card_conditional_request_returns_304():
    # §8.6: clients SHOULD send conditional requests; the card endpoint
    # answers If-None-Match with 304 and the same validators.
    client = TestClient(_app())
    first = client.get("/.well-known/agent-card.json")
    etag = first.headers["etag"]

    conditional = client.get(
        "/.well-known/agent-card.json", headers={"If-None-Match": etag}
    )

    assert conditional.status_code == 304
    assert conditional.headers.get("etag") == etag
    assert "max-age" in conditional.headers.get("cache-control", "").lower()


def test_standard_message_send_maps_message_to_existing_task_service(monkeypatch):
    view = A2ATaskSnapshot(
        id="external_task_demo",
        session_id="context_demo",
        state=A2ATaskState.PENDING,
        metadata={"canonical_run_id": "canonical_run_demo"},
    )
    service = _Service(view=view)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "synthetic question"}],
                "messageId": "message_demo",
                "contextId": "context_demo",
            }
        },
        headers={"A2A-Version": "1.0"},
    )

    assert response.status_code == 200
    assert service.created_request.message == "synthetic question"
    assert service.created_request.session_id == "context_demo"
    task = response.json()["task"]
    assert task["id"] == "external_task_demo"
    assert task["contextId"] == "context_demo"
    assert task["status"]["state"] == "TASK_STATE_SUBMITTED"
    assert task["metadata"] == {"inputMessageId": "message_demo"}
    assert "canonical_run_id" not in task
    assert "canonical_run_demo" not in response.text


def test_standard_message_send_maps_conflict_to_error_info(monkeypatch):
    service = _Service(
        view=A2ATaskSnapshot(
            id="external_task_demo",
            session_id="context_demo",
            state=A2ATaskState.PENDING,
        )
    )

    async def create_run_conflict(_request):
        raise RunConflictError("task_id already exists")

    service.create_task = create_run_conflict

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "duplicate"}],
                "messageId": "message_duplicate",
            }
        },
        headers=_V1_HEADERS,
    )

    assert response.status_code == 409
    assert response.json()["error"] == {
        "code": 409,
        "status": "ALREADY_EXISTS",
        "message": "task_id already exists",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "CONFLICT",
                "domain": "knowledge-scaffold.local",
                "metadata": {"a2a_code": "CONFLICT"},
            }
        ],
    }


def test_standard_tasks_get_projects_terminal_result(monkeypatch):
    view = A2ATaskSnapshot(
        id="external_task_demo",
        session_id="context_demo",
        state=A2ATaskState.COMPLETED,
        result={"output": "synthetic answer"},
        metadata={"canonical_run_id": "canonical_run_demo"},
    )
    service = _Service(view=view)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).get(
        "/a2a/rest/tasks/external_task_demo",
        headers=_V1_HEADERS,
    )

    assert response.status_code == 200
    task = response.json()
    assert task["status"]["state"] == "TASK_STATE_COMPLETED"
    assert task["status"]["message"]["parts"] == [{"text": "synthetic answer"}]


def test_standard_tasks_normalize_legacy_naive_timestamp_for_sdk(monkeypatch):
    view = A2ATaskSnapshot(
        id="durable_task_demo",
        session_id="context_demo",
        state=A2ATaskState.COMPLETED,
        updated_at="2026-09-08T18:34:24.147169",
        result={"output": "synthetic answer"},
    )
    service = _Service(view=view)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).get(
        "/a2a/rest/tasks/durable_task_demo",
        headers=_V1_HEADERS,
    )

    assert response.status_code == 200
    task_payload = response.json()
    assert task_payload["status"]["timestamp"] == "2026-09-08T18:34:24.147169Z"
    parsed = ParseDict(task_payload, Task(), ignore_unknown_fields=True)
    expected_timestamp = Timestamp()
    expected_timestamp.FromJsonString("2026-09-08T18:34:24.147169Z")
    assert parsed.status.timestamp == expected_timestamp


def test_standard_tasks_get_returns_not_found_error(monkeypatch):
    service = _Service(
        view=A2ATaskSnapshot(
            id="missing_task",
            session_id=None,
            state=A2ATaskState.NOT_FOUND,
        )
    )

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).get(
        "/a2a/rest/tasks/missing_task",
        headers=_V1_HEADERS,
    )

    assert response.status_code == 404
    assert response.json()["error"] == {
        "code": 404,
        "status": "NOT_FOUND",
        "message": "Task not found",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "TASK_NOT_FOUND",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "NOT_FOUND"},
            }
        ],
    }


def test_standard_tasks_cancel_projects_cancelled_task(monkeypatch):
    view = A2ATaskSnapshot(
        id="external_task_demo",
        session_id="context_demo",
        state=A2ATaskState.CANCELED,
        metadata={"canonical_run_id": "canonical_run_demo"},
    )
    service = _Service(view=view)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/tasks/external_task_demo:cancel",
        headers=_V1_HEADERS,
    )

    assert response.status_code == 200
    assert response.json()["status"]["state"] == "TASK_STATE_CANCELED"


def test_standard_message_send_rejects_non_text_parts():
    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"data": {"value": "unsupported"}}],
                "messageId": "message_demo",
                "contextId": "context_demo",
            }
        },
        headers=_V1_HEADERS,
    )

    assert response.status_code == 400
    assert response.json()["error"] == {
        "code": 400,
        "status": "INVALID_ARGUMENT",
        "message": "only text message parts are supported",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "CONTENT_TYPE_NOT_SUPPORTED",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "CONTENT_TYPE_NOT_SUPPORTED"},
            }
        ],
    }


def test_standard_message_send_unknown_task_id_returns_task_not_found(monkeypatch):
    # §3.4.2: a client-provided taskId that does not correspond to an
    # existing task MUST return TaskNotFoundError (404 TASK_NOT_FOUND).
    view = A2ATaskSnapshot(
        id="missing_task",
        session_id=None,
        state=A2ATaskState.NOT_FOUND,
    )
    service = _Service(view=view)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "follow-up"}],
                "messageId": "message_demo",
                "contextId": "context_demo",
                "taskId": "missing_task",
            }
        },
        headers=_V1_HEADERS,
    )

    assert response.status_code == 404
    assert response.json()["error"] == {
        "code": 404,
        "status": "NOT_FOUND",
        "message": "Task not found",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "TASK_NOT_FOUND",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "NOT_FOUND"},
            }
        ],
    }
    assert service.created_request is None


def test_standard_message_send_rejects_follow_up_task_id(monkeypatch):
    # §3.4.2 keeps client-provided taskIds for *creating* tasks unsupported;
    # a taskId that references an existing task is refused as a follow-up
    # (multi-turn continuation stays an excluded capability).
    view = A2ATaskSnapshot(
        id="task_demo",
        session_id="context_demo",
        state=A2ATaskState.PENDING,
        metadata={"canonical_run_id": "canonical_run_demo"},
    )
    service = _Service(view=view)

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "follow-up"}],
                "messageId": "message_demo",
                "contextId": "context_demo",
                "taskId": "task_demo",
            }
        },
        headers=_V1_HEADERS,
    )

    assert response.status_code == 400
    assert response.json()["error"] == {
        "code": 400,
        "status": "FAILED_PRECONDITION",
        "message": "message.taskId is not supported by this release",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "UNSUPPORTED_OPERATION",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "UNSUPPORTED_OPERATION"},
            }
        ],
    }
    assert service.created_request is None


def test_standard_message_send_requires_message_id():
    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "missing id"}],
                "contextId": "context_demo",
            }
        },
        headers=_V1_HEADERS,
    )

    assert response.status_code == 400
    assert response.json()["error"]["code"] == 400
    assert response.json()["error"]["status"] == "INVALID_ARGUMENT"
    assert (
        response.json()["error"]["details"][0]["@type"]
        == "type.googleapis.com/google.rpc.BadRequest"
    )


def test_standard_cancel_returns_not_found_error(monkeypatch):
    service = _Service(
        view=A2ATaskSnapshot(
            id="missing_task",
            session_id=None,
            state=A2ATaskState.NOT_FOUND,
        )
    )

    async def cancel_missing(_task_id, *, reject_terminal=False):
        del reject_terminal
        raise RunNotFoundError("missing_task")

    service.cancel_task = cancel_missing

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/tasks/missing_task:cancel",
        headers=_V1_HEADERS,
    )

    assert response.status_code == 404
    assert response.json()["error"] == {
        "code": 404,
        "status": "NOT_FOUND",
        "message": "Task not found",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "TASK_NOT_FOUND",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "NOT_FOUND"},
            }
        ],
    }


def test_standard_routes_reject_unsupported_version():
    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        headers={"A2A-Version": "0.9"},
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "synthetic question"}],
                "messageId": "message_demo",
            }
        },
    )

    assert response.status_code == 400
    assert response.json()["error"] == {
        "code": 400,
        "status": "FAILED_PRECONDITION",
        "message": "A2A-Version 1.0 is required",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "VERSION_NOT_SUPPORTED",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "UNSUPPORTED_VERSION"},
            }
        ],
    }


def test_standard_routes_reject_missing_a2a_version_header():
    # §3.6.2: an absent/empty A2A-Version MUST be interpreted as 0.3, which a
    # 1.0-only interface MUST reject with VersionNotSupportedError (§5.4 → 400).
    client = TestClient(_app())

    send_response = client.post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "synthetic question"}],
                "messageId": "message_demo",
            }
        },
    )
    get_response = client.get("/a2a/rest/tasks/task_demo")
    cancel_response = client.post("/a2a/rest/tasks/task_demo:cancel")

    for response in (send_response, get_response, cancel_response):
        assert response.status_code == 400
        error = response.json()["error"]
        assert error["code"] == 400
        assert error["status"] == "FAILED_PRECONDITION"
        assert error["details"][0]["reason"] == "VERSION_NOT_SUPPORTED"
        assert error["details"][0]["domain"] == "a2a-protocol.org"


def test_standard_cancel_terminal_task_returns_task_not_cancelable(monkeypatch):
    async def cancel_terminal(_task_id, *, reject_terminal=False):
        assert reject_terminal is True
        raise TaskNotCancelableError("external_task_demo", A2ATaskState.COMPLETED)

    service = _Service(
        view=A2ATaskSnapshot(
            id="external_task_demo",
            session_id="context_demo",
            state=A2ATaskState.COMPLETED,
        )
    )
    service.cancel_task = cancel_terminal

    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)

    response = TestClient(_app()).post(
        "/a2a/rest/tasks/external_task_demo:cancel",
        headers=_V1_HEADERS,
    )

    assert response.status_code == 400
    assert response.json()["error"] == {
        "code": 400,
        "status": "FAILED_PRECONDITION",
        "message": "Task external_task_demo is not cancelable in state completed",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "TASK_NOT_CANCELABLE",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "TASK_NOT_CANCELABLE"},
            }
        ],
    }
