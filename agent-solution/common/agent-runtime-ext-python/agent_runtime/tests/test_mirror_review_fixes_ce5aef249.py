# coding: utf-8

"""ce5aef249 镜像评审五项修复的回归判据。

每条判据可通过回退对应修复来变红（变异验证）。
"""
from __future__ import annotations

import pytest

from agent_runtime.domain.result import QueryChunk

# ── #1 resilient_stream: 已产出终态后不追加迟到的错误帧 ──────────────


async def _drain(gen):
    out = []
    async for c in gen:
        out.append(c)
    return out


@pytest.mark.asyncio
async def test_late_error_after_completion_is_suppressed():
    """远端在产出完成事件后断开连接且抛 A2AError：不应再产出错误帧。

    回退修复（去掉 terminal_yielded 判定）即变红。
    """
    from a2a.utils.errors import TaskNotFoundError

    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        stream_with_fallback,
    )

    completion = QueryChunk(
        type=QueryChunk.TYPE_CHUNK,
        data={"event_type": QueryChunk.EVENT_COMPLETED, "content": "done"},
    )

    async def open_stream():
        yield completion
        exc = TaskNotFoundError(message="gone")
        exc.__cause__ = None
        raise exc

    chunks = await _drain(
        stream_with_fallback(
            open_stream=open_stream,
            remote_task_id_of=lambda: "t1",
        )
    )
    assert len(chunks) == 1, f"expected only the completion, got {[c.type for c in chunks]}"
    assert chunks[0].is_completion


@pytest.mark.asyncio
async def test_error_after_non_terminal_chunk_is_still_yielded():
    """远端在提交事件后抛 A2AError：应该归类为远端错误（非终态不拦截）。"""
    from a2a.utils.errors import TaskNotFoundError

    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        stream_with_fallback,
    )

    submitted = QueryChunk.of_chunk({"event_type": "submitted", "content": ""})

    async def open_stream():
        yield submitted
        exc = TaskNotFoundError(message="gone")
        exc.__cause__ = None
        raise exc

    chunks = await _drain(
        stream_with_fallback(
            open_stream=open_stream,
            remote_task_id_of=lambda: "t1",
        )
    )
    assert len(chunks) == 2, f"expected submitted + error, got {[c.type for c in chunks]}"
    assert chunks[1].type == QueryChunk.TYPE_ERROR


# ── #2 memory_store: 容量淘汰保留未发布投影 ──────────────────────────

@pytest.mark.asyncio
async def test_unpublished_projections_survive_capacity_eviction():
    """容量为 N、全部 N+1 条未发布：pending 返回全部 N+1 条。

    回退修复（改回 popitem）即变红。
    """
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    capacity = 3
    store = InMemoryProjectionStore(capacity=capacity)

    for i in range(capacity + 1):
        p = BusProjection(
            kind=ProjectionKind.ACCEPTED,
            family=EventFamily.A2A_CALL,
            tenant_id="t",
            event_id=f"e{i}",
            causation_message_id="msg",
            correlation_id="c",
            trace_id="tr",
            occurred_at=float(i),
            task_id="task",
        )
        await store.append(p)

    pending = await store.pending("t", limit=100)
    assert len(pending) == capacity + 1


@pytest.mark.asyncio
async def test_published_projections_evicted_before_unpublished():
    """容量为 2、2 条已发布 + 1 条未发布：未发布的保留。"""
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    store = InMemoryProjectionStore(capacity=2)

    for i in range(2):
        p = BusProjection(
            kind=ProjectionKind.ACCEPTED,
            family=EventFamily.A2A_CALL,
            tenant_id="t",
            event_id=f"pub{i}",
            causation_message_id="msg",
            correlation_id="c",
            trace_id="tr",
            occurred_at=float(i),
            task_id="task",
        )
        await store.append(p)
        await store.mark_published("t", f"pub{i}")

    unpub = BusProjection(
        kind=ProjectionKind.ACCEPTED,
        family=EventFamily.A2A_CALL,
        tenant_id="t",
        event_id="unpub",
        causation_message_id="msg",
        correlation_id="c",
        trace_id="tr",
        occurred_at=10.0,
        task_id="task",
    )
    await store.append(unpub)

    pending = await store.pending("t", limit=100)
    assert len(pending) == 1
    assert pending[0].event_id == "unpub"


# ── #3 bus_wire: 孤立代理字符不抛异常 ────────────────────────────────

def test_surrogate_request_id_does_not_crash_encoder():
    """request_id 含孤立 surrogate：编码器不抛 UnicodeEncodeError。

    回退修复（去掉 surrogate 转义）即变红。
    """
    from agent_runtime.adapters.bus_wire import encode_projection
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    p = BusProjection(
        kind=ProjectionKind.FAILED,
        family=EventFamily.A2A_CALL,
        tenant_id="t",
        event_id="e1",
        causation_message_id="msg",
        correlation_id="c",
        trace_id="tr",
        occurred_at=0.0,
        task_id="\ud800",
        error_code="SURROGATE_TEST",
    )
    result = encode_projection(p)
    assert isinstance(result, str)
    result.encode("utf-8")


# ── #4 client: is_blank_text（NBSP 不算空白）──────────────────────────

def test_nbsp_prompt_is_not_replaced_by_default():
    """提示文本仅含 NBSP（U+00A0）：Java isBlank 判为非空白，保留原文。

    回退修复（改回 .strip()）即变红：Python strip 把 NBSP 当空白。
    """
    from a2a.types.a2a_pb2 import (
        TASK_STATE_INPUT_REQUIRED,
        Message,
        Part,
        TaskStatus,
    )

    from agent_runtime.adapters.outbound.remote.client import _unfinished_outcome

    status = TaskStatus(
        state=TASK_STATE_INPUT_REQUIRED,
        message=Message(parts=[Part(text=" ")]),
    )
    chunk = _unfinished_outcome(status, failure_text="fail")
    assert chunk is not None
    assert chunk.type == QueryChunk.TYPE_INTERRUPT
    assert chunk.data.get("content") == " "


def test_empty_prompt_gets_default():
    """提示文本为空串：取缺省文案。"""
    from a2a.types.a2a_pb2 import (
        TASK_STATE_INPUT_REQUIRED,
        Message,
        TaskStatus,
    )

    from agent_runtime.adapters.outbound.remote.client import _unfinished_outcome

    status = TaskStatus(
        state=TASK_STATE_INPUT_REQUIRED,
        message=Message(parts=[]),
    )
    chunk = _unfinished_outcome(status, failure_text="fail")
    assert chunk is not None
    assert chunk.data.get("content") == "Remote agent requires input"


def test_whitespace_only_prompt_gets_default():
    """提示文本仅含空格和制表符：Java isBlank 判为空白，取缺省文案。"""
    from a2a.types.a2a_pb2 import (
        TASK_STATE_INPUT_REQUIRED,
        Message,
        Part,
        TaskStatus,
    )

    from agent_runtime.adapters.outbound.remote.client import _unfinished_outcome

    status = TaskStatus(
        state=TASK_STATE_INPUT_REQUIRED,
        message=Message(parts=[Part(text=" \t ")]),
    )
    chunk = _unfinished_outcome(status, failure_text="fail")
    assert chunk is not None
    assert chunk.data.get("content") == "Remote agent requires input"


# ── #5 config: agent_id 值校验 ────────────────────────────────────

def test_agent_id_with_space_is_rejected():
    """agent_id 含空格：build_url 抛 ValueError。"""
    from agent_runtime.adapters.outbound.versatile.config import VersatileConfig

    cfg = VersatileConfig(url_template="https://r/{agent_id}")
    with pytest.raises(ValueError, match="agent_id"):
        cfg.build_url("c42", agent_id="a b")


def test_agent_id_with_brace_is_rejected():
    """agent_id 含花括号：build_url 抛 ValueError。"""
    from agent_runtime.adapters.outbound.versatile.config import VersatileConfig

    cfg = VersatileConfig(url_template="https://r/{agent_id}")
    with pytest.raises(ValueError, match="agent_id"):
        cfg.build_url("c42", agent_id="a{b")


def test_agent_id_with_pipe_is_rejected():
    """agent_id 含管道符：build_url 抛 ValueError。"""
    from agent_runtime.adapters.outbound.versatile.config import VersatileConfig

    cfg = VersatileConfig(url_template="https://r/{agent_id}")
    with pytest.raises(ValueError, match="agent_id"):
        cfg.build_url("c42", agent_id="a|b")


def test_clean_agent_id_passes():
    """正常 agent_id：build_url 返回渲染后的地址。"""
    from agent_runtime.adapters.outbound.versatile.config import VersatileConfig

    cfg = VersatileConfig(url_template="https://r/{agent_id}")
    assert cfg.build_url("c42", agent_id="agent-7") == "https://r/agent-7"


# ── #1b resilient_stream: 续订循环同样遵守终态守卫 ──────────────────


@pytest.mark.asyncio
async def test_resubscribe_late_error_after_terminal_is_suppressed():
    """续订流已产出完成事件后远端抛 A2AError：不应再追加错误帧。

    回退修复（去掉续订循环中 terminal_yielded 判定）即变红。
    用 InternalError 而非 TaskNotFoundError：后者被上游 except 分支截获、走 break 路径。
    """
    from a2a.utils.errors import InternalError

    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        stream_with_fallback,
    )

    completion = QueryChunk(
        type=QueryChunk.TYPE_CHUNK,
        data={"event_type": QueryChunk.EVENT_COMPLETED, "content": "done"},
    )

    call_count = 0

    async def open_stream():
        nonlocal call_count
        call_count += 1
        if call_count == 1:
            yield QueryChunk.of_chunk({"event_type": "submitted", "content": ""})
            raise ConnectionError("断流")

    async def resubscribe(task_id):
        yield completion
        exc = InternalError(message="gone after terminal")
        exc.__cause__ = None
        raise exc

    chunks = await _drain(
        stream_with_fallback(
            open_stream=open_stream,
            remote_task_id_of=lambda: "t1",
            resubscribe=resubscribe,
        )
    )
    terminal_chunks = [c for c in chunks if c.is_completion or c.type == QueryChunk.TYPE_ERROR]
    assert len(terminal_chunks) == 1, f"expected exactly 1 terminal, got {terminal_chunks}"
    assert terminal_chunks[0].is_completion


@pytest.mark.asyncio
async def test_resubscribe_error_without_terminal_is_yielded():
    """续订流未产出终态时远端抛 A2AError：应归类为远端错误。"""
    from a2a.utils.errors import InternalError

    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        stream_with_fallback,
    )

    call_count = 0

    async def open_stream():
        nonlocal call_count
        call_count += 1
        if call_count == 1:
            yield QueryChunk.of_chunk({"event_type": "submitted", "content": ""})
            raise ConnectionError("断流")

    class _RaisingIter:
        def __init__(self):
            exc = InternalError(message="direct error")
            exc.__cause__ = None
            self._exc = exc

        def __aiter__(self):
            return self

        async def __anext__(self):
            raise self._exc

    def resubscribe(task_id):
        return _RaisingIter()

    chunks = await _drain(
        stream_with_fallback(
            open_stream=open_stream,
            remote_task_id_of=lambda: "t1",
            resubscribe=resubscribe,
            max_resubscribes=1,
        )
    )
    error_chunks = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert len(error_chunks) == 1, f"expected exactly 1 error, got {[c.type for c in chunks]}"
    assert error_chunks[0].data.get("kind") == "remote", \
        "error must be classified by _classified_failure (kind=remote), not the bare fallback"


