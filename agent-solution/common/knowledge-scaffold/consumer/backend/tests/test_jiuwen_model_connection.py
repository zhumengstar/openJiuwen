# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic HTTP responses exercised through the actual Jiuwen/OpenAI clients."""

import asyncio
import json

import httpx
import pytest
from backend_synthetic_credentials import synthetic_secret
from internal_access import internal

from agent.core.jiuwen import model_probe
from agent.core.jiuwen_engine import create_default_jiuwen_agent
from config.settings import LLMConfig
from config.system_config import test_system_config_connection as check_config


def _config():
    return LLMConfig(
        base_url="https://llm.example.net/v1",
        model="model_demo",
        api_key=synthetic_secret("model-connection-probe"),
        timeout=180,
        max_tokens=1024,
        temperature=0.7,
        provider="deepseek",
    )


def _openai_compatible_config():
    return LLMConfig(
        base_url="https://llm.example.net/v1",
        model="model_demo",
        api_key=synthetic_secret("model-connection-probe"),
        timeout=180,
        max_tokens=1024,
        temperature=0.7,
        provider="openai_compatible",
    )


def _completion(payload):
    assert payload["stream"] is True
    final = not payload.get("tools")
    tool = {
        "id": "call_demo",
        "type": "function",
        "function": {"name": "echo_demo", "arguments": '{"value":"OK"}'},
    }
    deltas = (
        [{"role": "assistant", "content": "O"}, {"content": "K"}]
        if final
        else [
            {
                "role": "assistant",
                "tool_calls": [
                    {
                        **tool,
                        "index": 0,
                        "function": {"name": "echo_demo", "arguments": '{"value":'},
                    }
                ],
            },
            {"tool_calls": [{"index": 0, "function": {"arguments": '"OK"}'}}]},
        ]
    )
    events = []
    for delta in deltas:
        events.append({"index": 0, "delta": delta, "finish_reason": None})
    events.append(
        {"index": 0, "delta": {}, "finish_reason": "stop" if final else "tool_calls"}
    )
    content = (
        "".join(
            "data: "
            + json.dumps(
                {
                    "id": "completion_demo",
                    "object": "chat.completion.chunk",
                    "created": 0,
                    "model": "model_demo",
                    "choices": [event],
                }
            )
            + "\n\n"
            for event in events
        )
        + "data: [DONE]\n\n"
    )
    return httpx.Response(
        200, headers={"content-type": "text/event-stream"}, text=content
    )


@pytest.fixture
def sdk_transport(monkeypatch):
    from openai import AsyncOpenAI
    from openjiuwen.core.foundation.llm.model_clients.openai_model_client import (
        OpenAIModelClient,
    )

    requests = []
    clients = []
    handler = [_completion]
    monkeypatch.setattr(OpenAIModelClient, "_client_cache", {})

    def respond(request):
        payload = json.loads(request.content)
        requests.append(payload)
        return handler[0](payload)

    def build_client(self, timeout=None):
        client = AsyncOpenAI(
            api_key=self.model_client_config.api_key,
            base_url=self.model_client_config.api_base,
            max_retries=0,
            http_client=httpx.AsyncClient(transport=httpx.MockTransport(respond)),
        )
        clients.append(client)
        return client

    monkeypatch.setattr(OpenAIModelClient, "_build_async_openai_client", build_client)

    async def run(probe=None):
        try:
            return await (
                probe()
                if probe
                else model_probe.check_jiuwen_model_connection(_config())
            )
        finally:
            for client in clients:
                await client.close()

    return requests, clients, handler, run


def test_probe_uses_one_streaming_request_and_shares_conversation_client(
    sdk_transport,
):
    requests, clients, _handler, run = sdk_transport

    async def scenario():
        result = await model_probe.check_jiuwen_model_connection(_config())
        assert result["success"], result
        assert len(requests) == 1
        agent = create_default_jiuwen_agent(llm_config=_config())
        model = internal(agent).get_llm()
        async for _chunk in model.stream(messages="Synthetic conversation."):
            pass
        return result

    asyncio.run(run(scenario))

    assert len(clients) == 1
    # One probe request plus one independent conversation request reuse one client.
    assert len(requests) == 2
    payload = requests[0]
    assert payload["tool_choice"] == "auto"
    assert payload["temperature"] == 0.7
    assert payload["max_tokens"] == 1024
    assert payload["thinking"] == {"type": "disabled"}
    assert payload["stream"] is True
    assert payload["stream_options"] == {"include_usage": True}
    assert payload["tools"][0]["function"]["name"] == "echo_demo"
    assert [message["role"] for message in payload["messages"]] == ["system", "user"]


def test_openai_compatible_conversation_asks_for_usage_and_sends_no_vendor_routing(
    sdk_transport,
):
    requests, _clients, _handler, run = sdk_transport

    async def scenario():
        agent = create_default_jiuwen_agent(llm_config=_openai_compatible_config())
        model = internal(agent).get_llm()
        async for _chunk in model.stream(messages="Synthetic conversation."):
            pass

    asyncio.run(run(scenario))

    payload = requests[0]
    # The ReAct conversation is the path that actually runs a turn. Without
    # stream usage the streamed response carries no completion_tokens, so the
    # output-limit guard reads a value that never arrives.
    assert payload["stream"] is True
    assert payload["stream_options"] == {"include_usage": True}
    # OpenRouter vendor routing must not reach an arbitrary OpenAI-compatible
    # endpoint, and thinking must never be switched off through the serving
    # stack's chat template.
    assert "provider" not in payload
    assert "chat_template_kwargs" not in payload
    assert payload["thinking"] == {"type": "disabled"}
    assert payload["reasoning"] == {"enabled": False}


def test_text_only_service_no_longer_passes_connection_test(sdk_transport):
    requests, _clients, handler, run = sdk_transport

    def reject_tools(payload):
        if payload.get("tools") and payload.get("tool_choice") == "auto":
            return httpx.Response(
                400,
                json={
                    "error": {
                        "type": "InvalidParameter",
                        "param": "tool_choice",
                        "message": "Expected an object. Synthetic endpoint https://llm.example.net/v1",
                    }
                },
            )
        return _completion(payload)

    handler[0] = reject_tools
    result = asyncio.run(run())

    assert result["success"] is False
    assert "参数" in result["message"]
    assert "example.net" not in result["message"]
    assert len(requests) == 1


@pytest.mark.parametrize(
    "status, expected", [(401, "鉴权"), (429, "限流"), (500, "调用失败")]
)
def test_probe_sanitizes_upstream_errors(sdk_transport, status, expected):
    _requests, _clients, handler, run = sdk_transport

    def _handler(_payload):
        return httpx.Response(
            status,
            json={
                "error": {
                    "message": synthetic_secret("probe-upstream-error"),
                }
            },
        )

    handler[0] = _handler
    result = asyncio.run(run())
    assert result["success"] is False
    assert expected in result["message"]
    assert synthetic_secret("probe-upstream-error") not in result["message"]


def test_probe_rejects_empty_stream(sdk_transport):
    _requests, _clients, handler, run = sdk_transport

    def _handler(_payload):
        return httpx.Response(
            200,
            headers={"content-type": "text/event-stream"},
            text="data: [DONE]\n\n",
        )

    handler[0] = _handler
    result = asyncio.run(run())
    assert result["success"] is False


def test_global_test_uses_selected_draft_and_current_event_loop(monkeypatch):
    config = _config()
    captured = []
    profile = {"id": "model_demo", **vars(config)}
    monkeypatch.setattr(
        "config.system_config.build_effective_section_config",
        lambda *_: (
            "llm_profiles",
            {"profiles": [profile]},
        ),
    )

    async def probe(selected):
        captured.append((selected, asyncio.get_running_loop()))
        return {"success": True, "message": "Synthetic test passed"}

    monkeypatch.setattr(model_probe, "check_jiuwen_model_connection", probe)

    async def scenario():
        result = await check_config("llm_profiles", {"profile_id": "model_demo"})
        assert result["success"] is True
        assert result["tested_at"]
        assert captured[0][1] is asyncio.get_running_loop()
        assert captured[0][0].base_url == config.base_url
        assert captured[0][0].api_key == config.api_key

    asyncio.run(scenario())


@pytest.mark.parametrize("success", [True, False])
def test_global_api_awaits_model_probe(monkeypatch, success):
    from api.auth.auth import require_admin_user
    from api.routes.system_config import system_config_router
    from api.testing import TestApplication
    from fastapi.testclient import TestClient

    async def probe(config):
        assert config.model == "model_demo"
        assert config.api_key == synthetic_secret("model-connection-probe")
        return {"success": success, "message": "Synthetic probe result"}

    monkeypatch.setattr(model_probe, "check_jiuwen_model_connection", probe)
    app = TestApplication()

    def _no_admin() -> None:
        return None

    app.dependency_overrides[require_admin_user] = _no_admin
    app.include_router(system_config_router)
    with TestClient(app) as client:
        response = client.post(
            "/api/system-config/test",
            json={
                "section": "llm_profiles",
                "data": {
                    "profile_id": "model_demo",
                    "profiles": [{"id": "model_demo", **vars(_config())}],
                },
            },
        )
    assert response.status_code == 200
    assert response.json()["success"] is success
    assert response.json()["message"] == "Synthetic probe result"
    assert response.json()["tested_at"]


def test_probe_timeout_and_cancellation(monkeypatch):
    finished = []

    async def pending(_config):
        try:
            await asyncio.Event().wait()
        finally:
            finished.append(True)

    monkeypatch.setattr(model_probe, "_check_streaming_request", pending)
    monkeypatch.setattr(model_probe, "MODEL_PROBE_TIMEOUT_SECONDS", 0.01)
    result = asyncio.run(model_probe.check_jiuwen_model_connection(_config()))
    assert result["success"] is False
    assert "超时" in result["message"]
    assert finished == [True]

    async def cancel():
        task = asyncio.create_task(model_probe.check_jiuwen_model_connection(_config()))
        await asyncio.sleep(0)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task

    asyncio.run(cancel())
