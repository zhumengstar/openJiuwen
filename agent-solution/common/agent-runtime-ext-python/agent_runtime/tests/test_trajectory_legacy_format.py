# coding: utf-8

"""DFX-001 批一：与存量 a2a_service（otel_span_helper）的格式一致性判据。

锁定三类自建 span 的属性词表与存量 `otel_span_helper.py` 的对齐关系：
- `http.request`：method/route/session.id/trace.id/agent.name 五件套（存量词表）+ 契约超集（请求/响应摘要）；
- `service.versatile_adapter`：dispatch_mode/query_intent/session.id（存量核心）+ state/elapsed_ms（契约 :68）；
- `sub_agent.dispatch`：entity_id/entity_name/query/sub_agent_url/sub_task_path/context_id（存量词表）
  + remote_task_id/state/elapsed_ms（契约 :68）；
- **不得再出现自造的 `openjiuwen.va.conversation_id`**（词表外属性曾混入）。
"""
from __future__ import annotations

from opentelemetry.sdk.trace import TracerProvider as SdkTP
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from agent_runtime.adapters.inbound.trajectory.middleware import (
    TraceRootMiddleware,
    _request_attrs,
)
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


class _DirectoryEntry:
    def __init__(self) -> None:
        self.name = "余额助手"
        self.url = "http://remote-agent:8090/a2a/"  # NOSONAR(S5332)
        self.agent_id = "balance-agent"
        self.skills = []
        self.available = True


class _Directory:
    @staticmethod
    def get(agent_id):
        return _DirectoryEntry() if agent_id == "balance-agent" else None


# ── http.request：存量五件套 ──
def test_http_request_attrs_cover_legacy_vocabulary() -> None:
    attrs = _request_attrs(
        {"method": "POST", "path": "/a2a/"},
        b'{"params":{"message":{"contextId":"conv-1"}}}',
        "conv-1",
        agent_name="edp-agent",
    )
    # 存量 otel_span_helper.start_http_request_span 的属性词表
    assert attrs["http.request.method"] == "POST"
    assert attrs["http.route"] == "/a2a/"
    assert attrs["session.id"] == "conv-1"
    assert attrs["openjiuwen.agent.name"] == "edp-agent"


def test_agent_name_falls_back_to_path_parsing() -> None:
    attrs = _request_attrs(
        {"method": "POST", "path": "/v1/proj/agents/edp_agent/conversations/conv-2"},
        b"{}",
        "conv-2",
    )
    assert attrs["openjiuwen.agent.name"] == "edp_agent"


async def test_http_root_span_vocabulary_end_to_end() -> None:
    tracer, exporter = _make_tracer()

    async def app(scope, receive, send):
        await send({"type": "http.response.start", "status": 200})
        await send({"type": "http.response.body", "body": b"data: {}\n\n", "more_body": False})

    mw = TraceRootMiddleware(app, tracer=tracer, agent_name="edp-agent")
    messages = [{"type": "http.request", "body": b'{"params":{"message":{"contextId":"conv-1"}}}', "more_body": False}]

    async def receive():
        return messages.pop(0) if messages else {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        pass

    await mw({"type": "http", "path": "/a2a/", "method": "POST"}, receive, send)
    attrs = exporter.get_finished_spans()[0].attributes
    for key in ("http.request.method", "http.route", "session.id", "openjiuwen.agent.name"):
        assert key in attrs, f"缺少存量词表属性 {key}"


# ── sub_agent.dispatch：存量词表 + directory ──
async def test_dispatch_attrs_cover_legacy_vocabulary_with_directory() -> None:
    tracer, exporter = _make_tracer()

    async def fake_call(agent_id, message, **kwargs):
        yield 1

    out = []
    async for c in _dispatch_stream(
        tracer,
        _DispatchCall(
            fake_call, "balance-agent", "查余额",
            {"context_id": "conv-1",
             "session_context": {"sub_task_path": ["root", "balance-agent"]}},
            _Directory(),
        ),
    ):
        out.append(c)
    assert out == [1]
    attrs = exporter.get_finished_spans()[0].attributes
    # 存量 otel_span_helper.start_sub_agent_dispatch_span 的词表
    assert attrs["openjiuwen.subagent.entity_id"] == "balance-agent"
    assert attrs["openjiuwen.subagent.entity_name"] == "余额助手"
    assert attrs["openjiuwen.subagent.query"] == "查余额"
    assert (
        attrs["openjiuwen.subagent.sub_agent_url"] == "http://remote-agent:8090/a2a/"  # NOSONAR(S5332)
    )
    assert attrs["openjiuwen.subagent.sub_task_path"] == "root/balance-agent"
    assert attrs["openjiuwen.subagent.context_id"] == "conv-1"


async def test_dispatch_without_directory_degrades_gracefully() -> None:
    tracer, exporter = _make_tracer()

    async def fake_call(agent_id, message, **kwargs):
        yield 1

    out = [c async for c in _dispatch_stream(tracer, _DispatchCall(fake_call, "x", "q", {}))]
    assert out == [1]
    attrs = exporter.get_finished_spans()[0].attributes
    assert "openjiuwen.subagent.entity_name" not in attrs
    assert "openjiuwen.subagent.sub_agent_url" not in attrs
    assert "openjiuwen.subagent.sub_task_path" not in attrs


# ── service.versatile_adapter：存量核心属性、无词表外自造 ──
async def test_versatile_attrs_match_legacy_vocabulary() -> None:
    tracer, exporter = _make_tracer()

    async def fake_stream(request):
        yield 1

    class _Req:
        conversation_id = "conv-1"

        @staticmethod
        def last_user_query() -> str:
            return "查余额"

    wrapped = wrap_versatile_stream(tracer)(fake_stream)
    out = [c async for c in wrapped(_Req())]
    assert out == [1]
    attrs = exporter.get_finished_spans()[0].attributes
    assert attrs["openjiuwen.va.dispatch_mode"] == "single"
    assert attrs["openjiuwen.va.query_intent"] == "查余额"
    # 词表外的自造属性不得再出现
    assert "openjiuwen.va.conversation_id" not in attrs
    # 存量的 query_description 是 EDP 业务字段（delegate.task_description）——
    # 通用 runtime 的 versatile 代理无此输入源，按「读不到则不写」缺省
    # （version-scope :68 词表也不含它；见 egress.py 注释与设计 §4.5）。
    assert "openjiuwen.va.query_description" not in attrs
