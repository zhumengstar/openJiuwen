# coding: utf-8

"""DFX-001 批一第一轮评审修复的回归判据。

锁定修复项：
- ❌-1 下游业务异常不触发 app 重跑（副作用红线，评审已实测复现的形态）；
- ❌-2 包装后的中间件透出 `app.state`（双入口共享 provider 的通道不断）；
- ❌-3 http 协议端点自动补 `/v1/traces`（http 上报路径真正可用）；
- ⚠️-6 非法配置启动期暴露（ValueError 上抛，不降级为静默关闭）；
- ⚠️-9 提前收尾/协作式取消不标 ERROR（cancelled 而非 error）。
"""
from __future__ import annotations

import json

import pytest
from opentelemetry.sdk.trace import TracerProvider as SdkTP
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from agent_runtime.adapters.inbound.trajectory.middleware import TraceRootMiddleware
from agent_runtime.adapters.outbound.trajectory.egress import _dispatch_stream, _DispatchCall
from agent_runtime.adapters.outbound.trajectory.provider import _otlp_exporter
from agent_runtime.bootstrap.config.runtime_config import OtelConfig, RuntimeConfig
from agent_runtime.bootstrap.trajectory import maybe_assemble


def _make_tracer():
    exporter = InMemorySpanExporter()
    tp = SdkTP()
    tp.add_span_processor(SimpleSpanProcessor(exporter))
    return tp.get_tracer("t"), exporter


# ── ❌-1：下游异常不重跑 ──
async def test_downstream_exception_does_not_rerun_app() -> None:
    """FastAPI 发完 500 会重抛异常——中间件若回退重调，请求处理就完整跑两遍。"""
    tracer, _ = _make_tracer()
    invocations = []

    async def failing_app(scope, receive, send):
        invocations.append(1)
        raise RuntimeError("业务异常")

    mw = TraceRootMiddleware(failing_app, tracer=tracer)
    messages = [{"type": "http.request", "body": b"{}", "more_body": False}]

    async def receive():
        return messages.pop(0) if messages else {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        pass

    with pytest.raises(RuntimeError, match="业务异常"):
        await mw({"type": "http", "path": "/a2a/", "method": "POST"}, receive, send)
    assert len(invocations) == 1  # 关键断言：不重跑


# ── ❌-2：包装后 state 可达 ──
async def test_wrapped_app_exposes_state_via_getattr() -> None:
    tracer, _ = _make_tracer()

    class _FakeApp:
        def __init__(self) -> None:
            self.state = type("State", (), {"trajectory": "asm", "orchestrator": "orch"})()

        async def __call__(self, scope, receive, send):
            pass

    mw = TraceRootMiddleware(_FakeApp(), tracer=tracer)
    assert mw.state.trajectory == "asm"
    assert mw.state.orchestrator == "orch"
    with pytest.raises(AttributeError):
        _ = mw.no_such_attribute


# ── ❌-3：http 端点补 /v1/traces ──
def test_http_endpoint_appends_v1_traces() -> None:
    exporter = _otlp_exporter("http", "http://collector:4318", {}, 10.0)  # NOSONAR(S5332)
    endpoint = getattr(exporter, "_endpoint", "")
    assert endpoint.endswith("/v1/traces")


def test_http_endpoint_not_duplicated_when_present() -> None:
    exporter = _otlp_exporter("http", "http://collector:4318/v1/traces", {}, 10.0)  # NOSONAR(S5332)
    endpoint = getattr(exporter, "_endpoint", "")
    assert endpoint.endswith("/v1/traces") and "traces/v1" not in endpoint


def test_grpc_endpoint_untouched() -> None:
    exporter = _otlp_exporter("grpc", "http://collector:4317", {}, 10.0)  # NOSONAR(S5332)
    endpoint = getattr(exporter, "_endpoint", "")
    assert not endpoint.endswith("/v1/traces")


# ── ⚠️-6：非法配置启动期暴露 ──
def test_illegal_protocol_fails_at_startup_not_silently_disabled() -> None:
    with pytest.raises(ValueError, match="非法 OTLP 协议"):
        maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True, protocol="thrift")))


def test_illegal_headers_fails_at_startup(monkeypatch) -> None:
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_HEADERS", "no-equals")
    with pytest.raises(ValueError):
        maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True)))


def test_sample_rate_out_of_range_fails_at_startup() -> None:
    with pytest.raises(ValueError, match="越界"):
        maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True, sample_rate=2.0)))


# ── ⚠️-9：提前收尾不标 ERROR ──
async def test_early_close_marks_cancelled_not_error() -> None:
    tracer, exporter = _make_tracer()

    async def fake_call(agent_id, message, **kwargs):
        for i in range(100):
            yield i

    gen = _dispatch_stream(tracer, _DispatchCall(fake_call, "remote-x", "q", {}))
    results = []
    async for chunk in gen:
        results.append(chunk)
        if len(results) == 2:
            break
    await gen.aclose()

    span = exporter.get_finished_spans()[0]
    assert span.attributes["openjiuwen.subagent.state"] == "cancelled"
    assert span.status.status_code.name != "ERROR"


# ── 补充：http 端点默认路径（缺省端点也补）──
def test_default_http_endpoint_also_appended() -> None:
    exporter = _otlp_exporter("http", "http://localhost:4318", {}, 10.0)
    assert getattr(exporter, "_endpoint", "").endswith("/v1/traces")


# ── 第二轮 ⚠️-N 系列判据 ──

from agent_runtime.adapters.inbound.trajectory.middleware import _BodyReadFailed, _read_body
from agent_runtime.adapters.outbound.trajectory.session_filter_rail import SessionFilteredRail


async def _drive_middleware_with_error(tracer):
    """驱动一个会抛业务异常的下游，返回中间件产出的 span。"""

    async def failing_app(scope, receive, send):
        await send({"type": "http.response.start", "status": 500})
        await send({"type": "http.response.body", "body": b"data: x\n\n", "more_body": True})
        raise RuntimeError("boom")

    mw = TraceRootMiddleware(failing_app, tracer=tracer)
    messages = [{"type": "http.request", "body": b"{}", "more_body": False}]

    async def receive():
        return messages.pop(0) if messages else {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        pass

    try:
        await mw({"type": "http", "path": "/a2a/", "method": "POST"}, receive, send)
    except RuntimeError:
        pass


async def test_error_summary_keeps_stats_and_not_overwritten() -> None:
    """⚠️-5+N6：错误摘要不被 finally 覆写，且合并保留已捕获的 status/events。"""
    tracer, exporter = _make_tracer()
    await _drive_middleware_with_error(tracer)
    span = exporter.get_finished_spans()[0]
    summary = json.loads(span.attributes["openjiuwen.http.response_summary"])
    assert summary["completed"] == "error"
    assert summary["type"] == "RuntimeError"
    assert summary["status"] == 500   # 合并保留的捕获统计（替换式写法会丢）
    assert summary["events"] == 1


async def test_body_read_limit_fails() -> None:
    """⚠️-N2：超限请求体按读体失败处理（无 DoS 敞口）。"""
    big = b"x" * (1024 * 1024 + 1)
    messages = [{"type": "http.request", "body": big, "more_body": False}]

    async def receive():
        return messages.pop(0)

    with pytest.raises(_BodyReadFailed):
        await _read_body(receive)


async def test_disconnect_mid_body_fails() -> None:
    """⚠️-N2：半截断开不能当完整体喂给下游。"""
    messages = [
        {"type": "http.request", "body": b"half", "more_body": True},
        {"type": "http.disconnect"},
    ]

    async def receive():
        return messages.pop(0)

    with pytest.raises(_BodyReadFailed):
        await _read_body(receive)


class _FakeOtelRail:
    async def before_invoke(self, ctx) -> None:
        pass


async def test_trace_id_write_once_not_overwritten_by_derived_session() -> None:
    """⚠️-N1：根 span 已写入的业务 trace_id 不被派生子会话顶掉（真调用回写函数）。"""
    from opentelemetry import trace as ot_trace

    from agent_runtime.adapters.trajectory_context import TraceCarrier, set_carrier

    tracer, _ = _make_tracer()

    class _FakeTracer:
        _trace_id = "derived-session-uuid"

    class _FakeSession:
        @staticmethod
        def get_session_id() -> str:
            return "conv-1_2"

        @staticmethod
        def tracer():
            return _FakeTracer()

    class _Ctx:
        session = _FakeSession()

    rail = SessionFilteredRail("conv-1", _FakeOtelRail())
    with tracer.start_as_current_span("http.request") as root_span:
        root_span.set_attribute("openjiuwen.trace.id", "main-trace-uuid")
        token = set_carrier(
            TraceCarrier(otel_context=ot_trace.set_span_in_context(root_span),
                         conversation_id="conv-1")
        )
        try:
            await rail.before_invoke(_Ctx())
        finally:
            from agent_runtime.adapters.trajectory_context import reset_carrier

            reset_carrier(token)
    assert root_span.attributes["openjiuwen.trace.id"] == "main-trace-uuid"


async def test_trace_id_written_when_absent() -> None:
    """⚠️-7 对偶：未写入时正常回写引擎会话的业务 trace_id。"""
    from opentelemetry import trace as ot_trace

    from agent_runtime.adapters.trajectory_context import (
        TraceCarrier,
        reset_carrier,
        set_carrier,
    )

    tracer, _ = _make_tracer()

    class _FakeTracer:
        _trace_id = "main-trace-uuid"

    class _FakeSession:
        @staticmethod
        def get_session_id() -> str:
            return "conv-1"

        @staticmethod
        def tracer():
            return _FakeTracer()

    class _Ctx:
        session = _FakeSession()

    rail = SessionFilteredRail("conv-1", _FakeOtelRail())
    with tracer.start_as_current_span("http.request") as root_span:
        token = set_carrier(
            TraceCarrier(otel_context=ot_trace.set_span_in_context(root_span),
                         conversation_id="conv-1")
        )
        try:
            await rail.before_invoke(_Ctx())
        finally:
            reset_carrier(token)
    assert root_span.attributes["openjiuwen.trace.id"] == "main-trace-uuid"


async def test_dispatch_span_records_remote_task_id_via_observer() -> None:
    """⚠️-8：包装观察者后，子任务标识随流补写到 span。"""
    tracer, exporter = _make_tracer()

    async def fake_call(agent_id, message, **kwargs):
        notify = kwargs.get("on_remote_task_id")
        assert callable(notify), "观察者未被包装透传"
        notify("remote-task-42")
        yield 1

    out = []
    async for c in _dispatch_stream(
        tracer, _DispatchCall(fake_call, "remote-x", "q", {"on_remote_task_id": lambda rid: None})
    ):
        out.append(c)
    assert out == [1]
    span = exporter.get_finished_spans()[0]
    assert span.attributes["openjiuwen.subagent.remote_task_id"] == "remote-task-42"
