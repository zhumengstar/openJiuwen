# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import json

import pytest

from shared_capabilities.business_data import (
    ApiGatewayProvider,
    AuthSpec,
    EffectiveConnection,
    ProviderResult,
    StructuredProviderQuery,
    create_provider_client,
)
from shared_capabilities.business_data.transport import create_api_gateway_session
from agent.tools.business_data.provider_registry import (
    get_provider_spec,
    normalize_provider_config,
    publicize_provider_config,
)
from agent.tools.business_data.adapters.api_gateway_search import ApiGatewaySearchAdapter
from agent.tools.business_data.api_gateway.models import ResolvedObjectDataResource
from agent.core.jiuwen.tools import ConsecutiveToolFailureGuard
from agent.exceptions import AgentLoopStalledError
from agent.tools.base import ToolBatchResult, ToolInvocation
from internal_access import internal


class _Response:
    def __init__(self, payload, status_code=200):
        self._payload = payload
        self.status_code = status_code
        self.text = ""
        self.content = b"{}"

    def json(self):
        return self._payload


class _Session:
    def __init__(self):
        self.requests = []
        self.closed = False

    def get(self, url, **kwargs):
        self.requests.append(("GET", url, kwargs))
        if url.endswith("/v1/health"):
            return _Response({"status": "ok", "protocol_versions": ["1.0"]})
        return _Response(
            {
                "protocol_version": "1.0",
                "profile": "workspace_demo",
                "revision": "revision_001",
                "resources": [
                    {
                        "id": "配线信息",
                        "operations": [
                            {
                                "id": "query_annual_max",
                                "input_schema": {
                                    "type": "object",
                                    "required": ["feeder_id", "period"],
                                    "properties": {
                                        "feeder_id": {
                                            "type": "string",
                                            "pattern": (
                                                "^[A-Za-z][A-Za-z0-9_-]{1,63}$"
                                            ),
                                            "x-extractor": {
                                                "pattern": (
                                                    "(?<![A-Za-z0-9_])"
                                                    "(?P<value>line_[A-Za-z0-9-]+)"
                                                    "(?![A-Za-z0-9_])"
                                                ),
                                                "group": "value",
                                            },
                                        },
                                        "period": {"type": "string", "pattern": "^[0-9]{4}$"},
                                    },
                                },
                                "output_fields": ["feeder_id", "max_load"],
                            }
                        ],
                    }
                ],
            }
        )

    def post(self, url, **kwargs):
        self.requests.append(("POST", url, kwargs))
        request_id = kwargs["json"]["request_id"]
        return _Response(
            {
                "protocol_version": "1.0",
                "request_id": request_id,
                "status": "succeeded",
                "data": {
                    "schema": [
                        {"name": "feeder_id", "type": "string"},
                        {"name": "max_load", "type": "decimal", "unit": "MW"},
                    ],
                    "rows": [{"feeder_id": "line_0001", "max_load": 12.6}],
                },
                "metadata": {"row_count": 1, "config_revision": "revision_001"},
                "error": None,
            }
        )

    def close(self):
        self.closed = True


def _connection():
    return EffectiveConnection(
        version=1,
        provider="api_gateway",
        endpoint="https://adapter.example.net",
        auth=AuthSpec(type="bearer", token="your-api-key-here"),
        options={
            "profile": "workspace_demo",
            "timeout_seconds": 30,
            "max_retries": 1,
            "max_result_rows": 10,
        },
    )


def test_api_gateway_is_registered_with_structured_query_capability():
    client = create_provider_client(_connection())
    try:
        assert isinstance(client, ApiGatewayProvider)
        assert client.capabilities.structured_query is True
        assert client.capabilities.query is False
    finally:
        client.close()


def test_api_gateway_control_plane_schema_encrypts_token_and_normalizes_limits():
    spec = get_provider_spec("api_gateway")
    assert spec.factory.__name__ == "ApiGatewaySearchAdapter"
    token_field = next(field for field in spec.fields if field.name == "token")
    assert token_field.secret is True
    normalized = normalize_provider_config(
        "api_gateway",
        {
            "url": "https://adapter.example.net/",
            "token": "your-api-key-here",
            "profile": "workspace_demo",
        },
    )
    assert normalized["url"] == "https://adapter.example.net"
    assert normalized["timeout_seconds"] == 30
    assert normalized["max_result_rows"] == 100
    public = publicize_provider_config("api_gateway", normalized)
    assert public["has_token"] is True
    assert "token" not in public


def test_api_gateway_catalog_and_structured_query_use_standard_contract():
    session = _Session()
    provider = ApiGatewayProvider(_connection(), session=session)

    catalog = provider.get_catalog(force_refresh=True)
    result = provider.query_structured(
        StructuredProviderQuery(
            resource="配线信息",
            operation="query_annual_max",
            arguments={"feeder_id": "line_0001", "period": "2026"},
            request_id="request_demo_001",
            revision="revision_001",
            page={"limit": 10},
        )
    )

    assert catalog.success is True
    assert catalog.data["resources"][0]["id"] == "配线信息"
    assert result.success is True
    assert result.data["rows"] == [{"feeder_id": "line_0001", "max_load": 12.6}]
    assert session.requests[0][0:2] == ("GET", "https://adapter.example.net/v1/catalog")
    method, url, kwargs = session.requests[1]
    assert (method, url) == ("POST", "https://adapter.example.net/v1/query")
    assert kwargs["json"]["resource"] == "配线信息"
    assert kwargs["json"]["operation"] == "query_annual_max"
    assert "DEVICE_ID" not in str(kwargs["json"])
    assert kwargs["headers"]["Idempotency-Key"] == "request_demo_001"


def test_api_gateway_query_session_does_not_retry_post_requests():
    session = create_api_gateway_session(catalog_max_retries=2)
    try:
        adapter = session.get_adapter("https://adapter.example.net")
        assert adapter.max_retries.allowed_methods == frozenset({"GET"})
    finally:
        session.close()


@pytest.mark.parametrize(
    "payload, expected_code",
    [
        (
            {
                "protocol_version": "2.0",
                "request_id": "request_demo_001",
                "status": "succeeded",
                "data": {"schema": [], "rows": []},
                "metadata": {"config_revision": "revision_001"},
            },
            "invalid_protocol_version",
        ),
        (
            {
                "protocol_version": "1.0",
                "request_id": "request_demo_001",
                "status": "succeeded",
                "data": {"schema": [{"name": "max_load"}], "rows": [{"other": 1}]},
                "metadata": {"config_revision": "revision_001"},
            },
            "invalid_payload",
        ),
        (
            {
                "protocol_version": "1.0",
                "request_id": "request_demo_001",
                "status": "succeeded",
                "data": {"schema": [], "rows": []},
                "metadata": {"config_revision": "revision_old"},
            },
            "revision_mismatch",
        ),
    ],
)
def test_api_gateway_rejects_invalid_standard_response(payload, expected_code):
    session = _Session()

    def post_response(_url, **_kwargs):
        return _Response(payload)

    session.post = post_response
    provider = ApiGatewayProvider(_connection(), session=session)
    result = provider.query_structured(
        StructuredProviderQuery(
            resource="配线信息",
            operation="query_annual_max",
            arguments={"feeder_id": "line_0001", "period": "2026"},
            request_id="request_demo_001",
            revision="revision_001",
            page={"limit": 10},
        )
    )
    assert result.success is False
    assert result.metadata["error_code"] == expected_code


def test_api_gateway_rejects_request_id_mismatch():
    session = _Session()

    def mismatched_post(url, **kwargs):
        return _Response(
            {
                "protocol_version": "1.0",
                "request_id": "other_request",
                "status": "succeeded",
                "data": {"schema": [], "rows": []},
                "metadata": {},
            }
        )

    session.post = mismatched_post
    provider = ApiGatewayProvider(_connection(), session=session)
    result = provider.query_structured(
        StructuredProviderQuery(
            resource="配线信息",
            operation="query_annual_max",
            arguments={"feeder_id": "line_0001", "period": "2026"},
            request_id="request_demo_001",
            revision="revision_001",
        )
    )
    assert result.success is False
    assert result.metadata["error_code"] == "request_id_mismatch"


def test_api_gateway_rejects_response_over_consumer_byte_limit():
    session = _Session()

    def regular_response(_url, **kwargs):
        return _Response(
            {
                "protocol_version": "1.0",
                "request_id": kwargs["json"]["request_id"],
                "status": "succeeded",
                "data": {"schema": [], "rows": []},
                "metadata": {"config_revision": "revision_001"},
            }
        )

    session.post = regular_response
    response = session.post("unused", json={"request_id": "request_demo_001"})
    response.content = b"x" * 2048

    def oversized_response(_url, **_kwargs):
        return response

    session.post = oversized_response
    connection = EffectiveConnection(
        version=1,
        provider="api_gateway",
        endpoint="https://adapter.example.net",
        auth=AuthSpec(type="none"),
        options={"profile": "workspace_demo", "max_response_bytes": 1024},
    )
    provider = ApiGatewayProvider(connection, session=session)
    result = provider.query_structured(
        StructuredProviderQuery(
            resource="配线信息",
            operation="query_annual_max",
            arguments={"feeder_id": "line_0001", "period": "2026"},
            request_id="request_demo_001",
            revision="revision_001",
        )
    )
    assert result.success is False
    assert result.metadata["error_code"] == "response_too_large"


def test_catalog_force_refresh_bypasses_cached_revision():
    session = _Session()
    provider = ApiGatewayProvider(_connection(), session=session)
    first = provider.get_catalog(force_refresh=True)
    second = provider.get_catalog()
    refreshed = provider.get_catalog(force_refresh=True)
    assert first.success and second.success and refreshed.success
    catalog_gets = [item for item in session.requests if item[0] == "GET"]
    assert len(catalog_gets) == 2
    assert second.metadata["cache_hit"] is True


def test_agent_adapter_refreshes_stale_catalog_once():
    adapter = ApiGatewaySearchAdapter(_connection())
    catalog = _Session().get("https://adapter.example.net/v1/catalog").json()
    refresh_flags = []
    query_revisions = []

    def fake_catalog(*, force_refresh=False, **_kwargs):
        refresh_flags.append(force_refresh)
        payload = {**catalog, "revision": "revision_002" if force_refresh else "revision_001"}
        return ProviderResult(success=True, data=payload)

    def fake_query(request):
        query_revisions.append(request.revision)
        if len(query_revisions) == 1:
            return ProviderResult(
                success=False,
                error="Catalog Revision 不一致",
                metadata={"error_code": "revision_mismatch", "retryable": False},
            )
        return ProviderResult(
            success=True,
            data={
                "schema": [
                    {"name": "feeder_id", "type": "string"},
                    {"name": "max_load", "type": "decimal", "unit": "MW"},
                ],
                "rows": [{"feeder_id": "line_0001", "max_load": 12.6}],
            },
            message="查询成功，返回 1 行数据",
            metadata={"row_count": 1},
        )

    def invalidate_catalog():
        return None

    client = internal(adapter).client
    client.get_catalog = fake_catalog
    client.invalidate_catalog = invalidate_catalog
    client.query_structured = fake_query
    events = list(
        adapter.search_stream(
            query="查询配线 line_0001 在 2026 年的年最大负荷",
            entity="配线信息",
            data_resource=ResolvedObjectDataResource(
                object_key="配线信息",
                resource_id="配线信息",
                primary_key=("feeder_id",),
                readable_fields=("feeder_id", "max_load"),
                requested_fields=("max_load",),
                max_rows=10,
            ),
        )
    )
    assert refresh_flags == [False, True]
    assert query_revisions == ["revision_001", "revision_002"]
    assert [event["type"] for event in events] == [
        "start",
        "intermediate",
        "intermediate",
        "final",
        "done",
    ]
    assert events[1]["stage"] == "provider_plan"
    assert events[1]["argument_names"] == ["feeder_id", "period"]


def test_agent_adapter_refreshes_after_real_provider_revision_mismatch():
    class RevisionRefreshSession(_Session):
        def __init__(self):
            super().__init__()
            self.catalog_requests = 0

        def get(self, url, **kwargs):
            self.requests.append(("GET", url, kwargs))
            self.catalog_requests += 1
            revision = (
                "revision_001"
                if self.catalog_requests == 1
                else "revision_002"
            )
            catalog = _Session().get(url, **kwargs).json()
            return _Response({**catalog, "revision": revision})

        def post(self, url, **kwargs):
            self.requests.append(("POST", url, kwargs))
            request = kwargs["json"]
            return _Response(
                {
                    "protocol_version": "1.0",
                    "request_id": request["request_id"],
                    "status": "succeeded",
                    "data": {
                        "schema": [
                            {"name": "feeder_id", "type": "string"},
                            {"name": "max_load", "type": "decimal"},
                        ],
                        "rows": [
                            {"feeder_id": "line_0001", "max_load": 12.6}
                        ],
                    },
                    "metadata": {
                        "row_count": 1,
                        "config_revision": "revision_002",
                    },
                }
            )

    session = RevisionRefreshSession()
    provider = ApiGatewayProvider(_connection(), session=session)
    provider.invalidate_catalog()
    adapter = ApiGatewaySearchAdapter(_connection())
    internal(adapter).client = provider

    events = list(
        adapter.search_stream(
            query="查询配线 line_0001 在 2026 年的年最大负荷",
            entity="配线信息",
            data_resource=ResolvedObjectDataResource(
                object_key="配线信息",
                resource_id="配线信息",
                primary_key=("feeder_id",),
                readable_fields=("feeder_id", "max_load"),
                requested_fields=("max_load",),
                max_rows=10,
            ),
        )
    )

    catalog_requests = [
        request for request in session.requests if request[0] == "GET"
    ]
    query_revisions = [
        request[2]["json"]["catalog_revision"]
        for request in session.requests
        if request[0] == "POST"
    ]
    assert len(catalog_requests) == 2
    assert query_revisions == ["revision_001", "revision_002"]
    assert [event["type"] for event in events] == [
        "start",
        "intermediate",
        "intermediate",
        "final",
        "done",
    ]


def _api_gateway_error_batch(call, *, error_code, missing):
    return ToolBatchResult(
        messages=[
            {
                "role": "tool",
                "name": call.name,
                "tool_call_id": call.id,
                "content": json.dumps(
                    {
                        "success": False,
                        "status": "error",
                        "provider": "api_gateway",
                        "resource": "配线信息",
                        "error_code": error_code,
                        "message": "synthetic planning failure",
                        "missing": list(missing),
                        "retryable": False,
                    },
                    ensure_ascii=False,
                ),
            }
        ]
    )


def test_api_gateway_semantic_failure_guard_ignores_query_rewrites():
    guard = ConsecutiveToolFailureGuard()
    first = ToolInvocation(
        id="call-1",
        name="business_data_search",
        arguments={
            "ontology_id": "demo",
            "entity": "配线信息",
            "query": "first synthetic wording",
        },
    )
    second = ToolInvocation(
        id="call-2",
        name="business_data_search",
        arguments={
            "ontology_id": "demo",
            "entity": "配线",
            "action": "query",
            "query": "different synthetic wording",
        },
    )
    guard.record(
        first,
        _api_gateway_error_batch(
            first,
            error_code="MISSING_ARGUMENTS",
            missing=("period",),
        ),
        agent_iteration=1,
    )
    with pytest.raises(AgentLoopStalledError):
        guard.record(
            second,
            _api_gateway_error_batch(
                second,
                error_code="MISSING_ARGUMENTS",
                missing=("period",),
            ),
            agent_iteration=2,
        )


def test_api_gateway_failure_guard_allows_a_different_missing_argument_set():
    guard = ConsecutiveToolFailureGuard()
    first = ToolInvocation(
        id="call-1",
        name="business_data_search",
        arguments={"ontology_id": "demo", "entity": "配线信息", "query": "one"},
    )
    second = ToolInvocation(
        id="call-2",
        name="business_data_search",
        arguments={"ontology_id": "demo", "entity": "配线信息", "query": "two"},
    )
    guard.record(
        first,
        _api_gateway_error_batch(
            first,
            error_code="MISSING_ARGUMENTS",
            missing=("feeder_id", "period"),
        ),
        agent_iteration=1,
    )
    guard.record(
        second,
        _api_gateway_error_batch(
            second,
            error_code="MISSING_ARGUMENTS",
            missing=("period",),
        ),
        agent_iteration=2,
    )


def test_api_gateway_planning_error_event_keeps_non_retryable_contract():
    adapter = ApiGatewaySearchAdapter(_connection())
    catalog = _Session().get("https://adapter.example.net/v1/catalog").json()

    def get_catalog(**_kwargs):
        return ProviderResult(success=True, data=catalog)

    internal(adapter).client.get_catalog = get_catalog
    events = list(
        adapter.search_stream(
            query="查询配线 line_0001 的年最大负荷",
            entity="配线信息",
            data_resource=ResolvedObjectDataResource(
                object_key="配线信息",
                resource_id="配线信息",
                primary_key=("feeder_id",),
                field_sources={"feeder_id": "feeder_id", "max_load": "max_load"},
                readable_fields=("feeder_id", "max_load"),
                requested_fields=("max_load",),
                max_rows=10,
            ),
        )
    )
    error_event = next(event for event in events if event["type"] == "error")
    payload = json.loads(error_event["content"])
    assert payload["provider"] == "api_gateway"
    assert payload["resource"] == "配线信息"
    assert payload["error_code"] == "MISSING_ARGUMENTS"
    assert payload["missing"] == ["period"]
    assert payload["retryable"] is False
