# coding: utf-8

"""DFX-001 批一：TraceRootMiddleware（http.request SERVER 根 span）与出站 span 判据。

- 根 span：SERVER kind、session.id 两路写入、请求体摘要合法 JSON、SSE 事件计数与完成标记；
- 请求体缓存重放：下游端点必须读得到完整请求体（不然下游永远等不到）；
- 非拦截路径（健康检查等）不产 span；
- 出站 dispatch span：属性、成功/失败状态、**出错不重复调用出站**（副作用红线）。
"""
from __future__ import annotations

import asyncio
import json

import pytest
from opentelemetry.sdk.trace import TracerProvider as SdkTP
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from agent_runtime.adapters.inbound.trajectory.identity import conversation_id_of
from agent_runtime.adapters.inbound.trajectory.middleware import TraceRootMiddleware
from agent_runtime.adapters.outbound.trajectory.egress import (
    _dispatch_stream,
    _DispatchCall,
    wrap_versatile_stream,
)


def _make_tracer():
    exporter = InMemorySpanExporter()
    tp = SdkTP()
    tp.add_span_processor(SimpleSpanProcessor(exporter))
    return tp.get_tracer("t"), exporter


async def _run_app(tracer, path="/a2a/", body=b'{"params":{"message":{"contextId":"conv-9"}}}'):
    """驱动一个最小 ASGI 应用走中间件，返回（端点收到的 body, 响应统计）。"""
    received = {}

    async def app(scope, receive, send):
        chunks = []
        while True:
            msg = await receive()
            chunks.append(msg.get("body", b""))
            if not msg.get("more_body"):
                break
        received["body"] = b"".join(chunks)
        await send({"type": "http.response.start", "status": 200})
        await send({"type": "http.response.body", "body": b"data: {}\n\n", "more_body": True})
        await send({"type": "http.response.body", "body": b"data: {}\n\n", "more_body": False})

    middleware = TraceRootMiddleware(app, tracer=tracer)
    messages = [{"type": "http.request", "body": body, "more_body": False}]

    async def receive():
        return messages.pop(0) if messages else {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        pass

    await middleware({"type": "http", "path": path, "method": "POST"}, receive, send)
    return received


async def test_replay_body_delegates_to_real_receive() -> None:
    """回放通道在 body 给完后委托原始 receive——disconnect 等后续消息必须透传。

    **这条判据能失败**（DEFECT-DFX-D1）：旧回放通道永远自给自足地返回空
    `http.request`——sse_starlette 的断连监听在它上面永远等不到
    `http.disconnect`，而立即返回的 await 不让出事件循环：监听协程忙轮询
    占满 CPU，整个事件循环饿死（开轨迹后首个流式请求零帧、全服务冻结）。
    """
    from agent_runtime.adapters.inbound.trajectory.middleware import _replay_body

    remaining = [{"type": "http.disconnect"}]

    async def real_receive() -> dict:
        return remaining.pop(0) if remaining else {"type": "http.disconnect"}

    replay = _replay_body(b'{"a":1}', real_receive)
    first = await replay()
    assert first == {"type": "http.request", "body": b'{"a":1}', "more_body": False}
    assert await replay() == {"type": "http.disconnect"}  # 透传，不是空 http.request


async def test_disconnect_listener_terminates_through_middleware() -> None:
    """开轨迹后 SSE 断连监听能正常终止（D1 的端到端形态回归）。

    下游照 sse_starlette `_listen_for_disconnect` 的真实形态起监听：循环
    `await receive()` 等 `http.disconnect`。旧回放通道下它永远等不到、且
    每次 receive 立即返回——忙轮询形态在本测试里体现为轮次计数打满上限；
    修复后客户端断开即透传终止。
    """
    tracer, _ = _make_tracer()
    polls = {"n": 0, "stopped": False}

    async def app(scope, receive, send):
        await send({"type": "http.response.start", "status": 200})
        while True:
            message = await receive()
            polls["n"] += 1
            if polls["n"] > 1000:
                return  # 忙轮询形态：立即返回的 receive 让循环瞬间打满
            if message["type"] == "http.disconnect":
                polls["stopped"] = True
                return

    middleware = TraceRootMiddleware(app, tracer=tracer)
    messages = [
        {"type": "http.request", "body": b'{"params":{}}', "more_body": False},
        {"type": "http.disconnect"},
    ]

    async def receive() -> dict:
        if messages:
            return messages.pop(0)
        await asyncio.sleep(3600)  # 之后通道只剩挂起（真实通道的形态）
        return {"type": "http.request", "body": b"", "more_body": False}

    async def send(message: dict) -> None:
        pass

    await middleware({"type": "http", "path": "/a2a/", "method": "POST"}, receive, send)
    assert polls["stopped"], "断连监听未收到 http.disconnect——回放通道不透传"
    assert polls["n"] <= 2, f"receive 被忙轮询 {polls['n']} 次——事件循环饿死形态"


async def test_root_span_covers_request_and_replays_body() -> None:
    tracer, exporter = _make_tracer()
    received = await _run_app(tracer)
    spans = exporter.get_finished_spans()
    assert len(spans) == 1
    span = spans[0]
    assert span.name == "http.request"
    assert span.kind.name == "SERVER"
    assert span.attributes["session.id"] == "conv-9"
    assert json.loads(span.attributes["openjiuwen.http.request_body"])
    summary = json.loads(span.attributes["openjiuwen.http.response_summary"])
    assert summary["status"] == 200
    assert summary["events"] == 2
    assert summary["completed"] == "finished"
    # 请求体被重放——下游读到的与中间件读到的一致
    assert received["body"] == b'{"params":{"message":{"contextId":"conv-9"}}}'


async def test_non_intercepted_path_produces_no_span() -> None:
    tracer, exporter = _make_tracer()
    await _run_app(tracer, path="/health", body=b"")
    assert len(exporter.get_finished_spans()) == 0


def test_conversation_id_extraction_forms() -> None:
    assert conversation_id_of({"path": "/v1/p/agents/a/conversations/conv-7"}, b"") == "conv-7"
    assert conversation_id_of(
        {"path": "/a2a/"}, b'{"params":{"message":{"contextId":"conv-8"}}}'
    ) == "conv-8"
    assert conversation_id_of({"path": "/a2a/"}, b"not-json") == ""


# ── 出站 dispatch span ──
async def test_dispatch_span_success() -> None:
    tracer, exporter = _make_tracer()

    async def fake_call(agent_id, message, **kwargs):
        for i in range(3):
            yield i

    out = []
    async for chunk in _dispatch_stream(
        tracer, _DispatchCall(fake_call, "remote-x", "查余额", {"context_id": "conv-1"})
    ):
        out.append(chunk)
    assert out == [0, 1, 2]
    spans = exporter.get_finished_spans()
    assert len(spans) == 1
    span = spans[0]
    assert span.name == "sub_agent.dispatch"
    assert span.kind.name == "CLIENT"
    assert span.attributes["openjiuwen.subagent.entity_id"] == "remote-x"
    assert span.attributes["openjiuwen.subagent.state"] == "done"
    assert "openjiuwen.subagent.elapsed_ms" in span.attributes


async def test_dispatch_span_error_recorded_and_call_not_duplicated() -> None:
    """出站抛错时：span 记错误、异常原样上抛，**绝不重复执行出站**（副作用红线）。"""
    tracer, exporter = _make_tracer()
    calls = []

    async def fake_call(agent_id, message, **kwargs):
        calls.append(1)
        yield 1
        raise RuntimeError("remote down")

    with pytest.raises(RuntimeError, match="remote down"):
        async for _ in _dispatch_stream(tracer, _DispatchCall(fake_call, "remote-x", "q", {})):
            pass
    assert len(calls) == 1  # 关键断言：没有重跑
    span = exporter.get_finished_spans()[0]
    assert span.attributes["openjiuwen.subagent.state"] == "error"
    assert span.status.status_code.name == "ERROR"


async def test_versatile_span_wraps_stream() -> None:
    tracer, exporter = _make_tracer()

    async def fake_stream(request):
        yield "a"
        yield "b"

    class _Req:
        conversation_id = "conv-2"

        @staticmethod
        def last_user_query() -> str:
            return "查余额"

    wrapped = wrap_versatile_stream(tracer)(fake_stream)
    out = [c async for c in wrapped(_Req())]
    assert out == ["a", "b"]
    span = exporter.get_finished_spans()[0]
    assert span.name == "service.versatile_adapter"
    assert span.attributes["openjiuwen.va.dispatch_mode"] == "single"
    assert span.attributes["openjiuwen.va.state"] == "done"


# ── W10：客户端断开直接回 400 ──
async def test_disconnect_during_body_returns_400_not_passthrough() -> None:
    tracer, exporter = _make_tracer()
    entered = []

    async def app(scope, receive, send):
        entered.append(True)
        # 下游若被进入，会死等一个不可能到达的完整体——判据断言它根本没被进入
        await receive()

    middleware = TraceRootMiddleware(app, tracer=tracer)
    messages = [
        {"type": "http.request", "body": b'{"partial":', "more_body": True},
        {"type": "http.disconnect"},
    ]

    async def receive():
        return messages.pop(0)

    sent = []

    async def send(message):
        sent.append(message)

    await middleware({"type": "http", "path": "/a2a/", "method": "POST"}, receive, send)
    assert entered == []  # 下游未被进入
    assert sent[0]["status"] == 400
    assert sent[-1]["type"] == "http.response.body"
    assert len(exporter.get_finished_spans()) == 0  # 无轨迹


# ── M1：versatile 出站 traceparent 经 caller_headers 缝 ──
def test_propagation_headers_from_current_span() -> None:
    from agent_runtime.adapters.outbound.versatile.handler import _propagation_headers

    tracer, _ = _make_tracer()
    # 无当前 span：空表（不伪造链路头）
    assert _propagation_headers() == {}
    with tracer.start_as_current_span("service.versatile_adapter") as span:
        headers = _propagation_headers()
    sc = span.get_span_context()
    assert headers["traceparent"] == (
        f"00-{sc.trace_id:032x}-{sc.span_id:016x}-{int(sc.trace_flags):02x}"
    )
