# coding: utf-8
# pylint: disable=protected-access  # 测试要读推送回调构造器内部方法

"""A2A 完成态导出判据（Feat-Func-001b §4.3）：保留键写完成态事件、推送回调表面、执行器守卫。

## 权威依据

- 设计 §4.3（A2A 完成态导出）与 §12 用例 22（执行器层变体）、33（推送回调体）、48（保留键名）。
- 保留键放在完成态**状态事件**的 `metadata` 上，协议库合并进最终 `Task.metadata`；空元数据时
  事件与改前逐字节相同（不写 `metadata` 字段）。
- 推送回调表面 `_task_surface_of` 完成态且事件带保留键时写进回调表面；大载荷分支收缩为标识+状态、
  不带元数据；非完成态不带。

## 装配

`completed_status_event` 与 `_task_surface_of` 是纯函数，直接驱动；`_build_body` 经最小
`TrustedWebhookSender` 调用（只读 `settings.max_inline_bytes`）。执行器层变体用**假编排器**——
它先调响应元数据回调、再交错误帧/中断帧，专测执行器「出了终态就不补完成态、回调值不外带」的
守卫，不依赖真实处理器与远端链路。需 a2a-sdk，裸环境自动跳。
"""
from __future__ import annotations

import asyncio
from collections import UserDict

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    TASK_STATE_WORKING,
    Message,
    Part,
    Role,
    TaskStatus,
    TaskStatusUpdateEvent,
)
from google.protobuf.json_format import MessageToDict  # noqa: E402
from google.protobuf.struct_pb2 import Struct  # noqa: E402

from agent_runtime.adapters.a2a_wire import (  # noqa: E402
    RESPONSE_METADATA_META_KEY,
)
from agent_runtime.adapters.inbound.a2a.chunk_mapper import completed_status_event  # noqa: E402
from agent_runtime.adapters.inbound.a2a.webhook import (  # noqa: E402
    TrustedWebhookSender,
    WebhookSettings,
    _task_surface_of,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.tests.doubles import FakeRequestContext, RecordingEventQueue  # noqa: E402
from agent_runtime.tests.frozen_resp_meta_facts import WEBHOOK_BODIES  # noqa: E402

#: 改前冻结抓取的易变键集（与探针 `_VOLATILE` 逐字一致；比对时掩码为 `<v>`）。
_VOLATILE = {
    "id", "contextId", "taskId", "messageId", "timestamp",
    "artifactId", "createdTime", "latency", "execution_time",
}

#: 探针段 3 用的元数据（逐字照搬，保证与冻结抓取同输入）。
_PROBE_METADATA = {"trace": {"hops": 2, "tags": ["a", "b"]}, "score": 0.5, "flag": True}

# ── 48：保留键名与上游一致 ─────────────────────────────────────────────────


def test_48_reserved_key_name_matches_upstream():
    # 取自上游常量 `A2aPartContent.RESPONSE_METADATA`，设计时核对
    assert RESPONSE_METADATA_META_KEY == "_agentcore_response_metadata"


# ── 完成态事件：带/不带保留键 ─────────────────────────────────────────────


def test_completed_event_carries_reserved_key_when_metadata_present():
    event = completed_status_event(
        task_id="t", context_id="c", answer="答", response_metadata={"a": 1, "b": [2, 3]}
    )
    assert len(event.metadata) > 0
    metadata = MessageToDict(event.metadata)
    assert metadata == {RESPONSE_METADATA_META_KEY: {"a": 1, "b": [2, 3]}}


def test_completed_event_has_no_metadata_field_when_empty():
    # 空元数据：不写 metadata 字段，与改前逐字节相同
    event = completed_status_event(task_id="t", context_id="c", answer="答")
    assert len(event.metadata) == 0
    assert RESPONSE_METADATA_META_KEY not in MessageToDict(event, preserving_proto_field_name=False)


# ── 33：推送回调表面 ──────────────────────────────────────────────────────


def _completed_event_with_metadata() -> TaskStatusUpdateEvent:
    struct = _struct_from_dict({RESPONSE_METADATA_META_KEY: {"a": 1}})
    return TaskStatusUpdateEvent(
        task_id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_COMPLETED, timestamp=_now()),
        metadata=struct,
    )


def test_33_task_surface_carries_reserved_key_on_completion():
    surface = _task_surface_of(_completed_event_with_metadata(), task_id="t1")
    # `_task_surface_of` 返回 Task 表面（含 id/status/metadata），保留键在其 metadata 上
    assert surface.get("metadata", {}).get(RESPONSE_METADATA_META_KEY) == {"a": 1}


def test_33_task_surface_omits_key_when_event_has_no_metadata():
    event = TaskStatusUpdateEvent(
        task_id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_COMPLETED, timestamp=_now()),
    )
    surface = _task_surface_of(event, task_id="t1")
    assert RESPONSE_METADATA_META_KEY not in surface.get("metadata", {})


def test_33_task_surface_omits_key_on_non_completion():
    # 非完成态（WORKING）即使事件带 metadata 也不带保留键
    struct = _struct_from_dict({RESPONSE_METADATA_META_KEY: {"a": 1}})
    event = TaskStatusUpdateEvent(
        task_id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_WORKING),
        metadata=struct,
    )
    surface = _task_surface_of(event, task_id="t1")
    assert RESPONSE_METADATA_META_KEY not in surface.get("metadata", {})


def test_33_large_payload_body_drops_metadata():
    # 大载荷分支：收缩为标识+状态，不带元数据
    big = {"x": "y" * 10000}
    struct = _struct_from_dict({RESPONSE_METADATA_META_KEY: big})
    event = TaskStatusUpdateEvent(
        task_id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_COMPLETED, timestamp=_now()),
        metadata=struct,
    )
    sender = TrustedWebhookSender(None, None, settings=WebhookSettings(max_inline_bytes=10))
    body = sender._build_body("t1", TASK_STATE_COMPLETED, event)
    task = body["result"]["task"]
    assert set(task.keys()) <= {"id", "status"}, f"大载荷应只留标识与状态：{task.keys()}"
    assert RESPONSE_METADATA_META_KEY not in task


# ── 33（MUST FIX）：报文包络与改前冻结抓取掩码全等 ────────────────────


def _mask(value):
    """与探针 `_mask` 同形：易变键掩为 `<v>`，其余递归。"""
    if isinstance(value, dict):
        return {k: ("<v>" if k in _VOLATILE else _mask(v)) for k, v in value.items()}
    if isinstance(value, list):
        return [_mask(v) for v in value]
    return value


def _probe_sender() -> TrustedWebhookSender:
    return TrustedWebhookSender(None, None, settings=WebhookSettings(enabled=True))


def test_33_frozen_completed_without_metadata_matches():
    # 无保留键的完成态事件（探针同输入的「不带 metadata」形态）→ 包络与冻结黄金全等。
    # 改前该场景的事件带 metadata 但被丢，改后「不带 metadata」的事件产同一包络。
    event = completed_status_event(task_id="task-1", context_id="ctx-1", answer="完成答复")
    body = _probe_sender()._build_body("task-1", TASK_STATE_COMPLETED, event)
    assert _mask(body) == WEBHOOK_BODIES["completed_with_metadata"], _diff(
        _mask(body), WEBHOOK_BODIES["completed_with_metadata"]
    )


def test_33_frozen_working_with_metadata_matches():
    # WORKING（非完成）事件带 metadata → 改后仍不搬运，包络与冻结黄金全等。
    event = TaskStatusUpdateEvent(
        task_id="task-1", context_id="ctx-1",
        status=TaskStatus(
            state=TASK_STATE_WORKING,
            message=Message(role=Role.ROLE_AGENT, parts=[Part(text="进行中")]),
        ),
    )
    event.metadata.update({RESPONSE_METADATA_META_KEY: _PROBE_METADATA})
    body = _probe_sender()._build_body("task-1", TASK_STATE_WORKING, event)
    assert _mask(body) == WEBHOOK_BODIES["working_with_metadata"], _diff(
        _mask(body), WEBHOOK_BODIES["working_with_metadata"]
    )


def test_33_frozen_large_payload_matches():
    # 大载荷（正文 + 保留键 blob 双双超内联上限）→ 收缩后与冻结黄金全等（仅标识+状态）。
    event = completed_status_event(task_id="task-1", context_id="ctx-1", answer="x" * 70000)
    event.metadata.update({RESPONSE_METADATA_META_KEY: {"blob": "y" * 70000}, "other": 1})
    body = _probe_sender()._build_body("task-1", TASK_STATE_COMPLETED, event)
    assert _mask(body) == WEBHOOK_BODIES["completed_large_payload"], _diff(
        _mask(body), WEBHOOK_BODIES["completed_large_payload"]
    )


def _diff(got, expected) -> str:
    import json

    g = json.dumps(got, ensure_ascii=False, sort_keys=True)
    e = json.dumps(expected, ensure_ascii=False, sort_keys=True)
    return f"\nGOT: {g}\nEXP: {e}"


# ── 22（执行器层变体）：出了终态就不补完成态、回调值不外带 ────────────────


class _MetaThenTerminalOrchestrator:
    """假编排器：先调响应元数据回调，再交一个终态帧（错误/中断）。"""

    def __init__(self, terminal: str) -> None:
        self._terminal = terminal
        self.calls: list[str] = []

    async def stream_query(self, ctx, *, on_cooperative_cancel=None, on_response_metadata=None):
        self.calls.append("stream_query")
        if on_response_metadata is not None:
            on_response_metadata({"k": "v"})
        if self._terminal == "error":
            yield QueryChunk.of_error("boom", code="E")
        elif self._terminal == "interrupt":
            yield QueryChunk.of_interrupt(content="需要输入", interaction_id="i-1")
        else:
            raise ValueError(self._terminal)

    async def resume_query(self, ctx, resume, *, on_cooperative_cancel=None, on_response_metadata=None):
        async for chunk in self.stream_query(ctx):
            yield chunk

    async def resume_ready_batch(self, ctx, ready, *, on_cooperative_cancel=None, on_response_metadata=None):
        async for chunk in self.stream_query(ctx):
            yield chunk

    async def cancel_active(self, conversation_id: str) -> int:
        return 0

    async def claim_ready_batch(self, ctx):
        return None

    agent_id = "__fake__"


def _completed_events(queue: RecordingEventQueue) -> list:
    out = []
    for event in queue.events:
        if isinstance(event, TaskStatusUpdateEvent):
            d = MessageToDict(event)
            if d.get("status", {}).get("state") == "TASK_STATE_COMPLETED":
                out.append(d)
    return out


def test_22_executor_does_not_export_metadata_after_error():
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    orch = _MetaThenTerminalOrchestrator("error")
    executor = A2AAgentExecutor(orch)
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    # 出了错误终态：不补完成态，回调值不外带
    assert _completed_events(queue) == [], f"错误后不应补完成态：{queue.events}"


def test_22_executor_does_not_export_metadata_after_interrupt():
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    orch = _MetaThenTerminalOrchestrator("interrupt")
    executor = A2AAgentExecutor(orch)
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    assert _completed_events(queue) == [], f"中断后不应补完成态：{queue.events}"


class _MetaThenSuccessOrchestrator:
    """假编排器：先调响应元数据回调，再正常交终答（无终态帧）→ 执行器应补带保留键的完成态。"""

    async def stream_query(self, ctx, *, on_cooperative_cancel=None, on_response_metadata=None):
        if on_response_metadata is not None:
            on_response_metadata({"k": "v", "n": 1})
        yield QueryChunk.of_final_answer("答")

    async def resume_query(self, ctx, resume, *, on_cooperative_cancel=None, on_response_metadata=None):
        async for chunk in self.stream_query(ctx):
            yield chunk

    async def resume_ready_batch(self, ctx, ready, *, on_cooperative_cancel=None, on_response_metadata=None):
        async for chunk in self.stream_query(ctx):
            yield chunk

    async def cancel_active(self, conversation_id: str) -> int:
        return 0

    async def claim_ready_batch(self, ctx):
        return None

    agent_id = "__fake__"


def test_22_executor_exports_metadata_on_normal_completion():
    # 成功路径：回调写入的元数据随补的完成态上线（锁住 executor 传参的接线）
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    orch = _MetaThenSuccessOrchestrator()
    executor = A2AAgentExecutor(orch)
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    completed = _completed_events(queue)
    assert len(completed) == 1, f"应恰好一个完成态：{queue.events}"
    metadata = completed[0].get("metadata", {})
    assert metadata.get(RESPONSE_METADATA_META_KEY) == {"k": "v", "n": 1}, metadata


class _NonDictMappingMetaOrchestrator(_MetaThenSuccessOrchestrator):
    """假编排器：交出含非 dict 合法映射（`UserDict`）的响应元数据。"""

    async def stream_query(self, ctx, *, on_cooperative_cancel=None, on_response_metadata=None):
        if on_response_metadata is not None:
            on_response_metadata({"nested": UserDict({"value": 1})})
        yield QueryChunk.of_final_answer("答")


def _drive_real_a2a_executor_with_tail(tail_metadata: dict) -> list[dict]:
    """真 A2A 执行器 + 真编排器跑一次，返回**全部**入队事件的可序列化形态（带分母）。

    假处理器只做一件事：交一帧正文，再交一个响应元数据尾帧（值由调用方给）。
    事件一个都不略过——每个入队事件必须是 protobuf 消息，否则当场报错，
    避免出现「扫了 0 个对象却报没有问题」（MEAS-1）。
    """
    from google.protobuf.message import Message as _PBMessage

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
    from agent_runtime.application.serve import ServeOrchestrator

    class _Handler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata(dict(tail_metadata))

    queue = RecordingEventQueue()
    executor = A2AAgentExecutor(ServeOrchestrator(_Handler()))  # type: ignore[arg-type]
    try:
        asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))  # type: ignore[arg-type]
    except Exception:
        pass  # 承载检查拒绝时执行器落失败终态（HTTP 200、Task FAILED）；队列里的事件仍是判据
    out: list[dict] = []
    for ev in queue.events:
        assert isinstance(ev, _PBMessage), f"入队事件应是 protobuf 消息：{type(ev).__name__}"
        out.append(MessageToDict(ev))
    assert out, "真执行器至少要入队一个事件（空分母等于没判）"
    return out


def _paths_carrying_key(obj, key: str, path: str = "$") -> list[str]:
    """递归找出 `key` 出现的位置（返回路径清单，便于失败时看清是哪一层）。"""
    hits: list[str] = []
    if isinstance(obj, dict):
        for k, v in obj.items():
            if k == key:
                hits.append(f"{path}.{k}")
            hits += _paths_carrying_key(v, key, f"{path}.{k}")
    elif isinstance(obj, list):
        for i, v in enumerate(obj):
            hits += _paths_carrying_key(v, key, f"{path}[{i}]")
    return hits


def _states_of(events: list[dict]) -> list[str]:
    states = []
    for d in events:
        st = (d.get("status") or {}).get("state") or d.get("state")
        if st:
            states.append(str(st))
    return states


def test_a2a_real_boundary_large_int_beyond_lossless_double_fails_task_without_key():
    """A2A 真实边界：尾帧 `{"id": 2**53+1}` → 任务失败，且任何事件都不带保留键。

    走真 `A2AAgentExecutor` + 真 `ServeOrchestrator`（全量检视指出这一段此前只在
    `completed_status_event` 一处判过，没经过执行器）。`2**53+1` 超出双精度无损范围，
    执行器发完成事件前的承载检查拒绝 → 执行器落**失败**终态；失败路径一条都不该带出保留键
    （`_agentcore_response_metadata`），执行器入队的事件就是对外发送的事件与任务对象。

    记一句依据：大整数这一类的取值规则已由主控裁定为**维持拒绝**——依据见 harness 台账
    `internal/ledger/ISSUE-LEDGER.md` 末节「FEAT-001b：响应元数据里的大整数，Java 保值、
    Python 拒绝（2026-10-19，主控，DP-4 走完不再问用户）」：协议库 `Struct.Value.number_value`
    是双精度，照 Java 保值在不换协议库的前提下做不到；拒绝能让宿主当场看到失败、改用字符串
    承载。本用例钉的就是这条裁定下的对外行为（台账同一节的「处置」项就是这条用例）。
    """
    events = _drive_real_a2a_executor_with_tail({"id": 2**53 + 1})
    # 执行器在发完成事件前拒绝 → 失败终态；队列里的事件不含完成态
    # 关键判据 1：终态是失败态
    terminal_states = [d.get("status", {}).get("state", "") for d in events if d.get("status")]
    assert any("FAILED" in s for s in terminal_states), (
        f"承载拒绝应落失败终态，实得终态：{terminal_states}"
    )
    assert not any("COMPLETED" in s for s in terminal_states), (
        f"承载拒绝后不得出现完成态：{terminal_states}"
    )
    # 关键判据 2：没有任何事件带保留键
    carrying = [p for i, d in enumerate(events) for p in _paths_carrying_key(d, RESPONSE_METADATA_META_KEY)]
    assert not carrying, (
        f"承载拒绝后不得外带保留键（扫了 {len(events)} 个事件）：{carrying}"
    )


def test_a2a_real_boundary_large_int_lossless_double_completes_with_key():
    """A2A 真实边界（对照）：尾帧 `{"id": 2**54}` → 完成，且保留键值等于 2**54。

    与上一条只差一个值：`2**54` 能无损转双精度，校验通过 → 正常完成并带出保留键。
    保留键的值经协议 `Struct` 的 `number_value`（双精度）承载，故断言按双精度的等值判：
    整数值且等于 2**54。
    """
    events = _drive_real_a2a_executor_with_tail({"id": 2**54})
    completed = [
        d for d in events
        if (d.get("status") or {}).get("state") == "TASK_STATE_COMPLETED"
    ]
    assert completed, f"应落完成终态，实得 {_states_of(events)}；事件数={len(events)}"
    # `_paths_carrying_key` 给的是路径，取值按路径逐级下钻
    carrying: list = []
    for d in completed:
        for path in _paths_carrying_key(d, RESPONSE_METADATA_META_KEY):
            node = d
            for part in path.split(".")[1:]:
                node = node[part]
            carrying.append(node)
    assert carrying, (
        f"完成态应带保留键（扫了 {len(events)} 个事件、完成事件 {len(completed)} 个）"
    )
    for meta in carrying:
        assert isinstance(meta, dict) and set(meta) == {"id"}, f"保留键形态不对：{meta}"
        got = meta["id"]
        assert float(got) == float(2**54) and float(got).is_integer(), (
            f"保留键值应等于 2**54（无损双精度），实得 {got!r}"
        )


def _tail_frame_holding_host_mapping(mapping):
    """尾帧载荷里直接放宿主映射（不经 `of_response_metadata` 的顶层复制），同 serve 侧那条。"""
    from agent_runtime.domain.result import ResponseMetadataPayload

    return QueryChunk(
        type=QueryChunk.TYPE_CHUNK,
        data={
            "event_type": QueryChunk.EVENT_RESPONSE_METADATA,
            "content": "",
            "response_metadata": ResponseMetadataPayload(mapping),
        },
    )


def _top_level_host_error_orchestrator():
    """真编排器 + 处理器交出「顶层映射一取就抛」的尾帧（镜像评审 3351d38e9 严重项一）。"""
    from agent_runtime.application.serve import ServeOrchestrator

    class _TopLevelRaisingOnIter(UserDict):
        MARKER = "TOPLEVEL-A2A-MARKER-token-4b7e"

        def __iter__(self):  # type: ignore[override]
            raise ValueError(self.MARKER)

    _TopLevelRaisingOnIter.MARKER = "TOPLEVEL-A2A-MARKER-token-4b7e"

    class _Handler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            # 载荷里直接放宿主映射——见 test_resp_meta_serve.py 的 _tail_frame_holding_host_mapping
            yield _tail_frame_holding_host_mapping(_TopLevelRaisingOnIter({"k": "v"}))

    return ServeOrchestrator(_Handler()), _TopLevelRaisingOnIter.MARKER  # type: ignore[arg-type]


def test_a2a_top_level_metadata_read_fails_task_without_host_text(caplog):
    """A2A 执行器：顶层取值的宿主异常 → 失败终态，事件不含原文（同类第四处）。"""
    import logging

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    orch, marker = _top_level_host_error_orchestrator()
    executor = A2AAgentExecutor(orch)
    queue = RecordingEventQueue()
    with caplog.at_level(logging.ERROR, logger="agent_runtime.application.serve"):
        asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))

    states, texts = [], []
    for event in queue.events:
        if isinstance(event, TaskStatusUpdateEvent):
            d = MessageToDict(event)
            st = (d.get("status") or {}).get("state")
            states.append(str(st))
            if st == "TASK_STATE_FAILED":
                parts = (d.get("status") or {}).get("message", {}).get("parts", [])
                texts += [str(p.get("text", "")) for p in parts]
    assert "TASK_STATE_FAILED" in states, f"应落失败终态，实得 {states}（事件 {len(queue.events)} 个）"
    assert texts and all(marker not in t for t in texts), f"失败事件不得外带宿主原文：{texts}"
    assert any(marker in str(r.exc_info) or marker in r.getMessage()
               for r in caplog.records), "服务端日志应留原文"


def test_a2a_executor_failed_event_does_not_leak_host_metadata_error_text(caplog):
    """入口三 A2A 执行器的 FAILED 事件不外带宿主遍历异常原文（详设案例 57）。

    宿主在尾帧元数据里放一个自定义映射，校验遍历它时抛含标记串的异常。三个入口
    （编排层 `stream_query` 的错误帧、`query` 抛的 `ExecutionFailed`、A2A 执行器的 FAILED
    事件）都不得把宿主原文带到对外文案里——那里可能是内部地址或凭据。原文只进服务端日志。
    """
    import logging

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
    from agent_runtime.application.serve import ServeOrchestrator

    marker = "A2A-HOST-MARKER-secret-xyz789"

    class _HostMapping(UserDict):
        def items(self):  # type: ignore[override]
            raise ValueError(marker)

    class _Handler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata({"nested": _HostMapping()})

    orch = ServeOrchestrator(_Handler())  # type: ignore[arg-type]
    executor = A2AAgentExecutor(orch)
    queue = RecordingEventQueue()
    with caplog.at_level(logging.ERROR, logger="agent_runtime.application.serve"):
        asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))

    texts = []
    for event in queue.events:
        if isinstance(event, TaskStatusUpdateEvent):
            d = MessageToDict(event)
            if d.get("status", {}).get("state") == "TASK_STATE_FAILED":
                parts = d.get("status", {}).get("message", {}).get("parts", [])
                texts += [str(p.get("text", "")) for p in parts]
    assert texts, f"应有失败终态：{queue.events}"
    joined = " | ".join(texts)
    assert marker not in joined, f"宿主异常原文泄漏到对外失败事件：{joined!r}"
    assert any(marker in str(r.exc_info) or marker in r.getMessage() for r in caplog.records), (
        f"服务端日志应留原文：{[r.getMessage() for r in caplog.records]}"
    )


def test_executor_exports_non_dict_mapping_as_mapping_not_string():
    """非 dict 的合法映射经执行器导出仍是映射，不得退成 repr 字符串。

    独立检视 2026-10-18（全量 carried_from 680e09ef2fe1，major）：
    `completed_status_event` 经 `json_safe` 写 protobuf Struct，若 `json_safe`
    只认 `dict`，`{"nested": UserDict(...)}` 会被 `str()` 成 "{'value': 1}"，
    嵌套结构在出口丢失。`json_safe` 现按 `Mapping` 识别映射（`wire_values.json_safe`）。
    本用例走执行器与真实事件构造，锁住整条出口，而不只锁 `completed_status_event`。
    """
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    executor = A2AAgentExecutor(_NonDictMappingMetaOrchestrator())
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    completed = _completed_events(queue)
    assert len(completed) == 1, f"应恰好一个完成态：{queue.events}"
    nested = completed[0].get("metadata", {}).get(RESPONSE_METADATA_META_KEY, {}).get("nested")
    assert isinstance(nested, dict), f"非字典映射被导出成 {type(nested).__name__}：{nested!r}"
    assert nested == {"value": 1}, f"嵌套值应原样保留：{nested!r}"


# ── helpers ───────────────────────────────────────────────────────────────


def _struct_from_dict(d: dict):
    from google.protobuf.json_format import ParseDict

    struct = Struct()
    ParseDict(d, struct)
    return struct


def _now():
    from datetime import datetime, timezone

    return datetime.now(timezone.utc)


# 供执行器层变体用的领域帧已在上方导入（QueryChunk）


def test_a2a_executor_acloses_orchestrator_stream_on_any_exit():
    """A2A 执行器迭代编排流这层也要显式收尾（镜像评审 3351d38e9 改单第 4 条）。

    W1 规则只落在了 `agentcore/handler.py` 的消费循环；**A2A 执行器**是另一个消费循环，
    它迭代的正是编排器的 `stream_query` 流。编排器的 `on_request_done` 必须在消费方任务里收尾，
    于是执行器这层也要 `aclosing` 包住它：无论流正常耗尽、映射抛错还是任务被取消，
    都 `aclose` 这个编排流，而不是指望 GC。

    场景：编排器产一帧内容后中段抛错（消费循环经异常退出）。断言：编排流被显式 `aclose`
    （改前执行器只 `async for`，不 `aclose`，`aclose_calls` 恒为 0）。
    """
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
    from agent_runtime.application.serve import ServeOrchestrator

    class _MidStreamHandler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            raise RuntimeError("mid-stream boom")

    class _RecordingOrch:
        """只把 `stream_query` 返回的生成器包一层记录 `aclose`，其余全部委托给真实编排器。"""

        def __init__(self, inner):
            self._inner = inner
            self.aclose_calls = 0

        def __getattr__(self, name):
            return getattr(self._inner, name)

        def stream_query(self, ctx, *, on_cooperative_cancel=None, on_response_metadata=None):
            gen = self._inner.stream_query(
                ctx, on_cooperative_cancel=on_cooperative_cancel, on_response_metadata=on_response_metadata
            )
            self_ = self

            class _Wrap:
                def __aiter__(self):
                    return self

                async def __anext__(self):
                    return await gen.__anext__()

                async def aclose(self):
                    self_.aclose_calls += 1
                    await gen.aclose()

            return _Wrap()

    orch = _RecordingOrch(ServeOrchestrator(_MidStreamHandler()))
    executor = A2AAgentExecutor(orch)  # type: ignore[arg-type]
    queue = RecordingEventQueue()
    try:
        asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    except Exception:
        pass  # 中段抛错可能被协议库包成内部错误透传——本判据不关心它去哪，只关心编排流被收尾
    assert orch.aclose_calls >= 1, f"编排流必须被显式 aclose：{orch.aclose_calls}"
