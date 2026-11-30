# coding: utf-8

"""DFX-001 批一：provider 管线与兼容件的判据。

- TrajectoryProvider：Resource 三件套、scope.name 固定、采样越界即抛、停机幂等；
- SessionIdSpanProcessor：session.id 注入（引擎 ContextVar 有值时写入、已写入不覆盖、取不到跳过）；
- CompatSpanExporter：时间属性 ISO 8601 重写、解析不出时移除、其余属性不动；
- OtelJsonAgentHandler._to_json：dict→合法 JSON、str 原样、不可序列化退 str。
"""
from __future__ import annotations

import json

import pytest
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from agent_runtime.adapters.outbound.trajectory.compat_exporter import (
    CompatSpanExporter,
    _to_iso_z,
)
from agent_runtime.adapters.outbound.trajectory.json_handler import _to_json
from agent_runtime.adapters.outbound.trajectory.processors import SessionIdSpanProcessor
from agent_runtime.adapters.outbound.trajectory.provider import (
    TRACER_NAME,
    TrajectoryProvider,
)


# ── provider ──
def _started_span(provider: TrajectoryProvider):
    """经公开的 tracer 起一条 span，读它带的 Resource 与作用域。

    不结束它：结束即进批导队列，停机时要往默认端点导出，单测里没有接收方。
    """
    return provider.tracer.start_span("probe")


def test_provider_resource_and_scope_name() -> None:
    provider = TrajectoryProvider(service_name="svc-a", service_instance_id="inst-1")
    span = _started_span(provider)
    assert span.resource.attributes["service.name"] == "svc-a"
    assert span.resource.attributes["service.instance.id"] == "inst-1"
    assert span.instrumentation_scope.name == TRACER_NAME
    provider.shutdown()


def test_provider_generates_instance_id_when_absent() -> None:
    provider = TrajectoryProvider(service_name="svc-b")
    assert _started_span(provider).resource.attributes["service.instance.id"]
    provider.shutdown()


def test_provider_sample_rate_out_of_range_fails() -> None:
    with pytest.raises(ValueError, match="越界"):
        TrajectoryProvider(service_name="svc", sample_rate=1.5)


def test_provider_illegal_protocol_fails() -> None:
    with pytest.raises(ValueError, match="非法 OTLP 协议"):
        TrajectoryProvider(service_name="svc", protocol="carrier-pigeon")


def test_provider_shutdown_is_idempotent_and_swallows() -> None:
    """shutdown() 幂等且**吞掉底层失败**——后半句必须让底层真的失败才算数
    （评审二轮实证：此前从未让 provider/exporter 失败过，「吞掉」零覆盖）。
    """
    from opentelemetry.sdk.trace import SpanProcessor

    class _BoomProcessor(SpanProcessor):
        """刷空与关停都抛错：经公开挂点接进管线，让底层 provider 的两步真的失败。"""

        armed = True

        def force_flush(self, timeout_millis: int = 30000) -> bool:
            if self.armed:
                raise RuntimeError("exporter down")
            return True

        def shutdown(self) -> None:
            if self.armed:
                raise RuntimeError("exporter down")

    boom = _BoomProcessor()
    provider = TrajectoryProvider(service_name="svc")
    provider.add_span_processor(boom)
    try:
        provider.shutdown()  # 底层全崩也不抛
        provider.shutdown()  # 第二次也不抛
    finally:
        #: 底层关停抛错时 SDK 没撤掉它登记的退出钩子，进程退出时还会再关一次；撤防免得在测试外抛。
        boom.armed = False


# ── SessionIdSpanProcessor ──
class _FakeSession:
    def __init__(self, sid: str) -> None:
        self._sid = sid

    def get_session_id(self) -> str:
        return self._sid


def _start_span_with_processor(processor, set_session=None):
    exporter = InMemorySpanExporter()
    from opentelemetry.sdk.trace import TracerProvider as SdkTP

    tp = SdkTP()
    tp.add_span_processor(processor)
    tp.add_span_processor(SimpleSpanProcessor(exporter))
    if set_session is not None:
        from openjiuwen.core.session import _current_session

        _current_session.set(set_session)
    try:
        with tp.get_tracer("t").start_as_current_span("s"):
            pass
    finally:
        if set_session is not None:
            from openjiuwen.core.session import _current_session

            _current_session.set(None)
    return exporter.get_finished_spans()


def test_session_id_injected_from_engine_contextvar() -> None:
    spans = _start_span_with_processor(SessionIdSpanProcessor(), set_session=_FakeSession("conv-1"))
    assert spans and spans[0].attributes.get("session.id") == "conv-1"


def test_session_id_absent_when_no_session() -> None:
    spans = _start_span_with_processor(SessionIdSpanProcessor(), set_session=None)
    assert spans and "session.id" not in (spans[0].attributes or {})


def test_session_id_not_overwritten() -> None:
    exporter = InMemorySpanExporter()
    from opentelemetry.sdk.trace import TracerProvider as SdkTP

    tp = SdkTP()
    tp.add_span_processor(SessionIdSpanProcessor())
    tp.add_span_processor(SimpleSpanProcessor(exporter))
    with tp.get_tracer("t").start_as_current_span("s", attributes={"session.id": "from-middleware"}):
        pass
    spans = exporter.get_finished_spans()
    assert spans[0].attributes["session.id"] == "from-middleware"


# ── CompatSpanExporter ──
def test_time_attr_rewritten_to_iso_with_tz() -> None:
    rewritten = _to_iso_z("2026-08-25 10:00:00.123456")
    assert rewritten.startswith("2026-08-25T10:00:00.123456")
    # 必须是 ISO 8601 且带时区
    from datetime import datetime

    parsed = datetime.fromisoformat(rewritten)
    assert parsed.tzinfo is not None


def test_time_attr_unparseable_returns_empty() -> None:
    assert _to_iso_z("not-a-time") == ""
    assert _to_iso_z("") == ""
    assert _to_iso_z(None) == ""


def test_exporter_rewrites_and_removes_and_leaves_others() -> None:
    memory = InMemorySpanExporter()
    compat = CompatSpanExporter(memory)
    from opentelemetry.sdk.trace import TracerProvider as SdkTP

    tp = SdkTP()
    tp.add_span_processor(SimpleSpanProcessor(compat))
    with tp.get_tracer("t").start_as_current_span(
        "s",
        attributes={
            "openjiuwen.start_time": "2026-08-25 10:00:00",
            "openjiuwen.end_time": "garbage",
            "gen_ai.prompt": "keep-me",
        },
    ):
        pass
    spans = memory.get_finished_spans()
    attrs = spans[0].attributes
    assert "T" in attrs["openjiuwen.start_time"]  # 被重写为 ISO
    assert "openjiuwen.end_time" not in attrs      # 解析不出被移除
    assert attrs["gen_ai.prompt"] == "keep-me"     # 其余属性不动


# ── _to_json ──
def test_to_json_dict_becomes_valid_json() -> None:
    out = _to_json({"query": "查余额", "n": 1})
    assert json.loads(out) == {"query": "查余额", "n": 1}
    assert "'" not in out  # 不是 Python repr


def test_to_json_str_passthrough() -> None:
    assert _to_json('{"a": 1}') == '{"a": 1}'
    assert _to_json("plain") == "plain"


def test_to_json_unserializable_falls_back_to_str() -> None:
    class Weird:
        _marker = "weird-repr"

        def __str__(self) -> str:
            return self._marker  # 引用实例属性（门禁 G.CLS.07：__str__ 是协议方法不能 static）

    # default=str 保底也能兜住；构造一个 default 也炸的
    assert _to_json(Weird()) in ('"weird-repr"', "weird-repr")


# ── TurnIndexSpanProcessor（批二 cascade.turn_index，version-scope 注3）──
def _start_named_span_with_round(name: str, round_seq: int):
    from agent_runtime.adapters.outbound.trajectory.processors import (
        TurnIndexSpanProcessor,
    )
    from agent_runtime.adapters.trajectory_context import (
        set_current_round,
    )

    exporter = InMemorySpanExporter()
    from opentelemetry.sdk.trace import TracerProvider as SdkTP

    tp = SdkTP()
    tp.add_span_processor(TurnIndexSpanProcessor())
    tp.add_span_processor(SimpleSpanProcessor(exporter))
    set_current_round(round_seq)
    try:
        with tp.get_tracer("t").start_as_current_span(name):
            pass
    finally:
        set_current_round(0)
    return exporter.get_finished_spans()


def test_turn_index_written_on_chain_span() -> None:
    spans = _start_named_span_with_round("chain.主Agent", 2)
    assert spans[0].attributes["cascade.turn_index"] == 2


def test_turn_index_absent_on_non_chain_span() -> None:
    spans = _start_named_span_with_round("llm.kimi-k2", 2)
    assert "cascade.turn_index" not in (spans[0].attributes or {})


def test_turn_index_absent_without_round() -> None:
    """批二未启用/未开轮（round=0）时属性缺省——不虚报。"""
    spans = _start_named_span_with_round("chain.主Agent", 0)
    assert "cascade.turn_index" not in (spans[0].attributes or {})
