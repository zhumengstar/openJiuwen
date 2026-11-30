# coding: utf-8

"""断流降级的差分：三级顺序、指数退避、不重发（第七维度第三项）。

## 覆盖什么

断流后的处置是对外可观察行为——同一次网络中断，存量能回捞出结果，
本版若直接判失败，调用方看到的就是两个不同的结局。

三级顺序：**重订阅（至多三次，指数退避）→ 按标识查询 → 抛出**。

## 期望值来源

全部取自存量的冻结断言（`applications/a2a_service/tests/framework_parallel/
test_drive_sub_agent.py`），不是本处现定：

| 事实 | 存量断言 | 行 |
|---|---|---|
| 重订阅一次即成功 | `subscribe_calls == 1`、`sleeps == [2]` | `:164-165` |
| 重订阅耗尽后查询 | `subscribe_calls == 3`、`get_task_calls == 1`、`sleeps == [2, 4, 8]` | `:195-197` |
| 不支持重订阅则查询 | `get_task_calls == 1` | `:140` |

**退避序列 `[2, 4, 8]` 是这组判据里最易写错的一条**——只读第一条存量断言会得出
「退避 2 秒」这个固定值，而第二条断言写的是指数序列。本版曾按固定值实现。

## 重试的对象是订阅，不是发起

存量断流后走 `client.subscribe(child_task_id)`，不重新 `send_message`
（`orchestrator/handlers/remote_agent_handler.py:938-942`）。重新发起会让远端把同一份
工作跑两遍。本组有一条判据专门锁住「发起只发生一次」。

唯一的重新发起是远端对首投一个事件都没回过时的传输故障重发（照上游 Java，判据在
`test_first_delivery_transport_resend.py`）。本组各判据的首投失败都是普通 `ConnectionError`，
不属协议库包装的传输故障，不触发它。
"""
from __future__ import annotations

from typing import AsyncIterator

import pytest
from a2a.client.errors import A2AClientError
from a2a.types import TaskNotFoundError, UnsupportedOperationError

from agent_runtime.adapters.outbound.remote.resilient_stream import (
    BACKOFF_BASE_S,
    DEFAULT_MAX_RESUBSCRIBES,
    REMOTE_REPORTED_KIND,
    backoff_delay_s,
    stream_with_fallback,
)
from agent_runtime.domain.result import QueryChunk

#: 存量冻结的退避序列（`test_drive_sub_agent.py:197` 的 `sleeps == [2, 4, 8]`）。
LEGACY_BACKOFF_SEQUENCE = [2, 4, 8]

#: 存量冻结的重订阅次数上限（同文 `:195` 的 `subscribe_calls == 3`）。
LEGACY_MAX_RESUBSCRIBES = 3


class _Recorder:
    """记录退避时长与各路调用次数；退避不真等。"""

    def __init__(self) -> None:
        self.sleeps: list[float] = []
        self.open_calls = 0
        self.subscribe_calls = 0
        self.fetch_calls = 0

    async def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)


async def _chunks(*contents: str) -> AsyncIterator[QueryChunk]:
    for c in contents:
        yield QueryChunk.of_event("final_answer_chunk", content=c)


async def _broken(*before: str) -> AsyncIterator[QueryChunk]:
    """产出若干块后断开。"""
    for c in before:
        yield QueryChunk.of_event("final_answer_chunk", content=c)
    raise ConnectionError("stream disconnected")


async def _drain(gen: AsyncIterator[QueryChunk]) -> list[QueryChunk]:
    return [c async for c in gen]


# ── 一级：正常路径不进降级 ──────────────────────────────────


@pytest.mark.anyio
async def test_normal_stream_never_enters_fallback() -> None:
    """流正常走完时一次降级都不发生。

    降级路径有副作用（退避、重订阅），在正常路径上触发会平白拉长每次调用。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        rec.open_calls += 1
        return _chunks("正常内容")

    chunks = await _drain(
        stream_with_fallback(
            _open, remote_task_id_of=lambda: "child-1", sleep=rec.sleep
        )
    )
    assert [c.content for c in chunks] == ["正常内容"]
    assert rec.sleeps == [], "正常路径不该退避"
    assert rec.open_calls == 1


# ── 二级：重订阅 ────────────────────────────────────────────


@pytest.mark.anyio
async def test_resubscribe_once_matches_legacy_first_backoff() -> None:
    """断流后第一级是**重订阅**，该次退避 2 秒。

    存量冻结：`subscribe_calls == 1`、`sleeps == [2]`（`test_drive_sub_agent.py:164-165`）。

    **这条判据能失败**：跳过重订阅直接查询立刻转红。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        rec.open_calls += 1
        return _broken("断前内容")

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        return _chunks("重订阅拿到的结果")

    chunks = await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.subscribe_calls == 1
    assert rec.sleeps == [LEGACY_BACKOFF_SEQUENCE[0]]
    assert [c.content for c in chunks] == ["断前内容", "重订阅拿到的结果"]


@pytest.mark.anyio
async def test_backoff_is_exponential_not_fixed() -> None:
    """退避是**指数序列** `[2, 4, 8]`，不是固定 2 秒。

    存量冻结：`sleeps == [2, 4, 8]`（`test_drive_sub_agent.py:197`）。
    固定退避会在远端持续不可用时形成密集重试，把一次抖动放大成对远端的压力。

    **这条判据能失败**：改回固定退避立刻转红——这正是本版此前的实现。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        return _broken()

    await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            fetch_final=None,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.sleeps == LEGACY_BACKOFF_SEQUENCE
    assert rec.subscribe_calls == LEGACY_MAX_RESUBSCRIBES


@pytest.mark.anyio
async def test_originating_call_happens_exactly_once() -> None:
    """**发起只发生一次**——降级一律不重发（§7.4.1）。

    重新发起会让远端把同一份工作跑两遍：它无从知道这是同一次调用的续接，
    只能当新调用受理，于是两份结果都回来，调用方看到重复内容。

    **这条判据能失败**：在降级路径里再调一次发起立刻转红——本版此前的三级
    「重试发起」正是这么写的。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        rec.open_calls += 1
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        return _broken()

    await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.open_calls == 1, "降级路径不得重新发起调用"
    assert rec.subscribe_calls == LEGACY_MAX_RESUBSCRIBES


@pytest.mark.anyio
async def test_progress_in_resubscribed_stream_resets_backoff() -> None:
    """重订阅流内收到事件即**重置退避档位与次数**（§7.4.3）。

    存量在流内每收到一个事件就 `retry_count = 0`
    （`remote_agent_handler.py:944`）——收到事件说明连接已恢复，
    此后再断是新的一次中断，不继承上一次的档位，也不计入连续失败次数。

    场景：前两轮**有进展后断开**（各重置一次），第三轮起**连续无进展**。
    退避序列因此是 `[2, 2, 2, 4, 8]`——前三个 2 分别来自两次重置后的首档与
    第三轮的首档，其后 4、8 是连续无进展的升档。

    **这条判据能失败**：去掉重置后序列变为 `[2, 4, 8]`（第三轮就到上限）。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        # 前两轮有进展（产出事件后断），其后无进展（直接断）
        if rec.subscribe_calls <= 2:
            return _broken(f"第{rec.subscribe_calls}轮内容")
        return _broken()

    chunks = await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.sleeps == [2, 2, 2, 4, 8], f"重置未按存量语义生效，实际退避 {rec.sleeps}"
    assert rec.subscribe_calls == 5
    # 有进展的两轮内容已送出，不因后续失败而丢弃
    assert [c.content for c in chunks[:2]] == ["第1轮内容", "第2轮内容"]


@pytest.mark.anyio
@pytest.mark.parametrize("error_cls", [UnsupportedOperationError, TaskNotFoundError])
async def test_unsupported_resubscribe_falls_through_to_query_without_exhausting_retries(
    error_cls: type,
) -> None:
    """重订阅遇到**远端明确不支持／任务未找到**，不是瞬时故障，不重试到耗尽。

    存量冻结：不支持时 `get_task_calls == 1`（`test_drive_sub_agent.py:140`）、
    **零退避**（该用例不 mock `asyncio.sleep`，因为压根不会调用）。

    本条同时锁住此前的一处真实缺口：此前 `UnsupportedOperationError`／`TaskNotFoundError`
    落进通用 `except Exception`，会被当成瞬时故障重试满 3 次、付出 `[2,4,8]`=14 秒
    全部退避才降级——**这条判据必须能红**：把两个异常类型从专属分支里去掉、
    落回通用 `except Exception`，`subscribe_calls` 会变成 3、`sleeps` 会变成 `[2,4,8]`。

    残留的一点代价：进入本次尝试前已经排队的那一次退避（`sleeps == [2]`）无法消除
    ——它发生在识别出异常类型之前；存量因为是"先判类型再决定要不要退避"的单一循环，
    这一点退避从未发生。这个差异已知且很小，登记在案，不在本条判据的断言范围内
    （断言的是"不再继续重试"，不是"连已排队的这一次都没发生"）。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        raise error_cls("远端不支持重订阅或任务未找到")

    async def _fetch(task_id: str) -> QueryChunk:
        rec.fetch_calls += 1
        return QueryChunk.of_event("final_answer_chunk", content="查询拿到的终态")

    chunks = await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            fetch_final=_fetch,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.subscribe_calls == 1, "不支持/未找到不应重试到耗尽"
    assert rec.sleeps == [LEGACY_BACKOFF_SEQUENCE[0]], "不该产生第二、三档退避"
    assert rec.fetch_calls == 1
    assert [c.content for c in chunks] == ["查询拿到的终态"]


@pytest.mark.anyio
async def test_a2a_client_error_without_transport_cause_fails_fast() -> None:
    """`A2AClientError` **没有传输层 `__cause__`** 时不重试、不查终态，按远端给出的失败归类产一帧错误后收束。

    本客户端经由 a2a-sdk 的 `handle_http_exceptions` 把真实 httpx 传输故障包成 `A2AClientError` 时会带
    `__cause__`；未映射的 JSON-RPC 业务错误走兜底分支、不挂 `__cause__`——这是远端明确给出的业务拒绝，
    不是瞬时故障，重试没有意义（存量 `remote_agent_handler.py` 的 `_drive_sub_agent` 同样不重试）。

    **不原样抛出**（待修清单 N77）：远端已受理这次调用，它回的错误照上游 `completeOutcomeOnStreamEnd` 交给
    `RemoteInvocationBatchMapper.applyOutcome` 归类，文案取去掉协议库前缀的远端原文（`safeMessage`），
    帧带 `REMOTE_REPORTED_KIND`，调用编排件据它不向远端发取消。

    **这条判据能失败**：把 `if exc.__cause__ is None:` 这一支去掉，本条异常会被当成瞬时故障吞掉进入下一轮
    重试；改回原样抛出，本条拿不到错误帧。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        raise A2AClientError("JSON-RPC Error -32602: Invalid params")  # 无 __cause__

    async def _fetch(task_id: str) -> QueryChunk:
        rec.fetch_calls += 1
        return QueryChunk.of_completion("不该查终态")

    chunks = await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            fetch_final=_fetch,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.subscribe_calls == 1, "非传输故障不该重试"
    assert rec.sleeps == [LEGACY_BACKOFF_SEQUENCE[0]]
    assert rec.fetch_calls == 0, "远端已给出结论，不该再查终态"
    assert [(c.type, c.code, c.message, c.data.get("kind")) for c in chunks] == [
        (QueryChunk.TYPE_ERROR, "REMOTE_UNAVAILABLE", "远端在流内返回错误（Invalid params）", REMOTE_REPORTED_KIND)
    ]


@pytest.mark.anyio
async def test_a2a_client_error_with_transport_cause_keeps_retrying() -> None:
    """`A2AClientError` **带传输层 `__cause__`** 时按瞬时故障重试，行为不变。

    本条是上一条的对照组：确认收窄异常范围没有连带误伤真正的传输故障重试路径。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        try:
            raise ConnectionError("network unreachable")
        except ConnectionError as cause:
            raise A2AClientError("Network communication error") from cause

    async def _fetch(task_id: str) -> QueryChunk:
        rec.fetch_calls += 1
        return QueryChunk.of_event("final_answer_chunk", content="断连期间已完成")

    chunks = await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            fetch_final=_fetch,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.subscribe_calls == LEGACY_MAX_RESUBSCRIBES, "传输故障仍应重试到耗尽"
    assert rec.sleeps == LEGACY_BACKOFF_SEQUENCE
    assert [c.content for c in chunks] == ["断连期间已完成"]


# ── 三级：查询终态 ──────────────────────────────────────────


@pytest.mark.anyio
async def test_resubscribe_exhausted_then_query_final() -> None:
    """重订阅耗尽后**仍先查询终态**，不直接判失败。

    存量冻结：`subscribe_calls == 3`、`get_task_calls == 1`
    （`test_drive_sub_agent.py:195-196`）。少这一步会把已完成的任务判成失败。
    """
    rec = _Recorder()

    def _open() -> AsyncIterator[QueryChunk]:
        return _broken()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        return _broken()

    async def _fetch(task_id: str) -> QueryChunk:
        rec.fetch_calls += 1
        return QueryChunk.of_event("final_answer_chunk", content="断连期间已完成")

    chunks = await _drain(
        stream_with_fallback(
            _open,
            resubscribe=_resub,
            fetch_final=_fetch,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.subscribe_calls == LEGACY_MAX_RESUBSCRIBES
    assert rec.fetch_calls == 1
    assert [c.content for c in chunks] == ["断连期间已完成"]


@pytest.mark.anyio
async def test_all_levels_exhausted_yields_error() -> None:
    """三级全部无果才产出错误块。

    **提前判失败**与**永不判失败**都是缺陷，这条锁的是「走完才判」。
    """
    rec = _Recorder()

    async def _fetch(task_id: str) -> None:
        rec.fetch_calls += 1
        return None

    chunks = await _drain(
        stream_with_fallback(
            lambda: _broken(),
            resubscribe=lambda t: _broken(),
            fetch_final=_fetch,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.fetch_calls == 1
    assert len(chunks) == 1 and chunks[0].data.get("code") == "REMOTE_UNAVAILABLE"


# ── 无远端标识：不降级 ──────────────────────────────────────


@pytest.mark.anyio
async def test_no_remote_id_aborts_without_any_fallback() -> None:
    """远端标识未捕获时**直接判失败**，一级降级都不走（§7.4.2）。

    存量在无标识时直接抛出（`remote_agent_handler.py:985-986`）：
    远端是否受理过这次调用未知，没有标识可订阅、可查询，恢复只能靠重发，
    而重发会让远端执行两遍。

    **这条判据能失败**：无标识时仍去重订阅或查询立刻转红。
    """
    rec = _Recorder()

    def _resub(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        return _chunks("不该被调用")

    async def _fetch(task_id: str) -> QueryChunk:
        rec.fetch_calls += 1
        return QueryChunk.of_event("final_answer_chunk", content="不该被调用")

    chunks = await _drain(
        stream_with_fallback(
            lambda: _broken(),
            resubscribe=_resub,
            fetch_final=_fetch,
            remote_task_id_of=lambda: "",
            sleep=rec.sleep,
        )
    )
    assert rec.subscribe_calls == 0, "无标识时不该重订阅"
    assert rec.fetch_calls == 0, "无标识时不该查询"
    assert rec.sleeps == [], "无标识时不该退避"
    assert len(chunks) == 1 and chunks[0].data.get("code") == "REMOTE_UNAVAILABLE"


# ── 常量与存量一致 ──────────────────────────────────────────


def test_backoff_sequence_matches_legacy() -> None:
    """退避序列与重订阅上限与存量逐值一致。

    **这条判据能失败**：改基数或改上限立刻转红。
    """
    assert DEFAULT_MAX_RESUBSCRIBES == LEGACY_MAX_RESUBSCRIBES
    assert [
        backoff_delay_s(n) for n in range(1, DEFAULT_MAX_RESUBSCRIBES + 1)
    ] == LEGACY_BACKOFF_SEQUENCE
    assert BACKOFF_BASE_S == 2


@pytest.mark.anyio
async def test_empty_resubscribe_stream_falls_through_to_query() -> None:
    """重订阅**正常结束但零产出**时继续降级，不当作拿到结果（§7.4）。

    远端任务在退避的这段时间里已经跑完，而订阅返回的是订阅时刻**之后**的事件——
    之前推送过的不再重发。就此返回会让调用方拿到空结果，
    而终态查询本来能取回完整答案。

    **这条判据能失败**：把零产出的正常结束当成功（订阅流一结束就 return）立刻转红。
    该缺陷正是部署级 E2E 实测出来的——进程内的订阅替身总会产出内容，
    「正常结束」与「拿到结果」在替身下永远同时成立，区别显不出来。
    """
    rec = _Recorder()

    async def _empty(task_id: str) -> AsyncIterator[QueryChunk]:
        rec.subscribe_calls += 1
        return
        yield  # pragma: no cover  使其成为异步生成器

    async def _fetch(task_id: str) -> QueryChunk:
        rec.fetch_calls += 1
        return QueryChunk.of_event("final_answer_chunk", content="查询取回的完整答案")

    chunks = await _drain(
        stream_with_fallback(
            lambda: _broken("断前内容"),
            resubscribe=_empty,
            fetch_final=_fetch,
            remote_task_id_of=lambda: "child-1",
            sleep=rec.sleep,
        )
    )
    assert rec.fetch_calls == 1, "零产出的订阅之后必须继续查询终态"
    assert [c.content for c in chunks] == ["断前内容", "查询取回的完整答案"]
