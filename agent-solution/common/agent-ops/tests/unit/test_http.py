"""HTTP 客户端测试：上下文透传、重试策略、错误包装与生命周期。"""

from __future__ import annotations

import httpx
import pytest

from agent_observe.common.context import RequestContext, bind
from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.common.http import HttpClient

_URL = "https://api.test/v1/items"


class _Recorder:
    """记录每次请求，并按序返回预设结果（异常或状态码）。"""

    def __init__(self, *outcomes: object) -> None:
        self.outcomes = list(outcomes)
        self.requests: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        index = min(len(self.requests) - 1, len(self.outcomes) - 1)
        outcome = self.outcomes[index]
        if isinstance(outcome, Exception):
            raise outcome
        return httpx.Response(int(outcome), text=f"status {outcome}")


def _client(recorder: _Recorder, **kwargs: object) -> HttpClient:
    options: dict[str, object] = {"retries": 2, "backoff": 0.0}
    options.update(kwargs)
    return HttpClient(
        "https://api.test",
        transport=httpx.MockTransport(recorder),
        **options,  # type: ignore[arg-type]
    )


def test_context_headers_are_forwarded() -> None:
    recorder = _Recorder(200)
    ctx = RequestContext(
        project_id="p-1", workspace_id="w-1", operator="alice", trace_id="t-1"
    )
    with _client(recorder) as client, bind(ctx):
        client.get("/v1/items")

    headers = recorder.requests[0].headers
    assert headers["x-project-id"] == "p-1"
    assert headers["x-workspace-id"] == "w-1"
    assert headers["x-operator"] == "alice"
    assert headers["x-trace-id"] == "t-1"


def test_no_context_sends_no_platform_headers() -> None:
    recorder = _Recorder(200)
    with _client(recorder) as client:
        client.get("/v1/items")

    headers = recorder.requests[0].headers
    assert "x-project-id" not in headers
    assert "x-trace-id" not in headers


def test_explicit_headers_override_context() -> None:
    recorder = _Recorder(200)
    ctx = RequestContext(project_id="p-1", trace_id="t-1")
    with _client(recorder) as client, bind(ctx):
        client.get("/v1/items", headers={"X-Trace-Id": "custom"})

    assert recorder.requests[0].headers["x-trace-id"] == "custom"
    assert recorder.requests[0].headers["x-project-id"] == "p-1"


def test_retries_5xx_until_success() -> None:
    recorder = _Recorder(500, 502, 200)
    with _client(recorder) as client:
        response = client.get("/v1/items")

    assert response.status_code == 200
    assert len(recorder.requests) == 3


def test_retry_exhausted_raises_with_attempts() -> None:
    recorder = _Recorder(503)
    with _client(recorder) as client:
        with pytest.raises(ObserveError) as err:
            client.get("/v1/items")

    assert err.value.code is ErrorCode.HTTP_REQUEST_FAILED
    assert err.value.http_status == 502
    assert err.value.detail["attempts"] == 3
    assert err.value.detail["status"] == 503
    assert len(recorder.requests) == 3


def test_post_is_not_retried_by_default() -> None:
    recorder = _Recorder(500)
    with _client(recorder) as client:
        with pytest.raises(ObserveError) as err:
            client.post("/v1/items", json={"a": 1})

    assert err.value.detail["attempts"] == 1
    assert len(recorder.requests) == 1


def test_post_retries_when_explicitly_enabled() -> None:
    recorder = _Recorder(500, 201)
    with _client(recorder) as client:
        response = client.post("/v1/items", json={"a": 1}, retry=True)

    assert response.status_code == 201
    assert len(recorder.requests) == 2


def test_client_error_is_not_retried() -> None:
    recorder = _Recorder(400)
    with _client(recorder) as client:
        with pytest.raises(ObserveError) as err:
            client.get("/v1/items")

    assert err.value.detail["status"] == 400
    assert err.value.detail["attempts"] == 1
    assert len(recorder.requests) == 1


def test_transport_error_is_retried_then_succeeds() -> None:
    recorder = _Recorder(httpx.ConnectError("boom"), 200)
    with _client(recorder) as client:
        response = client.get("/v1/items")

    assert response.status_code == 200
    assert len(recorder.requests) == 2


def test_transport_error_exhausted() -> None:
    recorder = _Recorder(httpx.ReadTimeout("slow"))
    with _client(recorder) as client:
        with pytest.raises(ObserveError) as err:
            client.get("/v1/items")

    assert err.value.code is ErrorCode.HTTP_REQUEST_FAILED
    assert err.value.detail["attempts"] == 3
    assert "slow" in err.value.detail["reason"]


def test_redirect_is_treated_as_failure() -> None:
    """3xx 不算成功：默认不跟随重定向，按非 2xx 抛错。"""

    recorder = _Recorder(302)
    with _client(recorder) as client:
        with pytest.raises(ObserveError) as err:
            client.get("/v1/items")

    assert err.value.detail["status"] == 302
    assert len(recorder.requests) == 1


@pytest.mark.parametrize("field", ["retries", "backoff"])
def test_negative_options_rejected(field: str) -> None:
    with pytest.raises(ObserveError) as err:
        HttpClient(**{field: -1})  # type: ignore[arg-type]
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_context_manager_closes_client() -> None:
    recorder = _Recorder(200)
    with _client(recorder) as client:
        client.get("/v1/items")

    with pytest.raises(RuntimeError):
        client.get("/v1/items")
