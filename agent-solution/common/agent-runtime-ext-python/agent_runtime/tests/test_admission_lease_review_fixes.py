# coding: utf-8
# pylint: disable=protected-access
"""并发准入层检视修复的确定性判据（Feat-DFX-002b；修复提交 75a399702，检视 RALN-1、RALN-1b、RALN-2）。

## 钉住的三件事

- RALN-1：中间件兜底归还挂起在途时，晚到执行器 `reacquire()` 换了新凭据。期望（详设 §4.5 第 6 点
  「每次占用恰好归还一次」、§4.3.1「并发上限被凭空放大」）：兜底还的是旧占用，新占用由执行器收尾时还；
  处理器运行期间它自己的槽位一直占着。修复前兜底在挂起之后才读实例字段，还掉的是新占用。
- RALN-1b：只配活跃任务跟踪器（无准入闸）时，晚到执行器重新登记，在途的解除登记不得删掉新登记
  （详设 §7.2 活跃任务列表反映非终态任务；RL10「仅配跟踪器时任务在跑时活跃数 1」）。
- RALN-2：真 `create_a2a_app` 加协议库：续传在上一轮仍在执行时到达、兜底先还了额度、执行器晚到时
  额度已满。期望（详设 §8「用户手动续传遇额度耗尽 | … Task 保持 INPUT_REQUIRED，不恢复、不占额度」；
  §4.4 续传表「Task 不被触碰、保持 INPUT_REQUIRED」）：`GetTask` 仍为 INPUT_REQUIRED、处理器零调用。
  对照组额度不满时续传照常执行到 COMPLETED。

## 编排全部用 Event，不靠睡眠

检视脚本用 `asyncio.sleep(IO)` 造窗口；这里改成可控的 `asyncio.Event`：跟踪器替身在解除登记旧标识时
停在门上（模拟一次存储往返），处理器替身停在门上，测试按需放行。准入闸与跟踪器是替身（真实实现是
Redis，属不可控外部）；`AdmissionLease`、`A2AAgentExecutor`、`create_a2a_app`、协议库都是真的。
`asyncio.wait_for` 的超时只防挂死，不参与次序。
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional, cast

import pytest
from a2a.server.agent_execution import RequestContext
from a2a.server.context import ServerCallContext
from a2a.types import Task, TaskStatus, a2a_pb2

from agent_runtime.adapters.inbound.a2a.admission_lease import LEASE_STATE_KEY, AdmissionLease
from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler, RecordingEventQueue

_HANG_GUARD_S = 10.0


class _Gate:
    """准入闸替身（真实为 Redis 实现）：每次占用发新凭据；记下全部动作。

    `refill` 为真时模拟满载：任何一次归还腾出的额度立刻被别的请求（竞争者）占走。
    """

    def __init__(self, capacity: int) -> None:
        self.capacity = capacity
        self.held: set[str] = set()
        self.calls: list[str] = []
        self.refill = False
        self._issued = 0
        self._competitors = 0

    @property
    def max_concurrent_tasks(self) -> int:
        return self.capacity

    async def current_count(self) -> int:
        return len(self.held)

    async def try_acquire(self, task_id: str) -> Optional[str]:  # noqa: ARG002
        if len(self.held) >= self.capacity:
            self.calls.append("reject")
            return None
        self._issued += 1
        credential = f"slot:{self._issued}"
        self.held.add(credential)
        self.calls.append(f"acquire:{credential}")
        return credential

    def occupy_free_capacity(self) -> None:
        while len(self.held) < self.capacity:
            self._competitors += 1
            credential = f"competitor:{self._competitors}"
            self.held.add(credential)
            self.calls.append(f"taken:{credential}")

    async def release(self, credential: str) -> None:
        if credential in self.held:
            self.held.discard(credential)
            self.calls.append(f"release:{credential}")
        else:
            self.calls.append(f"stale_release:{credential}")
        if self.refill:
            self.occupy_free_capacity()


class _Tracker:
    """活跃任务跟踪器替身（真实为 Redis 实现）。

    `hold` 指定的标识在解除登记时先停在门上（`unregister_entered` 置位、等 `unregister_proceed`），
    门开之后才真正删除——模拟一次存储往返中的挂起点。
    """

    def __init__(self, hold: str = "") -> None:
        self.live: set[str] = set()
        self.calls: list[str] = []
        self.hold = hold
        self.unregister_entered = asyncio.Event()
        self.unregister_proceed = asyncio.Event()

    async def on_task_working(  # noqa: ARG002
        self, tracking_id: str, *, task_id: str, conversation_id: str, status: str = "RUNNING"
    ) -> None:
        self.live.add(tracking_id)
        self.calls.append(f"register:{tracking_id}")

    async def on_task_released(self, tracking_id: str) -> None:
        if tracking_id == self.hold:
            self.unregister_entered.set()
            await self.unregister_proceed.wait()
        self.live.discard(tracking_id)
        self.calls.append(f"unregister:{tracking_id}")

    async def snapshot(self) -> list[str]:
        return sorted(self.live)


class _GatedHandler(ConformingHandler):
    agent_id = "gated"

    def __init__(self) -> None:
        super().__init__()
        self.entered = asyncio.Event()
        self.proceed = asyncio.Event()

    async def stream_query(  # noqa: ARG002
        self, request: Any, on_cooperative_cancel: Any = None, on_response_metadata: Any = None
    ):
        self.entered.set()
        await self.proceed.wait()
        yield QueryChunk.of_final_answer("done")


def _request_context(lease: AdmissionLease) -> RequestContext:
    return RequestContext(
        call_context=ServerCallContext(state={LEASE_STATE_KEY: lease}),
        task_id="t1",
        context_id="c1",
    )


# ── RALN-1 ──────────────────────────────────────────────────────


async def test_raln_1_fallback_release_returns_the_old_slot_while_the_late_executor_keeps_its_own() -> None:
    """RALN-1：兜底归还挂起时晚到执行器到达 → 兜底还旧占用；处理器运行期间自己的槽位一直占着；
    收尾后新占用由执行器还，全程无陈旧归还、无泄漏。

    编排（检视脚本 `repro_raln1_release_reads_mutated_credential.py` 的次序，窗口改用 Event）：
    中间件已占用 `slot:1` 并登记 → 起兜底归还，它停在「解除登记 `slot:1`」的存储往返里 → 起执行器，
    `adopt()` 失败 → **`reacquire()` 先等在途的兜底归还落地**（!881 检视 A1：不等的话上限为 1 时它看到
    自己刚要还的槽位仍被占而自拒），此时处理器未进入、没有第二次占用 → 放行兜底归还 → `reacquire()`
    拿到 `slot:2`、处理器进入 → 读水位 → 放行处理器。挂起前快照凭据（RALN-1 修复）仍保留作纵深防御。
    """
    gate = _Gate(capacity=2)
    tracker = _Tracker(hold="slot:1")
    first = await gate.try_acquire("t1")
    assert first == "slot:1"
    await tracker.on_task_working(first, task_id="t1", conversation_id="t1")
    lease = AdmissionLease(gate, first, first, "t1", tracker)
    handler = _GatedHandler()
    executor = A2AAgentExecutor(handler)

    fallback = asyncio.ensure_future(lease.release_if_unadopted())
    await asyncio.wait_for(tracker.unregister_entered.wait(), _HANG_GUARD_S)
    execution = asyncio.ensure_future(
        executor.execute(cast(Any, _request_context(lease)), cast(Any, RecordingEventQueue()))
    )
    for _ in range(50):
        await asyncio.sleep(0)
    assert not handler.entered.is_set() and gate.calls == ["acquire:slot:1"], (
        f"兜底归还在途时，晚到执行器须等它落地再重新占用：{gate.calls}"
    )

    tracker.unregister_proceed.set()
    await asyncio.wait_for(fallback, _HANG_GUARD_S)
    await asyncio.wait_for(handler.entered.wait(), _HANG_GUARD_S)
    assert gate.calls == ["acquire:slot:1", "release:slot:1", "acquire:slot:2"], (
        f"前提：执行器走的是晚到重新占用那条路，且在兜底归还落地之后：{gate.calls}"
    )
    held_while_running = sorted(gate.held)
    live_while_running = sorted(tracker.live)

    handler.proceed.set()
    await asyncio.wait_for(execution, _HANG_GUARD_S)

    assert held_while_running == ["slot:2"], (
        f"处理器运行期间：旧占用已还、自己的槽位仍占着；实际 {held_while_running}（{gate.calls}）"
    )
    assert live_while_running == ["slot:2"], f"在跑任务的登记须在：{live_while_running}（{tracker.calls}）"
    assert gate.calls == ["acquire:slot:1", "release:slot:1", "acquire:slot:2", "release:slot:2"], (
        f"每次占用恰好归还一次、无陈旧归还：{gate.calls}"
    )
    assert gate.held == set(), f"收尾后无泄漏：{gate.held}"
    assert tracker.live == set()


# ── RALN-1b ─────────────────────────────────────────────────────


async def test_raln_1b_tracker_only_late_executor_registration_survives_the_in_flight_unregister() -> None:
    """RALN-1b：不配准入闸、只配跟踪器 → 晚到执行器重新登记之后，兜底归还在途的解除登记落下，
    在跑任务的登记仍在（活跃数 1）；收尾后登记清空。

    中间件在无闸时的登记标识是现场生成的随机值；这里用 `uuid-1` 表示那一个。修复前重新登记沿用
    同一标识，在途解除登记把它删掉，任务在跑而活跃列表为空。
    """
    tracker = _Tracker(hold="uuid-1")
    await tracker.on_task_working("uuid-1", task_id="t1", conversation_id="t1")
    lease = AdmissionLease(None, None, "uuid-1", "t1", tracker)
    handler = _GatedHandler()
    executor = A2AAgentExecutor(handler)

    fallback = asyncio.ensure_future(lease.release_if_unadopted())
    await asyncio.wait_for(tracker.unregister_entered.wait(), _HANG_GUARD_S)
    execution = asyncio.ensure_future(
        executor.execute(cast(Any, _request_context(lease)), cast(Any, RecordingEventQueue()))
    )
    for _ in range(50):
        await asyncio.sleep(0)
    assert not handler.entered.is_set(), "兜底归还在途时，晚到执行器须等它落地再重新登记（!881 检视 A1）"

    tracker.unregister_proceed.set()
    await asyncio.wait_for(fallback, _HANG_GUARD_S)
    await asyncio.wait_for(handler.entered.wait(), _HANG_GUARD_S)
    registrations = [c for c in tracker.calls if c.startswith("register:")]
    assert len(registrations) == 2, f"前提：晚到执行器确实重新登记了一次：{tracker.calls}"
    live_while_running = set(tracker.live)

    handler.proceed.set()
    await asyncio.wait_for(execution, _HANG_GUARD_S)

    assert len(live_while_running) == 1, (
        f"任务在跑时活跃数须为 1：{sorted(live_while_running)}（{tracker.calls}）"
    )
    assert "uuid-1" not in live_while_running, "旧登记已由兜底解除"
    assert tracker.live == set(), f"收尾后登记清空：{tracker.calls}"


# ── !881 检视 A1 ─────────────────────────────────────────────────


async def test_a1_reacquire_waits_for_the_in_flight_fallback_release_at_capacity_one() -> None:
    """上限为 1：兜底归还在途（解除登记停在存储往返里）时晚到执行器重新占用，须等归还落地再占，
    而不是看到自己刚要还的槽位仍被占而自拒（!881 检视 A1；修前 `reacquire()` 立刻返回假、记
    `task_rejected`，续传任务静默停在 INPUT_REQUIRED 或新任务落 FAILED）。
    """
    gate = _Gate(capacity=1)
    tracker = _Tracker(hold="slot:1")
    first = await gate.try_acquire("t1")
    await tracker.on_task_working(first, task_id="t1", conversation_id="t1")
    lease = AdmissionLease(gate, first, first, "t1", tracker)

    fallback = asyncio.ensure_future(lease.release_if_unadopted())
    await asyncio.wait_for(tracker.unregister_entered.wait(), _HANG_GUARD_S)
    reacquired = asyncio.ensure_future(lease.reacquire())
    for _ in range(50):
        await asyncio.sleep(0)
    assert not reacquired.done(), f"兜底归还在途时重新占用就有了结论：{gate.calls}"

    tracker.unregister_proceed.set()
    assert await asyncio.wait_for(reacquired, _HANG_GUARD_S), f"兜底归还落地后重新占用被拒：{gate.calls}"
    await asyncio.wait_for(fallback, _HANG_GUARD_S)
    assert gate.calls == ["acquire:slot:1", "release:slot:1", "acquire:slot:2"], gate.calls
    assert gate.held == {"slot:2"}, gate.held


@pytest.mark.parametrize("state_name", ["TASK_STATE_COMPLETED", "TASK_STATE_FAILED", "TASK_STATE_CANCELED"])
async def test_a2_late_executor_rejected_on_a_terminal_task_returns_silently(state_name: str) -> None:
    """!881 检视 A2：晚到执行器重新占用遇额度满时，任务若已是终态，同样不抛错、不产事件、直接返回。

    抛错的话协议库把已终态的任务翻成 FAILED（客户端先拿到完成、`GetTask` 却读到失败）。上游 FEAT-063
    「续传被拒绝时不得改变原 Task 状态」；上游 Java 在结构上让这条路径走不到（入口预占用、执行器接管），
    本仓有兜底归还所以走得到，按同一意图把终态纳入静默返回。修前（只判要求输入）抛 `InternalError`。
    """
    gate = _Gate(capacity=1)
    first = await gate.try_acquire("t1")
    lease = AdmissionLease(gate, first, first, "t1", None)
    await lease.release_if_unadopted()          # 兜底已还
    gate.occupy_free_capacity()                 # 额度随即被别的请求占满
    task = Task(id="t1", context_id="c1", status=TaskStatus(state=getattr(a2a_pb2, state_name)))
    context = RequestContext(
        call_context=ServerCallContext(state={LEASE_STATE_KEY: lease}),
        task_id="t1", context_id="c1", task=task,
    )
    handler = _GatedHandler()
    events: list = []

    class _RecQueue:
        async def enqueue_event(self, event: Any) -> None:
            events.append(event)

    await A2AAgentExecutor(handler).execute(context, _RecQueue())   # 不抛
    assert not handler.entered.is_set(), "额度满时处理器不该运行"
    assert events == [], f"已终态的任务不该再收到事件：{events}"
