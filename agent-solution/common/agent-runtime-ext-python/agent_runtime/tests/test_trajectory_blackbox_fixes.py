# coding: utf-8

"""DFX-001 黑盒 E2E（2026-09-02）驱动的实现层修复回归锁。

四项黑盒抓出的真实缺陷 + 审视补强的两处守卫，逐条落单测——
起因正是「替身形状掩住真实形态」，本文件把真实形态钉进判据：

1. rail 绑定：真实 ReActAgent 的回调管理器属性名是 `agent_callback_manager`；
2. usage 提取：引擎 `AssistantMessage` 的用量在 `usage_metadata`，且部分客户端
   流式只带单侧 tokens、缺失侧被补 0——零值按缺省跳过（不虚报）；
3. A2A 直连入口：首轮必须把归一后的 trace_id 落会话快照（③级写侧），
   搬运路径的 trace_id 同样以载体归一结果为准；
4. 轮次跨 task 摆渡与 A2A 执行器预置：新任务=1、续接=已开+1、重投=在途轮次；
5. 开轮不覆写既有 run 节点（审计证据优先，首写赢）。
"""
from __future__ import annotations

import asyncio
from types import SimpleNamespace
from typing import Any

import pytest

from agent_runtime.adapters.trajectory_context import (
    TraceCarrier,
    get_current_round,
    reset_carrier,
    set_carrier,
    set_current_round,
)


# ══ 1. rail 绑定：真实框架属性名 ══
class _Manager:
    def __init__(self) -> None:
        self.registered: list = []
        self.unregistered: list = []

    async def register_rail(self, rail, target) -> None:
        self.registered.append(rail)

    async def unregister_rail(self, rail, target) -> None:
        self.unregistered.append(rail)


async def test_bind_via_real_framework_attr_name() -> None:
    """真实 ReActAgent 只暴露 `agent_callback_manager`——探测序首位必须命中。"""
    from agent_runtime.adapters.outbound.trajectory.rail_binding import (
        bind_trajectory_rail,
    )
    from agent_runtime.adapters.outbound.trajectory.session_filter_rail import (
        SessionFilteredRail,
    )

    manager = _Manager()
    target = SimpleNamespace(agent_callback_manager=manager)  # 真实框架形态
    binding = await bind_trajectory_rail(
        target,
        conversation_id="conv-1",
        rail_factory=lambda cid: SessionFilteredRail(cid, SimpleNamespace()),
    )
    assert len(manager.registered) == 1
    await binding.close()
    assert manager.unregistered == manager.registered


# ══ 2. usage / finish_reason 提取 ══
def _rail_with_span():
    from agent_runtime.adapters.outbound.trajectory.session_filter_rail import (
        SessionFilteredRail,
    )

    otel = SimpleNamespace(_llm_spans=[SimpleNamespace(invoke_id="inv-1")])
    otel_span = SimpleNamespace(attrs={}, set_attribute=lambda k, v: otel_span.attrs.__setitem__(k, v))
    state = SimpleNamespace(span=otel_span)
    rail = SessionFilteredRail("conv-1", otel, span_accessor=lambda _id: state)
    return rail, otel_span


def _ctx(response: Any):
    session = SimpleNamespace(get_session_id=lambda: "conv-1")
    return SimpleNamespace(session=session, inputs=SimpleNamespace(response=response))


async def test_backfill_reads_usage_metadata_shape() -> None:
    """引擎 AssistantMessage 形态：usage_metadata.input/output_tokens + finish_reason。"""
    rail, otel_span = _rail_with_span()
    response = SimpleNamespace(
        usage_metadata=SimpleNamespace(input_tokens=30, output_tokens=18),
        finish_reason="stop",
    )
    await rail.after_model_call(_ctx(response))
    assert otel_span.attrs["gen_ai.usage.input_tokens"] == 30
    assert otel_span.attrs["gen_ai.usage.output_tokens"] == 18
    assert otel_span.attrs["openjiuwen.llm.finish_reason"] == "stop"


async def test_backfill_skips_zero_token_side() -> None:
    """流式部分零（Anthropic message_delta 形态）：0 侧不写，非 0 侧照写。"""
    rail, otel_span = _rail_with_span()
    response = SimpleNamespace(
        usage_metadata=SimpleNamespace(input_tokens=0, output_tokens=123),
        finish_reason="stop",
    )
    await rail.after_model_call(_ctx(response))
    assert "gen_ai.usage.input_tokens" not in otel_span.attrs
    assert otel_span.attrs["gen_ai.usage.output_tokens"] == 123


async def test_backfill_all_zero_usage_writes_nothing() -> None:
    rail, otel_span = _rail_with_span()
    response = SimpleNamespace(
        usage_metadata=SimpleNamespace(input_tokens=0, output_tokens=0),
        finish_reason="null",  # 引擎缺省字面串——按无值处理
    )
    await rail.after_model_call(_ctx(response))
    assert otel_span.attrs == {}


def test_finish_reason_null_literal_is_absent() -> None:
    from agent_runtime.adapters.outbound.trajectory.session_filter_rail import (
        _extract_finish_reason,
    )

    assert _extract_finish_reason(SimpleNamespace(finish_reason="null")) == ""
    assert _extract_finish_reason(SimpleNamespace(finish_reason="tool_calls")) == "tool_calls"


# ══ 3. A2A 快照写侧与 4. 轮次预置（executor 路径）══
pytest.importorskip("a2a")

from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor  # noqa: E402
from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.tests.doubles import RecordingEventQueue, ScriptedRunner


class _MemorySessionStore:
    def __init__(self) -> None:
        self.data: dict = {}

    async def put_request_if_absent(self, conversation_id, snapshot, *, ttl_s=None):
        if conversation_id in self.data:
            return False
        self.data[conversation_id] = snapshot
        return True

    async def get_request(self, conversation_id):
        return self.data.get(conversation_id)


def _context(*, message=None, task=None):
    ctx = SimpleNamespace(
        context_id="conv-1", task_id="task-1", tenant="", metadata={},
        message=message, current_task=task,
    )

    def _get_user_input(delimiter="\n"):
        return "查余额"

    ctx.get_user_input = _get_user_input
    return ctx


def _executor(session_store=None, round_lookup=None):
    handler = ReActAgentHandler("agent-x", ScriptedRunner([
        SimpleNamespace(type="answer", index=0, payload={"output": "好", "result_type": "answer"}),
    ]))
    return A2AAgentExecutor(
        ServeOrchestrator(handler),
        session_store=session_store, agent_id="agent-x", round_lookup=round_lookup,
    )


def _drive(executor, ctx, *, trace_id: str = "a" * 32):
    """模拟中间件：请求级载体写入后驱动执行；返回载体（摆渡格断言通道）。"""
    carrier = TraceCarrier(trace_id=trace_id, conversation_id="conv-1")

    async def _run():
        token = set_carrier(carrier)
        try:
            await executor.execute(ctx, RecordingEventQueue())
        finally:
            reset_carrier(token)

    asyncio.run(_run())
    return carrier


def test_direct_entry_writes_trace_id_snapshot() -> None:
    """直连入口（报文无 session_context）：首轮落归一 trace_id 快照（③级写侧）。"""
    store = _MemorySessionStore()
    _drive(_executor(session_store=store), _context())
    snapshot = store.data.get("conv-1")
    assert snapshot is not None, "直连入口首轮未写会话快照——续轮 ③ 级恒 miss"
    assert snapshot["trace_id"] == "a" * 32
    assert snapshot["agent_id"] == "agent-x"
    # headers/params/body 三项留空（本轮无可搬运上下文）
    assert snapshot["headers"] == {} and snapshot["params"] == {} and snapshot["body"] == {}


def test_carried_snapshot_trace_id_overridden_by_normalized() -> None:
    """搬运路径：上游 session_context 的 trace_id 被载体归一结果覆写（X6 同裁定）。"""
    store = _MemorySessionStore()
    message = SimpleNamespace(parts=[SimpleNamespace(
        data={"session_context": {"trace_id": "upstream-raw", "headers": {"h": "1"}}}
    )])
    _drive(_executor(session_store=store), _context(message=message))
    snapshot = store.data["conv-1"]
    assert snapshot["trace_id"] == "a" * 32
    assert snapshot["headers"] == {"h": "1"}  # 搬运的其余字段保留


def test_snapshot_setnx_first_write_wins() -> None:
    """SETNX 语义：续轮（载体已是复用的同一 trace）不覆写首轮快照。"""
    store = _MemorySessionStore()
    executor = _executor(session_store=store)
    _drive(executor, _context())
    first = dict(store.data["conv-1"])
    _drive(executor, _context())
    assert store.data["conv-1"] == first


def test_round_seed_new_task_is_one() -> None:
    carrier = _drive(_executor(round_lookup=lambda tid: _never(tid)), _context())
    assert carrier.round_seq == 1


async def _never(tid):  # pragma: no cover - 新任务路径不该触达读面
    raise AssertionError("新任务预置不应读轮次记录")


def test_round_seed_redelivery_uses_inflight_round() -> None:
    """重投（在途 WORKING 任务）：预置在途轮次，不开新轮。"""
    inflight = SimpleNamespace(status=SimpleNamespace(state="TASK_STATE_WORKING"),
                               metadata={})
    carrier = _drive(
        _executor(round_lookup=lambda tid: _const(3)),
        _context(task=inflight),
    )
    assert carrier.round_seq == 3


async def _const(value):
    return value


def test_round_seed_continuation_is_prev_plus_one() -> None:
    """续接（INPUT_REQUIRED）：预置已开轮次+1，与开轮点同源。"""
    waiting = SimpleNamespace(status=SimpleNamespace(state="TASK_STATE_INPUT_REQUIRED"),
                              metadata={})
    carrier = _drive(
        _executor(round_lookup=lambda tid: _const(2)),
        _context(task=waiting),
    )
    assert carrier.round_seq == 3


# ══ 4. 轮次跨 task 摆渡（trajectory_context）══
def test_round_bridges_via_carrier_object() -> None:
    """模拟 A2A 消费/执行 task 分裂：执行侧新 context 里经载体摆渡格读到轮次。"""
    import contextvars

    carrier = TraceCarrier(trace_id="b" * 32, conversation_id="conv-1")

    def consumer_side():
        token = set_carrier(carrier)
        try:
            set_current_round(2)  # 开轮点（消费协程）
        finally:
            reset_carrier(token)

    def producer_side() -> int:
        # create_task 派生：ContextVar 是创建时的副本——轮次尚未写入，副本为 0；
        # 载体对象与消费侧同一实例，摆渡格可见。
        token = set_carrier(carrier)
        try:
            return get_current_round()
        finally:
            reset_carrier(token)

    consumer_side()
    assert producer_side() == 2
    # 全新空 context（无载体、ContextVar 初始值）读不到
    assert contextvars.Context().run(get_current_round) == 0


class _Delegate:
    async def save(self, task, context=None):
        pass

    async def get(self, task_id, context=None):
        return None

    async def delete(self, task_id, context=None):
        pass


# ══ 5. 开轮不覆写既有节点 ══
async def test_open_round_never_overwrites_existing_node() -> None:
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,
    )
    from agent_runtime.adapters.outbound.trajectory.runtree import (
        RunTreeTaskStoreDecorator,
    )
    from agent_runtime.adapters.outbound.trajectory.store import RedisTrajectoryStore
    from agent_runtime.adapters.outbound.trajectory.writer import AsyncTrajectoryWriter

    store = RedisTrajectoryStore(StandaloneRuntimeRedisClient(
        fakeredis.aioredis.FakeRedis(decode_responses=False)
    ))
    writer = AsyncTrajectoryWriter(store, flush_interval_ms=50)
    writer.start()

    dec = RunTreeTaskStoreDecorator(_Delegate(), store=store, writer=writer)

    def _task(state):
        return SimpleNamespace(id="task-1", context_id="conv-1",
                               status=SimpleNamespace(state=state), metadata={})

    await dec.save(_task("TASK_STATE_SUBMITTED"))
    await dec.save(_task("TASK_STATE_COMPLETED"))
    await asyncio.sleep(0.4)
    closed = await store.get_run_node("task-1#1")
    assert closed["finalState"] == "completed" and closed["endedAt"]

    # 进程重启后同一 Task 再以已提交态保存（新装饰器，内存面为空）：开轮点重开第 1 轮——历史节点不得被抹
    restarted = RunTreeTaskStoreDecorator(_Delegate(), store=store, writer=writer)
    await restarted.save(_task("TASK_STATE_SUBMITTED"))
    await asyncio.sleep(0.4)
    node = await store.get_run_node("task-1#1")
    assert node["finalState"] == "completed" and node["endedAt"] == closed["endedAt"]
    await writer.stop()


async def test_current_round_public_read_matches_open_rounds() -> None:
    """公开读面 current_round：与开轮点同一数据源（内存面 → Redis 记录）。"""
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,
    )
    from agent_runtime.adapters.outbound.trajectory.runtree import (
        RunTreeTaskStoreDecorator,
    )
    from agent_runtime.adapters.outbound.trajectory.store import RedisTrajectoryStore
    from agent_runtime.adapters.outbound.trajectory.writer import AsyncTrajectoryWriter

    store = RedisTrajectoryStore(StandaloneRuntimeRedisClient(
        fakeredis.aioredis.FakeRedis(decode_responses=False)
    ))
    writer = AsyncTrajectoryWriter(store, flush_interval_ms=50)
    writer.start()

    dec = RunTreeTaskStoreDecorator(_Delegate(), store=store, writer=writer)
    assert await dec.current_round("") == 0
    assert await dec.current_round("task-9") == 0
    task = SimpleNamespace(id="task-9", context_id="conv-1",
                           status=SimpleNamespace(state="TASK_STATE_SUBMITTED"), metadata={})
    await dec.save(task)
    assert await dec.current_round("task-9") == 1
    await writer.stop()
