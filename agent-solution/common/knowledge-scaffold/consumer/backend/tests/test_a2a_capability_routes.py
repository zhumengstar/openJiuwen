# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic, side-effect-free contracts for undeclared A2A capabilities."""

from collections import namedtuple

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient

from api.auth.auth import require_authenticated_user
from api.dependencies import require_workspace_id
from api.routes import a2a as a2a_routes
from test_a2a_standard_routes import _Service, _app
from api.protocols.a2a.models import A2ATaskSnapshot, A2ATaskState


_CAPABILITY_CASES = [
    ("POST", "/message:stream", "UNSUPPORTED_OPERATION"),
    ("GET", "/tasks/task_demo:subscribe", "UNSUPPORTED_OPERATION"),
    ("POST", "/tasks/task_demo:subscribe", "UNSUPPORTED_OPERATION"),
    ("POST", "/tasks/task_demo/pushNotificationConfigs", "PUSH_NOTIFICATION_NOT_SUPPORTED"),
    ("GET", "/tasks/task_demo/pushNotificationConfigs", "PUSH_NOTIFICATION_NOT_SUPPORTED"),
    ("GET", "/tasks/task_demo/pushNotificationConfigs/config_demo", "PUSH_NOTIFICATION_NOT_SUPPORTED"),
    ("DELETE", "/tasks/task_demo/pushNotificationConfigs/config_demo", "PUSH_NOTIFICATION_NOT_SUPPORTED"),
    ("GET", "/extendedAgentCard", "UNSUPPORTED_OPERATION"),
]


def _assert_typed_error(response, reason, status="FAILED_PRECONDITION"):
    assert response.status_code == 400
    error = response.json()["error"]
    assert error["code"] == 400
    assert error["status"] == status
    detail = error["details"][0]
    assert detail["@type"] == "type.googleapis.com/google.rpc.ErrorInfo"
    assert detail["reason"] == reason
    assert detail["domain"] == "a2a-protocol.org"


@pytest.mark.parametrize("method,path,reason", _CAPABILITY_CASES)
def test_capability_rejection_never_resolves_service(monkeypatch, method, path, reason):
    async def forbidden_service(*_args):
        pytest.fail("Capability rejection must not access stores or runtime")

    monkeypatch.setattr(a2a_routes, "_service", forbidden_service)
    response = TestClient(_app()).request(
        method, f"/a2a/rest{path}", headers={"A2A-Version": "1.0"}
    )
    _assert_typed_error(response, reason)


@pytest.mark.parametrize("method,path,reason", _CAPABILITY_CASES)
@pytest.mark.parametrize("version", [None, "", "0.3", "1", "1.0.1"])
def test_capability_routes_apply_version_gate(method, path, reason, version):
    headers = {} if version is None else {"A2A-Version": version}
    response = TestClient(_app()).request(method, f"/a2a/rest{path}", headers=headers)
    _assert_typed_error(response, "VERSION_NOT_SUPPORTED")


@pytest.mark.parametrize("method,path,reason", _CAPABILITY_CASES)
@pytest.mark.parametrize("gate", ["auth", "workspace"])
def test_capability_routes_preserve_access_dependencies(method, path, reason, gate):
    app = _app()
    dependency = require_authenticated_user if gate == "auth" else require_workspace_id
    status = 401 if gate == "auth" else 403

    def reject_access():
        raise HTTPException(status_code=status, detail="Synthetic access denial")

    app.dependency_overrides[dependency] = reject_access
    response = TestClient(app).request(
        method, f"/a2a/rest{path}", headers={"A2A-Version": "1.0"}
    )
    assert response.status_code == status


@pytest.mark.parametrize("method,path,reason", _CAPABILITY_CASES)
def test_capability_routes_allow_query_version(method, path, reason):
    response = TestClient(_app()).request(
        method, f"/a2a/rest{path}", params={"A2A-Version": "1.0"}
    )
    _assert_typed_error(response, reason)


_VersionCase = namedtuple("_VersionCase", ["header", "query", "allowed"])
_RouteCase = namedtuple("_RouteCase", ["method", "path"])

_VERSION_CASES = [
    _VersionCase(None, "1.0", True), _VersionCase("1.0", "0.3", True),
    _VersionCase("0.3", "1.0", False), _VersionCase("", "1.0", False),
    _VersionCase(None, "1.0.1", False), _VersionCase(None, "", False),
]

_ROUTE_CASES = [
    _RouteCase("POST", "/message:send"), _RouteCase("GET", "/tasks/task_demo"),
    _RouteCase("POST", "/tasks/task_demo:cancel"),
]


@pytest.mark.parametrize("version", _VERSION_CASES)
@pytest.mark.parametrize("route", _ROUTE_CASES)
def test_existing_routes_use_header_first_query_fallback(monkeypatch, version, route):
    service = _Service(view=A2ATaskSnapshot(
        id="task_demo", session_id="context_demo", state=A2ATaskState.PENDING,
    ))

    async def resolve_service(*_args):
        assert version.allowed, "Version rejection must happen before service lookup"
        return service

    monkeypatch.setattr(a2a_routes, "_service", resolve_service)
    response = TestClient(_app()).request(
        route.method, f"/a2a/rest{route.path}",
        params={"A2A-Version": version.query},
        headers={} if version.header is None else {"A2A-Version": version.header},
        json={"message": {"role": "ROLE_USER", "messageId": "message_demo",
                          "parts": [{"text": "synthetic question"}]}},
    )
    if version.allowed:
        assert response.status_code == 200
    else:
        _assert_typed_error(response, "VERSION_NOT_SUPPORTED")


@pytest.mark.parametrize("part", [
    {"data": {"value": "synthetic"}},
    {"raw": "AA==", "mediaType": "application/octet-stream"},
    {"url": "https://example.com/synthetic.png", "mediaType": "image/png"},
    {"text": "synthetic", "mediaType": "text/html"},
])
def test_unsupported_parts_are_typed_and_never_admitted(monkeypatch, part):
    async def forbidden_service(*_args):
        pytest.fail("Unsupported input must not create a run")

    monkeypatch.setattr(a2a_routes, "_service", forbidden_service)
    response = TestClient(_app()).post(
        "/a2a/rest/message:send", headers={"A2A-Version": "1.0"},
        json={"message": {"role": "ROLE_USER", "messageId": "message_demo",
                          "parts": [part]}},
    )
    _assert_typed_error(response, "CONTENT_TYPE_NOT_SUPPORTED", "INVALID_ARGUMENT")


@pytest.mark.parametrize("part", [None, {}, {"text": 42}, {"text": "ok", "data": {}}])
def test_malformed_parts_remain_generic_validation_errors(part):
    response = TestClient(_app()).post(
        "/a2a/rest/message:send", headers={"A2A-Version": "1.0"},
        json={"message": {"role": "ROLE_USER", "messageId": "message_demo",
                          "parts": [part]}},
    )
    assert response.status_code == 400
    assert response.json()["error"]["details"][0]["@type"] == "type.googleapis.com/google.rpc.BadRequest"
