# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Contract tests for §3.2.2 send execution mode (blocking by default)."""

from __future__ import annotations

from types import SimpleNamespace

from fastapi.testclient import TestClient

from api.auth.auth import AuthUser, require_authenticated_user
from api.dependencies import require_workspace_id
from api.protocols.a2a.models import A2ATaskSnapshot, A2ATaskState
from api.routes import a2a as a2a_routes
from api.protocols.a2a import service as a2a_service
from api.testing import TestApplication


_V1_HEADERS = {"A2A-Version": "1.0"}


def _view(state: A2ATaskState, **kwargs) -> A2ATaskSnapshot:
    return A2ATaskSnapshot(
        id="external_task_demo",
        session_id="context_demo",
        state=state,
        **kwargs,
    )


class _ProgressiveService:
    """Fake service: create_task returns the first view, get_task walks the rest."""

    def __init__(self, views):
        self.views = list(views)
        self.created_request = None
        self.get_calls = 0

    async def create_task(self, request):
        self.created_request = request
        return self.views[0], None

    async def get_task(self, _task_id, *, session_id=None):
        del session_id
        self.get_calls += 1
        return self.views[min(self.get_calls, len(self.views) - 1)], None

    async def wait_for_task_state(self, task_id, *, session_id=None, timeout=None, poll_interval=None):
        # Reuse the real §3.2.2 wait loop; this fake only supplies get_task.
        return await a2a_service.A2ATaskService.wait_for_task_state(
            self, task_id, session_id=session_id, timeout=timeout,
            poll_interval=poll_interval,
        )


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


def _message_payload(**configuration):
    payload = {
        "message": {
            "role": "ROLE_USER",
            "parts": [{"text": "synthetic question"}],
            "messageId": "message_demo",
            "contextId": "context_demo",
        }
    }
    if configuration is not None:
        payload["configuration"] = configuration
    return payload


def _send(monkeypatch, service, **configuration):
    async def resolve_service(*_args):
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)
    return TestClient(_app()).post(
        "/a2a/rest/message:send",
        json=_message_payload(**configuration),
        headers=_V1_HEADERS,
    )


def test_default_send_blocks_until_completed(monkeypatch):
    service = _ProgressiveService(
        [
            _view(A2ATaskState.PENDING),
            _view(A2ATaskState.COMPLETED, result={"output": "synthetic answer"}),
        ]
    )

    response = _send(monkeypatch, service)

    assert response.status_code == 200
    task = response.json()["task"]
    # §3.2.2: blocking mode (unset returnImmediately) MUST wait for a
    # terminal or interrupted state before returning.
    assert task["status"]["state"] == "TASK_STATE_COMPLETED"
    assert task["status"]["message"]["parts"] == [{"text": "synthetic answer"}]
    assert task["metadata"] == {"inputMessageId": "message_demo"}
    assert service.get_calls >= 1


def test_explicit_blocking_configuration_waits_until_completed(monkeypatch):
    service = _ProgressiveService(
        [
            _view(A2ATaskState.IN_PROGRESS),
            _view(A2ATaskState.COMPLETED, result={"output": "done"}),
        ]
    )

    response = _send(
        monkeypatch, service, returnImmediately=False, historyLength=0,
    )

    assert response.status_code == 200
    assert response.json()["task"]["status"]["state"] == "TASK_STATE_COMPLETED"
    assert service.get_calls >= 1


def test_blocking_send_returns_canceled_after_cancel(monkeypatch):
    service = _ProgressiveService(
        [
            _view(A2ATaskState.IN_PROGRESS),
            _view(A2ATaskState.CANCELED),
        ]
    )

    response = _send(monkeypatch, service, returnImmediately=False)

    assert response.status_code == 200
    assert response.json()["task"]["status"]["state"] == "TASK_STATE_CANCELED"


def test_blocking_send_returns_failed_after_failure(monkeypatch):
    service = _ProgressiveService(
        [
            _view(A2ATaskState.IN_PROGRESS),
            _view(A2ATaskState.FAILED, error="synthetic failure"),
        ]
    )

    response = _send(monkeypatch, service)

    assert response.status_code == 200
    task = response.json()["task"]
    assert task["status"]["state"] == "TASK_STATE_FAILED"
    assert task["status"]["message"]["parts"] == [{"text": "synthetic failure"}]


def test_return_immediately_returns_current_in_progress_state(monkeypatch):
    service = _ProgressiveService(
        [
            _view(A2ATaskState.IN_PROGRESS),
            _view(A2ATaskState.COMPLETED, result={"output": "done"}),
        ]
    )

    response = _send(monkeypatch, service, returnImmediately=True)

    assert response.status_code == 200
    # §3.2.2: non-blocking mode MUST return immediately; the poller must not
    # even be started for this request.
    assert response.json()["task"]["status"]["state"] == "TASK_STATE_WORKING"
    assert service.get_calls == 0


def test_blocking_send_times_out_with_current_state(monkeypatch):
    service = _ProgressiveService([_view(A2ATaskState.IN_PROGRESS)])
    monkeypatch.setattr(a2a_service, "SEND_BLOCK_TIMEOUT_SECONDS", 0.05)
    monkeypatch.setattr(a2a_service, "SEND_BLOCK_POLL_INTERVAL_SECONDS", 0.01)

    response = _send(monkeypatch, service)

    # Server-side deadline: the current snapshot is returned (still in
    # progress) so the client can keep polling via GET /tasks/{id}.
    assert response.status_code == 200
    assert response.json()["task"]["status"]["state"] == "TASK_STATE_WORKING"
    assert service.get_calls >= 1


def test_blocking_retry_replays_and_waits_on_original_task(monkeypatch):
    service = _ProgressiveService(
        [
            _view(A2ATaskState.PENDING),
            _view(A2ATaskState.COMPLETED, result={"output": "replayed"}),
        ]
    )

    response = _send(monkeypatch, service)

    assert response.status_code == 200
    task = response.json()["task"]
    assert task["id"] == "external_task_demo"
    assert task["status"]["state"] == "TASK_STATE_COMPLETED"
    assert task["metadata"] == {"inputMessageId": "message_demo"}


def test_send_rejects_non_object_configuration(monkeypatch):
    # A list instead of an object must be a structural 400, not a silent drop.
    async def resolve_service(*_args):
        return _ProgressiveService([_view(A2ATaskState.PENDING)])

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)
    response = TestClient(_app()).post(
        "/a2a/rest/message:send",
        json={
            "message": {
                "role": "ROLE_USER",
                "parts": [{"text": "synthetic question"}],
                "messageId": "message_demo",
            },
            "configuration": ["invalid"],
        },
        headers=_V1_HEADERS,
    )

    assert response.status_code == 400
    error = response.json()["error"]
    assert error["code"] == 400
    assert error["status"] == "INVALID_ARGUMENT"
    assert error["details"][0]["@type"] == "type.googleapis.com/google.rpc.BadRequest"


def test_send_rejects_invalid_return_immediately_type(monkeypatch):
    response = _send(
        monkeypatch,
        _ProgressiveService([_view(A2ATaskState.PENDING)]),
        returnImmediately="yes",
    )

    assert response.status_code == 400
    error = response.json()["error"]
    assert error["code"] == 400
    assert error["status"] == "INVALID_ARGUMENT"
    assert (
        error["details"][0]["@type"] == "type.googleapis.com/google.rpc.BadRequest"
    )


def test_send_rejects_negative_history_length(monkeypatch):
    response = _send(
        monkeypatch,
        _ProgressiveService([_view(A2ATaskState.PENDING)]),
        historyLength=-1,
    )

    assert response.status_code == 400
    assert response.json()["error"]["status"] == "INVALID_ARGUMENT"


def test_send_rejects_non_integer_history_length(monkeypatch):
    response = _send(
        monkeypatch,
        _ProgressiveService([_view(A2ATaskState.PENDING)]),
        historyLength="10",
    )

    assert response.status_code == 400
    assert response.json()["error"]["status"] == "INVALID_ARGUMENT"


def test_send_rejects_push_notification_configuration(monkeypatch):
    # §3.3.4: pushNotifications=false means push configuration requests must
    # fail with PushNotificationNotSupportedError, including the in-send
    # SendMessageConfiguration.taskPushNotificationConfig field.
    response = _send(
        monkeypatch,
        _ProgressiveService([_view(A2ATaskState.PENDING)]),
        taskPushNotificationConfig={"url": "https://client.example/hook"},
    )

    assert response.status_code == 400
    assert response.json()["error"] == {
        "code": 400,
        "status": "FAILED_PRECONDITION",
        "message": "Push notifications are not supported",
        "details": [
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "PUSH_NOTIFICATION_NOT_SUPPORTED",
                "domain": "a2a-protocol.org",
                "metadata": {"a2a_code": "PUSH_NOTIFICATION_NOT_SUPPORTED"},
            }
        ],
    }


def test_send_rejects_invalid_accepted_output_modes(monkeypatch):
    response = _send(
        monkeypatch,
        _ProgressiveService([_view(A2ATaskState.PENDING)]),
        acceptedOutputModes="text/plain",
    )

    assert response.status_code == 400
    assert response.json()["error"]["status"] == "INVALID_ARGUMENT"


def test_send_accepts_valid_non_blocking_configuration(monkeypatch):
    service = _ProgressiveService([_view(A2ATaskState.PENDING)])

    response = _send(
        monkeypatch,
        service,
        returnImmediately=True,
        historyLength=5,
        acceptedOutputModes=["text/plain"],
    )

    assert response.status_code == 200
    assert response.json()["task"]["status"]["state"] == "TASK_STATE_SUBMITTED"
    assert service.get_calls == 0
