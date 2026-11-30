# coding: utf-8

"""DFX-001 批一：会话过滤委托 rail 与按请求绑定的判据。

- 归属三态：全等 / 派生子会话（`<cid>_<n>`）/ 无会话判否；
- 失配不委托（跨请求污染防线）；
- usage/finish_reason 补写：有源才写、无源不写（不虚报）；
- 零抛出硬要求：委托方炸了整个回调也不逸出；
- 绑定生命周期：注册→注销幂等、会话标识缺失降级为空绑定。
"""
from __future__ import annotations

from typing import Any

import pytest

from agent_runtime.adapters.outbound.trajectory.rail_binding import (
    bind_trajectory_rail,
)
from agent_runtime.adapters.outbound.trajectory.session_filter_rail import (
    SessionFilteredRail,
    _extract_finish_reason,
    _extract_usage,
)


class _Session:
    def __init__(self, sid: str) -> None:
        self._sid = sid

    def get_session_id(self) -> str:
        return self._sid


class _Ctx:
    def __init__(self, sid: str, response=None) -> None:
        self.session = _Session(sid) if sid else None
        self.inputs = type("Inputs", (), {"response": response})()


class _FakeOtelRail:
    """记录委托调用的替身 OtelRail。"""

    def __init__(self, llm_spans: tuple = ()) -> None:
        self.calls: list[str] = []
        #: 照引擎 OtelRail 的同名实例字段：被测 rail 从这里取当前 llm span。
        self._llm_spans: list = list(llm_spans)

    async def before_invoke(self, ctx) -> None:
        self.calls.append("before_invoke")

    async def after_invoke(self, ctx) -> None:
        self.calls.append("after_invoke")

    async def before_model_call(self, ctx) -> None:
        self.calls.append("before_model_call")

    async def after_model_call(self, ctx) -> None:
        self.calls.append("after_model_call")

    async def on_model_exception(self, ctx) -> None:
        self.calls.append("on_model_exception")


class _Span:
    def __init__(self) -> None:
        self.attrs: dict = {}

    def set_attribute(self, key, value) -> None:
        self.attrs[key] = value


class _SpanState:
    def __init__(self, span) -> None:
        self.span = span


# ── 归属 ──
@pytest.mark.parametrize("sid,expected", [
    ("conv-1", True),
    ("conv-1_2", True),
    ("conv-2", False),
    ("conv-1_x", False),
    ("", False),
])
async def test_belongs_three_states(sid, expected) -> None:
    """归属判否即不委托：经钩子观察委托方有没有被调到。"""
    otel = _FakeOtelRail()
    rail = SessionFilteredRail("conv-1", otel)
    await rail.before_invoke(_Ctx(sid))
    assert (otel.calls == ["before_invoke"]) is expected, otel.calls


async def test_mismatch_does_not_delegate() -> None:
    otel = _FakeOtelRail()
    rail = SessionFilteredRail("conv-1", otel)
    ctx = _Ctx("conv-2")
    await rail.before_invoke(ctx)
    await rail.after_model_call(ctx)
    assert otel.calls == []


async def test_match_delegates_all_five_hooks() -> None:
    otel = _FakeOtelRail()
    rail = SessionFilteredRail("conv-1", otel)
    ctx = _Ctx("conv-1")
    await rail.before_invoke(ctx)
    await rail.after_invoke(ctx)
    await rail.before_model_call(ctx)
    await rail.after_model_call(ctx)
    await rail.on_model_exception(ctx)
    assert otel.calls == [
        "before_invoke", "after_invoke", "before_model_call",
        "after_model_call", "on_model_exception",
    ]


async def test_callbacks_registered_are_exactly_eight() -> None:
    """五个批一委托钩子 + 三个批二工具审计钩子（X3：before/after/exception）。"""
    from openjiuwen.core.single_agent.rail.base import AgentCallbackEvent

    rail = SessionFilteredRail("conv-1", _FakeOtelRail())
    events = set(rail.get_callbacks().keys())
    assert events == {
        AgentCallbackEvent.BEFORE_INVOKE,
        AgentCallbackEvent.AFTER_INVOKE,
        AgentCallbackEvent.BEFORE_MODEL_CALL,
        AgentCallbackEvent.AFTER_MODEL_CALL,
        AgentCallbackEvent.ON_MODEL_EXCEPTION,
        AgentCallbackEvent.BEFORE_TOOL_CALL,
        AgentCallbackEvent.AFTER_TOOL_CALL,
        AgentCallbackEvent.ON_TOOL_EXCEPTION,
    }


# ── usage 补写 ──
async def test_backfill_writes_usage_and_finish_reason() -> None:
    llm_span = type("S", (), {"invoke_id": "inv-1"})()
    otel = _FakeOtelRail(llm_spans=(llm_span,))
    otel_span = _Span()
    rail = SessionFilteredRail(
        "conv-1", otel, span_accessor=lambda invoke_id: _SpanState(otel_span)
    )
    response = {
        "usage": {"prompt_tokens": 12, "completion_tokens": 8},
        "choices": [{"finish_reason": "stop"}],
    }
    await rail.after_model_call(_Ctx("conv-1", response=response))
    assert otel_span.attrs["gen_ai.usage.input_tokens"] == 12
    assert otel_span.attrs["gen_ai.usage.output_tokens"] == 8
    assert otel_span.attrs["openjiuwen.llm.finish_reason"] == "stop"


async def test_backfill_writes_nothing_when_absent() -> None:
    otel = _FakeOtelRail(llm_spans=(type("S", (), {"invoke_id": "inv-1"})(),))
    otel_span = _Span()
    rail = SessionFilteredRail(
        "conv-1", otel, span_accessor=lambda invoke_id: _SpanState(otel_span)
    )
    await rail.after_model_call(_Ctx("conv-1", response={"text": "无用量"}))
    assert otel_span.attrs == {}


def test_extract_usage_both_key_families() -> None:
    assert _extract_usage({"usage": {"input_tokens": 1, "output_tokens": 2}}) == {
        "input_tokens": 1, "output_tokens": 2,
    }
    obj = type("R", (), {"usage": type("U", (), {"prompt_tokens": 3, "completion_tokens": 4})()})()
    assert _extract_usage(obj) == {"input_tokens": 3, "output_tokens": 4}


def test_extract_finish_reason_forms() -> None:
    assert _extract_finish_reason({"finish_reason": "stop"}) == "stop"
    assert _extract_finish_reason({"choices": [{"finish_reason": "length"}]}) == "length"
    assert _extract_finish_reason({}) == ""


# ── 零抛出 ──
async def test_delegation_exception_never_escapes() -> None:
    class _BoomRail(_FakeOtelRail):
        async def before_invoke(self, ctx) -> None:
            raise RuntimeError("boom")

    rail = SessionFilteredRail("conv-1", _BoomRail())
    await rail.before_invoke(_Ctx("conv-1"))  # 不抛


# ── 绑定 ──
class _Manager:
    def __init__(self) -> None:
        self.registered: list = []
        self.unregistered: list = []

    async def register_rail(self, rail, target) -> None:
        self.registered.append(rail)

    async def unregister_rail(self, rail, target) -> None:
        self.unregistered.append(rail)


class _Target:
    def __init__(self, manager) -> None:
        self.callback_manager = manager


async def test_bind_registers_and_close_unregisters_idempotently() -> None:
    manager = _Manager()
    binding = await bind_trajectory_rail(
        _Target(manager),
        conversation_id="conv-1",
        rail_factory=lambda cid: SessionFilteredRail(cid, _FakeOtelRail()),
    )
    assert len(manager.registered) == 1
    await binding.close()
    await binding.close()  # 幂等
    assert manager.unregistered == manager.registered


async def test_empty_conversation_id_degrades_to_noop_binding() -> None:
    manager = _Manager()
    binding = await bind_trajectory_rail(
        _Target(manager),
        conversation_id="",
        rail_factory=lambda cid: SessionFilteredRail(cid, _FakeOtelRail()),
    )
    assert manager.registered == []
    await binding.close()  # 不抛


async def test_no_callback_manager_degrades() -> None:
    binding = await bind_trajectory_rail(
        object(),
        conversation_id="conv-1",
        rail_factory=lambda cid: SessionFilteredRail(cid, _FakeOtelRail()),
    )
    await binding.close()  # 不抛


# ── 批二：工具调用审计（X3）──
class _ToolCtx:
    """工具调用回调上下文（引擎 ability_manager 的 ToolCallInputs 形态）。"""

    def __init__(self, sid: str, *, tool_name: str = "transfer",
                 tool_args: Any = None, call_id: str = "call-1",
                 exception: Exception | None = None) -> None:
        self.session = _Session(sid) if sid else None
        self.inputs = type("ToolCallInputs", (), {
            "tool_call": type("ToolCall", (), {"id": call_id})(),
            "tool_name": tool_name,
            "tool_args": tool_args if tool_args is not None else {"amount": 100},
        })()
        self.exception = exception


class _ToolObserver:
    def __init__(self) -> None:
        self.records: list[dict] = []

    def __call__(self, **kwargs) -> None:
        self.records.append(kwargs)


async def test_tool_call_recorded_once_with_elapsed() -> None:
    observer = _ToolObserver()
    rail = SessionFilteredRail("conv-1", _FakeOtelRail(), tool_observer=observer)
    ctx = _ToolCtx("conv-1", tool_name="transfer")
    await rail.before_tool_call(ctx)
    await rail.after_tool_call(ctx)
    assert len(observer.records) == 1
    record = observer.records[0]
    assert record["conversation_id"] == "conv-1"
    assert record["tool_name"] == "transfer"
    assert record["success"] is True
    assert record["elapsed_ms"] >= 0
    assert "amount" in record["args_summary"]


async def test_tool_exception_recorded_as_failure() -> None:
    observer = _ToolObserver()
    rail = SessionFilteredRail("conv-1", _FakeOtelRail(), tool_observer=observer)
    ctx = _ToolCtx("conv-1", exception=ValueError("余额不足"))
    await rail.before_tool_call(ctx)
    await rail.on_tool_exception(ctx)
    assert len(observer.records) == 1
    assert observer.records[0]["success"] is False
    assert "ValueError" in observer.records[0]["error"]


async def test_tool_double_fire_deduped() -> None:
    """引擎某版本 after 与 exception 都点同一调用时，只记一条（start 键弹出即去重）。"""
    observer = _ToolObserver()
    rail = SessionFilteredRail("conv-1", _FakeOtelRail(), tool_observer=observer)
    ctx = _ToolCtx("conv-1", exception=ValueError("x"))
    await rail.before_tool_call(ctx)
    await rail.on_tool_exception(ctx)
    await rail.after_tool_call(ctx)
    assert len(observer.records) == 1


async def test_tool_after_without_before_not_recorded() -> None:
    """rail 中途绑定（before 未记 start）时不记——不编造起点。"""
    observer = _ToolObserver()
    rail = SessionFilteredRail("conv-1", _FakeOtelRail(), tool_observer=observer)
    await rail.after_tool_call(_ToolCtx("conv-1"))
    assert observer.records == []


async def test_tool_hooks_noop_without_observer() -> None:
    """未启用批二（无 observer）时工具钩子零行为、不抛。"""
    rail = SessionFilteredRail("conv-1", _FakeOtelRail())
    ctx = _ToolCtx("conv-1")
    await rail.before_tool_call(ctx)
    await rail.after_tool_call(ctx)
    await rail.on_tool_exception(ctx)


async def test_tool_parallel_calls_isolated() -> None:
    """并行工具调用按 call_id 键控，互不串（共享 extra 不当时计表）。"""
    observer = _ToolObserver()
    rail = SessionFilteredRail("conv-1", _FakeOtelRail(), tool_observer=observer)
    ctx_a = _ToolCtx("conv-1", tool_name="a", call_id="call-a")
    ctx_b = _ToolCtx("conv-1", tool_name="b", call_id="call-b")
    await rail.before_tool_call(ctx_a)
    await rail.before_tool_call(ctx_b)
    await rail.after_tool_call(ctx_b)
    await rail.after_tool_call(ctx_a)
    assert [r["tool_name"] for r in observer.records] == ["b", "a"]


async def test_tool_session_mismatch_not_recorded() -> None:
    observer = _ToolObserver()
    rail = SessionFilteredRail("conv-1", _FakeOtelRail(), tool_observer=observer)
    ctx = _ToolCtx("other-conv")
    await rail.before_tool_call(ctx)
    await rail.after_tool_call(ctx)
    assert observer.records == []
