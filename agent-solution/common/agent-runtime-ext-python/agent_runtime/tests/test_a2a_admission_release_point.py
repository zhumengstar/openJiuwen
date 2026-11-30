# coding: utf-8
"""Feat-DFX-002b 准入控制：额度归还点从响应结束改到任务执行结束（RL01 至 RL18）。

详设 `Feat-DFX-002b-runtime-concurrency-and-throttling.md` §12.0（RL01 至
RL18）与 §4.5。判据逐条对应用例表：本文件按用例表独立写成（每条的「模拟
方式」与「判据」列在 docstring 里注明），scratch 原型用例文件只参考其机械
手法、不照抄。

共同前提（基线缺陷及其修复）：`returnImmediately` 下响应先返回、任务在后台
继续执行——额度若随响应收尾归还，任务在跑、下一个请求就能占满额度，上限
形同虚设。修复后，领取仍在准入中间件（准入先于任务创建），归还由执行器
在任务执行结束时做（详设 §4.5 第 3 点）。
"""
from __future__ import annotations

import asyncio
import logging
from typing import Any, cast

import pytest

from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler, RecordingEventQueue

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


class FreshCredAdmission:
    """额度替身：每次占用返回**新凭据**（真实 `RedisTaskAdmission` 每轮新生
    凭据，详设 §4.3.1），释放只认持有中的凭据——凭据不匹配记为 `stale_release`
    且不腾出额度，让「归还了旧的、新的还在」的竞态直接显形。
    """

    def __init__(self, capacity: int) -> None:
        self._limit = capacity
        self.held: set[str] = set()
        self.calls: list[str] = []
        self._n = 0

    @property
    def max_concurrent_tasks(self) -> int:
        return self._limit

    async def current_count(self) -> int:
        return len(self.held)

    async def try_acquire(self, task_id: str):
        if len(self.held) >= self._limit:
            self.calls.append(f"reject:{task_id}")
            return None
        self._n += 1
        cred = f"slot:0#m{self._n}"
        self.held.add(cred)
        self.calls.append(f"acquire:{cred}")
        return cred

    async def release(self, acquired: str) -> None:
        if acquired in self.held:
            self.held.discard(acquired)
            self.calls.append(f"release:{acquired}")
        else:
            self.calls.append(f"stale_release:{acquired}")


class RecordingTracker:
    """活跃任务跟踪器替身：记录调用序列；`fail_on_working` 为真时登记抛错。"""

    def __init__(self, fail_on_working: bool = False) -> None:
        self.calls: list[str] = []
        self.fail_on_working = fail_on_working

    async def on_task_working(self, correlation_id, *, task_id, conversation_id,
                             status: str = "RUNNING"):
        if self.fail_on_working:
            raise RuntimeError("register-boom")
        self.calls.append(f"register:{correlation_id}")

    async def on_task_released(self, correlation_id):
        self.calls.append(f"unregister:{correlation_id}")

    async def snapshot(self):
        raise NotImplementedError


async def settle(ticks: int = 40) -> None:
    """给后台任务（returnImmediately 下任务在响应返回后继续跑）留出事件循环
    时间片，再读断言对象。
    """
    for _ in range(ticks):
        await asyncio.sleep(0.01)


def kinds(adm: FreshCredAdmission) -> list[str]:
    return [c.split(":")[0] for c in adm.calls]


# RL08 (a) 原生 `Task.cancel()`：只打断外层等待，归还本体跑完（`asyncio.shield`）。
async def test_rl08a_release_survives_native_cancellation():
    from agent_runtime.adapters.inbound.a2a.admission_lease import AdmissionLease
    adm = FreshCredAdmission(capacity=1)
    slow = asyncio.Event()
    orig = adm.release

    async def slow_release(acquired):
        await slow.wait()
        await orig(acquired)
    adm.release = slow_release  # type: ignore[method-assign]
    cred = await adm.try_acquire("t")
    lease = AdmissionLease(adm, cred, cred, "t", None)
    assert lease.adopt()
    task = asyncio.create_task(lease.release())
    await asyncio.sleep(0.01)
    task.cancel()
    await asyncio.sleep(0.01)
    slow.set()
    await asyncio.wait_for(asyncio.gather(task, return_exceptions=True), 5)
    await settle()
    assert kinds(adm) == ["acquire", "release"], adm.calls


# RL08 (b) 取消作用域发起的取消：调用方的等待不被打断，`release()` 正常返回
# （anyio 屏蔽作用域）。
async def test_rl08b_release_caller_not_interrupted_by_scope_cancellation():
    import anyio

    from agent_runtime.adapters.inbound.a2a.admission_lease import AdmissionLease
    adm = FreshCredAdmission(capacity=1)
    slow = asyncio.Event()
    orig = adm.release

    async def slow_release(acquired):
        await slow.wait()
        await orig(acquired)
    adm.release = slow_release  # type: ignore[method-assign]
    cred = await adm.try_acquire("t")
    lease = AdmissionLease(adm, cred, cred, "t", None)
    assert lease.adopt()
    holder: list = []
    returned: list[str] = []

    async def worker():
        with anyio.CancelScope() as scope:
            holder.append(scope)
            await lease.release()
            returned.append("returned")

    task = asyncio.create_task(worker())
    await asyncio.sleep(0.01)
    holder[0].cancel()
    await asyncio.sleep(0.01)
    slow.set()
    await asyncio.wait_for(asyncio.gather(task, return_exceptions=True), 5)
    await settle()
    assert returned == ["returned"], f"调用方等待被取消打断：{adm.calls}"
    assert kinds(adm) == ["acquire", "release"], adm.calls


async def _late_executor(occupy_other: bool, tracker=None):
    """中间件已兜底归还之后执行器才到（RL09/RL14 的共同前置）：租约已被
    `release_if_unadopted` 释放，执行器 `execute` 走重新占用分支。"""
    from a2a.server.agent_execution import RequestContext
    from a2a.server.context import ServerCallContext

    from agent_runtime.adapters.inbound.a2a.admission_lease import (
        LEASE_STATE_KEY,
        AdmissionLease,
    )
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    adm = FreshCredAdmission(capacity=1)
    cred1 = await adm.try_acquire("t1")
    lease = AdmissionLease(adm, cred1, cred1, "t1", tracker)
    await lease.release_if_unadopted()  # 中间件已先还（模拟）
    if occupy_other:
        await adm.try_acquire("other")  # 槽位被别的任务占着
    before = len(adm.calls)

    class _Orch(ConformingHandler):
        agent_id = "rl-orch"

        def __init__(self) -> None:
            super().__init__()
            self.started = False

        async def stream_query(self, request, on_cooperative_cancel=None, on_response_metadata=None):
            self.started = True
            yield QueryChunk.of_final_answer("x")

    ctx = ServerCallContext(state={LEASE_STATE_KEY: lease})
    rc = RequestContext(call_context=ctx, task_id="t1", context_id="c1")
    ex = A2AAgentExecutor(_Orch())

    orch = ex._orchestrator  # pylint: disable=protected-access
    err = None
    try:
        await ex.execute(rc, cast(Any, RecordingEventQueue()))
    except Exception as e:  # noqa: BLE001
        err = e
    return adm, before, err, orch.started


# RL09 (a) 中间件先还、执行器后到：额度够则重新占用（换新凭据、更新登记标识）
# 并在结束时归还，不出现陈旧释放。
async def test_rl09a_late_executor_reacquires_and_releases_once():
    tracker = RecordingTracker()
    adm, before, err, started = await _late_executor(False, tracker)
    assert err is None, err
    assert started, "处理器没有真的跑（重新占用后必须放行执行）"
    new = adm.calls[before:]
    cred2 = new[0].split(":", 1)[1]
    assert cred2 != "slot:0#m1", "重新占用必须拿新凭据，不是旧凭据"
    assert new == [f"acquire:{cred2}", f"release:{cred2}"], adm.calls
    assert await adm.current_count() == 0
    # 登记序列：中间件兜底归还时解除旧标识，重新占用时登记新标识，结束时解除新标识。
    assert tracker.calls == ["unregister:slot:0#m1", f"register:{cred2}",
                             f"unregister:{cred2}"], tracker.calls


# RL09 (b) 重新占用遇额度满：拒绝执行、记 `task_rejected`（含活跃数与上限）、
# 不多还。
async def test_rl09b_late_executor_rejected_logs_and_releases_nothing_extra(caplog):
    from a2a.utils.errors import InternalError
    with caplog.at_level(logging.WARNING):
        adm, before, err, started = await _late_executor(True)
    assert isinstance(err, InternalError), err
    assert str(err) == "Agent Runtime is temporarily unavailable", err
    assert err.data == {"businessCode": "CONCURRENCY_LIMIT_REACHED"}, err.data
    assert not started, "额度满时处理器不得运行"
    assert adm.calls[before:] == ["reject:t1"], adm.calls
    rejected = [r.getMessage() for r in caplog.records if "task_rejected" in r.getMessage()]
    assert len(rejected) == 1, rejected
    assert "currentActive=1" in rejected[0] and "maxConcurrent=1" in rejected[0], rejected
    assert any(r.levelno == logging.WARNING
               for r in caplog.records if "task_rejected" in r.getMessage())


# RL12 响应体提前断开（未被接管）：中间件兜底归还并解除登记
# （原 `_release_after_bytes` 判据按新形态迁移：aclose 注入 GeneratorExit）。
async def test_rl12_abrupt_disconnect_releases_unadopted_lease():
    from agent_runtime.adapters.inbound.a2a.admission_lease import AdmissionLease
    from agent_runtime.adapters.outbound.concurrency.task_quota import RedisTaskQuotaTracker
    from agent_runtime.bootstrap.a2a_app import _release_if_unadopted_after_bytes
    from agent_runtime.tests.doubles import ConformingCache
    adm = FreshCredAdmission(capacity=1)
    tracker = RedisTaskQuotaTracker(ConformingCache(), max_concurrent_tasks=5)
    acquired = await adm.try_acquire("a2a-abrupt")
    await tracker.on_task_working(acquired, task_id="a2a-abrupt",
                                  conversation_id="a2a-abrupt")
    lease = AdmissionLease(adm, acquired, acquired, "a2a-abrupt", tracker)

    async def body():
        yield b"chunk-1"
        await asyncio.sleep(3600)  # 客户端在此期间断开
        yield b"unreachable"  # pragma: no cover

    gen = _release_if_unadopted_after_bytes(body(), lease)
    await gen.__anext__()
    await gen.aclose()
    assert adm.calls[-1] == f"release:{acquired}", adm.calls
    snap = await tracker.snapshot()
    assert snap.current_active_tasks == 0 and snap.tasks == []


# RL13 响应体提前断开（已被接管）：中间件不归还——额度归执行器管。
async def test_rl13_abrupt_disconnect_does_not_release_adopted_lease():
    from agent_runtime.adapters.inbound.a2a.admission_lease import AdmissionLease
    from agent_runtime.bootstrap.a2a_app import _release_if_unadopted_after_bytes
    adm = FreshCredAdmission(capacity=1)
    acquired = await adm.try_acquire("a2a-adopted")
    lease = AdmissionLease(adm, acquired, acquired, "a2a-adopted", None)
    assert lease.adopt()

    async def body():
        yield b"chunk-1"
        await asyncio.sleep(3600)  # 客户端在此期间断开
        yield b"unreachable"  # pragma: no cover

    gen = _release_if_unadopted_after_bytes(body(), lease)
    await gen.__anext__()
    await gen.aclose()
    assert kinds(adm) == ["acquire"], f"已接管的租约被中间件归还了：{adm.calls}"
    await lease.release()
    assert kinds(adm) == ["acquire", "release"], adm.calls


# RL14 重新占用成功之后登记失败：已占的额度必须归还（失败原子性）。
async def test_rl14_reacquire_registration_failure_returns_the_slot():
    from a2a.utils.errors import InternalError
    adm, before, err, started = await _late_executor(False, RecordingTracker(fail_on_working=True))
    assert isinstance(err, InternalError), err
    assert not started
    assert kinds(adm)[before:] == ["acquire", "release"], adm.calls
    assert await adm.current_count() == 0


# RL17 并发调用 `release`：每次占用恰好归还一次（状态先于挂起置终态）。
async def test_rl17_concurrent_release_calls_release_the_slot_once():
    from agent_runtime.adapters.inbound.a2a.admission_lease import AdmissionLease
    adm = FreshCredAdmission(capacity=1)
    gate = asyncio.Event()
    orig = adm.release

    async def slow_release(acquired):
        await gate.wait()
        await orig(acquired)
    adm.release = slow_release  # type: ignore[method-assign]
    cred = await adm.try_acquire("t")
    lease = AdmissionLease(adm, cred, cred, "t", None)
    assert lease.adopt()
    a = asyncio.create_task(lease.release())
    b = asyncio.create_task(lease.release())
    await asyncio.sleep(0.02)
    gate.set()
    await asyncio.wait_for(asyncio.gather(a, b), 5)
    await settle()
    assert kinds(adm) == ["acquire", "release"], adm.calls
