# coding: utf-8

"""Feat-DFX-002b 准入控制：custom-rest 入口的准入闸接线端到端。

复用替身库的 `ScriptedRunner` 与 `test_rest_router_e2e.py` 的 `_OutputSchema`，
只加 `admission` 这一个变量维度——两条既有判据文件各自锁自己的关注点，
这里不重复流式契约/聚合契约本身，只验准入闸接线是否正确。
"""
from __future__ import annotations

import asyncio
from typing import Optional

from agent_runtime.adapters.outbound.concurrency.task_quota import RedisTaskQuotaTracker
from agent_runtime.tests.doubles import ConformingCache


class _FakeAdmission:
    """准入闸替身：可配置初始额度，记录 acquire/release 调用序列供断言。"""

    def __init__(self, capacity: int, *, count_raises: bool = False,
                 cancel_on_count: bool = False) -> None:
        self._capacity = capacity
        #: 配置上限。**替身要覆盖端口的全部方法面**——拒绝日志的
        #: `maxConcurrent` 字段读它，缺失时判据以 AttributeError 现形（同 A2A 侧替身同批补齐）。
        self._limit = capacity
        #: 计数读失败（模拟 Redis 瞬断）：诊断读必须隔离，不能碰已确定的 503。
        self._count_raises = count_raises
        #: 计数读时刻协程被取消（模拟断连/关停）：槽位仍必须释放。
        self._cancel_on_count = cancel_on_count
        self.calls: list[str] = []

    @property
    def max_concurrent_tasks(self) -> int:
        return self._limit

    async def current_count(self) -> int:
        if self._cancel_on_count:
            raise asyncio.CancelledError()
        if self._count_raises:
            raise ConnectionError("redis mget failed")
        return self._limit - self._capacity

    async def try_acquire(self, task_id: str) -> Optional[str]:
        if self._capacity <= 0:
            self.calls.append(f"reject:{task_id}")
            return None
        self._capacity -= 1
        slot = f"slot:{task_id}"
        self.calls.append(f"acquire:{slot}")
        return slot

    async def release(self, acquired: str) -> None:
        self._capacity += 1
        self.calls.append(f"release:{acquired}")


# ── 独立复核 blocking/should_fix 回归 ──────────────────────────────────────
#
# 以下判据对应独立复核报告里的四条发现：
# - blocking：release 顺序竞态（correlation_id 复用同一个确定性槽位键）；
# - should_fix：`binding` 非 None 分支（真实 task_id 经 `begin_turn` 到达登记）
#   此前零覆盖，只测过退化分支；
# - should_fix：流式 `_release_after` 挂了 `active_task_query` 时的异常收尾
#   （客户端提前断连）此前零覆盖，只测过正常耗尽。


def test_streaming_release_path_releases_registration_on_abrupt_client_disconnect():
    """should_fix（测试覆盖缺口）：流式路径的 `_release_after`（只有
    `stream:true` 才会进入）挂了 `active_task_query` 时，此前只测过"流被
    正常耗尽"这一种收尾方式；客户端提前断连（`GeneratorExit`）这条路径
    零覆盖——而这正是复核报告里 blocking 竞态最可能首先在生产上暴露的场景。

    直接驱动 `_release_after` 包着的生成器并 `aclose()` 它，不经完整 HTTP
    往返——`test_client_disconnect_settlement.py` 已确立这个手法比信
    "TestClient 会正确传播断连"更可靠。
    """
    from agent_runtime.adapters.inbound.rest.router import _release_after

    admission = _FakeAdmission(capacity=1)
    tracker = RedisTaskQuotaTracker(ConformingCache(), max_concurrent_tasks=5)
    acquired = asyncio.run(admission.try_acquire("conv-abrupt"))
    asyncio.run(
        tracker.on_task_working(acquired, task_id="task-abrupt", conversation_id="conv-abrupt")
    )

    async def _never_ending_frames():
        yield "data: first\n\n"
        await asyncio.sleep(3600)  # 客户端在此期间断开
        yield "data: 不该走到这里\n\n"  # pragma: no cover

    async def _go():
        gen = _release_after(_never_ending_frames(), admission, acquired, tracker)
        await gen.__anext__()
        await gen.aclose()

    asyncio.run(_go())

    assert admission.calls[-1] == f"release:{acquired}"
    after = asyncio.run(tracker.snapshot())
    assert after.current_active_tasks == 0
    assert after.tasks == []
