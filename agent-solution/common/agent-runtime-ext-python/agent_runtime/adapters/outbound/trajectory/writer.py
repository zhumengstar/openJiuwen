# coding: utf-8

"""AsyncTrajectoryWriter：执行树/审计记录的异步批量刷写（DFX-001 批二）。

## 它防什么

执行树采集与审计收集发生在**执行线程**上（TaskStore save 的同步路径、rail 回调）。
Redis 写是网络往返——让执行线程等它，等于把存储延迟塞进了 Agent 的响应路径。
故写入经内存队列解耦：生产方只入队，单后台任务批量刷写。

## 背压语义（写死，不可配错）

- 队列满 → **丢弃新记录并 WARN 计数**，绝不阻塞执行线程
  （version-scope 5.1.6：上报积压时丢弃轨迹而非阻塞 Agent 执行）；
- 关闭状态下无队列、无后台任务（默认关闭的零开销）；
- 停机时先刷空再退出（挂 `shutdown_hooks`）；
- 任何单条刷写失败只记 WARN 继续下一条——一条坏记录不拖垮整个队列。
"""
from __future__ import annotations

import asyncio
import logging
from typing import Any, Awaitable, Callable, Optional

_logger = logging.getLogger(__name__)

#: 队列元素：无参协程工厂（产出 awaitable）。
_Op = Callable[[], Awaitable[Any]]


class AsyncTrajectoryWriter:
    """内存队列 + 单后台任务的异步刷写器。

    参数 store：实现 `TrajectoryStore` 端口的存储件（刷写的真实落点）。
    参数 queue_capacity：背压上限（满则丢弃并 WARN）。
    参数 flush_interval_ms：批量刷写间隔。
    """

    def __init__(self, store: Any, *, queue_capacity: int = 10000, flush_interval_ms: int = 1000) -> None:
        self._store = store
        self._queue: asyncio.Queue = asyncio.Queue(maxsize=max(1, queue_capacity))
        self._flush_interval = max(50, flush_interval_ms) / 1000.0
        self._task: Optional[asyncio.Task] = None
        self._dropped = 0
        self._closed = False

    # ── 生命周期 ──
    def start(self) -> None:
        """启动后台刷写任务（幂等）。"""
        if self._task is None or self._task.done():
            self._closed = False
            self._task = asyncio.create_task(self._drain_loop(), name="trajectory-writer")

    async def stop(self) -> None:
        """停机收尾：停止接收新记录，由 worker 排空队列后自然退出。

        **排空只能由 worker 做**：stop 侧另开消费通道（get_nowait 抢队列）
        会与 worker 形成双消费者——`asyncio.Queue.put_nowait` 唤醒等待中的 getter
        时元素仍留在队列里，谁快谁拿；worker 被唤醒后发现队列已被抢空，
        `queue.get()` 以 QueueEmpty 把后台任务砸死；而无条件 `task.cancel()` 会把 worker 已取出、
        未写完的在途 op 掐死在半路——违背「停机先刷空」。

        故 stop 只置关闭标志、等有界期限；worker 见标志且队列空即返回。
        cancel 仅是超期兜底（wait_for 超时即代为取消）。沿革见台账 NAR-0431。
        """
        self._closed = True
        if self._task is None:
            return
        try:
            await asyncio.wait_for(self._task, timeout=15.0)
        except Exception:  # noqa: BLE001  ——超期（wait_for 已代为取消）或 worker 自身异常，停机路径只告警
            _logger.warning("轨迹写后台任务未能在限期排空退出（已兜底取消）", exc_info=True)
        self._task = None

    # ── 生产侧 ──
    def enqueue(self, op: _Op) -> bool:
        """入队一个写操作；队列满丢弃并 WARN 计数。返回是否入队成功。"""
        if self._closed:
            return False
        try:
            self._queue.put_nowait(op)
            return True
        except asyncio.QueueFull:
            self._dropped += 1
            if self._dropped == 1 or self._dropped % 100 == 0:
                _logger.warning("轨迹写队列已满，丢弃新记录（累计 %d 条）", self._dropped)
            return False

    @property
    def dropped_count(self) -> int:
        return self._dropped

    # ── 消费侧 ──
    async def _drain_loop(self) -> None:
        while True:
            # 关闭且队列已空 → 排空完成，自然退出（停机语义的全部内容）。
            if self._closed and self._queue.empty():
                return
            # **取消不是失败**：`queue.get()` 的 CancelledError 自然上抛（本循环
            # 没有任何 except 会捕到它）——不需要「except 重抛」层（G.ERR.13），
            # 吞掉它才会让上层的取消语义失效。
            # get 带间隔超时：空转时按刷写间隔醒来一次，重检关闭标志——
            # 停机期间队列若恰好是空的，worker 不靠外部唤醒也能自己看到标志。
            try:
                op = await asyncio.wait_for(self._queue.get(), timeout=self._flush_interval)
            except TimeoutError:
                continue  # 间隔唤醒：回循环顶重检关闭标志（轮询形态，非异常）
            await self._run_op(op)

    async def _run_op(self, op: _Op) -> None:
        try:
            await op()
        except Exception:  # noqa: BLE001  ——一条坏记录不拖垮整个队列
            _logger.warning("轨迹记录刷写失败（忽略本条）", exc_info=True)
