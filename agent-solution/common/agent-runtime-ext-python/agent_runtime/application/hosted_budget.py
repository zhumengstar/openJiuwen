# coding: utf-8

"""进程级远端委派预算（Feat-Func-037b §4.7.2，application 层）。

托管下每个实例各有一个批次执行器。现行执行器在构造时各建一个并发信号量，
N 个实例就是 N 倍上限——上游的 `RemoteInvocationDispatcher` 是进程一份
（「Process-wide remote invocation permits and FIFO queue」），由自动装配建一个、
所有协调器共用。本模块是它的 Python 对等物：运行许可、等待队列、排队超时、
按属主撤销，全进程一份。

## 与批次执行器的分工

批次状态、成员、影子任务、认领仍归各实例的执行器（§4.7.2 第④条）；预算只接管
四样——运行许可（信号量）、在途计数、队列上限、排队超时。执行器不传预算时一切
沿旧（私有字段与 `_in_flight` 保持可读），传预算时这些读写改经预算对象。

## 三级判定（§4.7.2 状态表）

| 状态 | 事件 | 结果 |
|---|---|---|
| 有空许可 | `acquire` | 立即返回，占一个许可 |
| 无空许可、队列未满 | `acquire` | 入队（先进先出），队项携带属主 |
| 队列已满 | `acquire` | 抛 `RemoteBudgetQueueFull`（调用方以
  `REMOTE_OVERLOADED`／`Remote invocation queue is full` 结算该成员） |
| 入队后超时 | 到期 | 抛 `RemoteBudgetQueueWaitTimedOut`（`REMOTE_OVERLOADED`／
  `Remote invocation queue wait timed out`，在所属实例内结算） |
| 实例停止 | `cancel_owner` | 该属主的排队项抛 `RemoteBudgetOwnerCancelled`
  （`REMOTE_CANCELLED`／`Hosted agent is stopping`）；运行中项不撤销 |

许可的**恰好释放一次**由调用方保证（「从运行集合移除成功才释放」，批次执行器
的在途登记同形）；预算层只做移交与计数。

## 为什么在 application

预算是进程内的异步协调，不碰外部世界——与 `RemoteBatchAdmission` 同一条分层线
（总体设计 §3.2「application 只留不碰 I/O 的规则」）。
"""

from __future__ import annotations

import asyncio
import time
from collections import deque
from dataclasses import dataclass
from typing import Deque, Optional

from agent_runtime.domain.remote.delegation import (
    OVERLOADED_QUEUE_FULL_MESSAGE,
    OVERLOADED_QUEUE_TIMEOUT_MESSAGE,
)

#: 实例停止时排队项的结算文案（Feat-Func-037b §4.7.2 状态表末行）。
OWNER_STOPPING_MESSAGE = "Hosted agent is stopping"

#: 排队项 future 的取消结算标记（与「移交成功」的 `None` 结果区分）。
_CANCELLED = object()
#: 移交时发现已超过排队期限的结算标记（`acquire` 端据此抛排队超时）。
_EXPIRED = object()


class RemoteBudgetQueueFull(Exception):
    """队列已满：在途（运行中加排队中）达到「并发预算 + 队列上限」。

    调用方以 `REMOTE_OVERLOADED`／`Remote invocation queue is full` 结算该成员
    （照上游 `RemoteInvocationDispatcher.submit` 的第三级）。
    """

    def __init__(self) -> None:
        super().__init__(OVERLOADED_QUEUE_FULL_MESSAGE)


class RemoteBudgetQueueWaitTimedOut(Exception):
    """排队等待超时：入队后排队超时还没轮到发起。

    调用方以 `REMOTE_OVERLOADED`／`Remote invocation queue wait timed out` 结算
    （**不是超时类别**：远端从没收到请求，`REMOTE_TIMEOUT` 指远端调用本身太慢）。
    """

    def __init__(self) -> None:
        super().__init__(OVERLOADED_QUEUE_TIMEOUT_MESSAGE)


class RemoteBudgetOwnerCancelled(Exception):
    """排队期间属主被 `cancel_owner` 撤销（实例停止）。

    调用方以 `REMOTE_CANCELLED`／`Hosted agent is stopping` 结算该成员，
    在所属实例内。
    """

    def __init__(self) -> None:
        super().__init__(OWNER_STOPPING_MESSAGE)


@dataclass(eq=False)
class _QueueItem:
    """排队项：属主与完成回调（future）。`dead` 标记摘除（超时、任务撤销、移交后）。"""

    #: 属主 = 实例注册 ID（`spec.agent_id`，登记时经 `is_valid_agent_id` 校验）。
    #: 以前标注为裸 `Any`，把「这是一个注册 ID 字符串」这条事实擦掉了——内层
    #: 用 `Any` 抹掉依赖边，读码的人无从知道该传什么、也无从知道它必须可哈希
    #: （它同时是 `_waiters` 的键）。
    owner: str
    future: "asyncio.Future[object]"
    #: 排队截止时刻（单调时钟 `time.monotonic()`）：移交许可时复查，超期的不发起
    #: （照上游 `nextDispatch`）。用 `time.monotonic()` 而非 `loop.time()`：后者要求
    #: 有 running loop，而复查发生在 `release()` 里，`release()` 允许被同步上下文调用
    #: （`asyncio.BaseEventLoop.time()` 本身也返回 `time.monotonic()`，同一基准）。
    deadline: float = 0.0
    dead: bool = False


class SharedRemoteBudget:
    """进程唯一的远端委派预算（§2.3.2 签名表）。

    三个参数取 `a2a.remote-invocation`（`RemoteInvocationConfig`）：
    运行许可默认 16、等待队列上限默认 256、排队超时默认 30 秒。
    校验沿用执行器现行规则（≤0／负数／非正即拒收），装配期失败优于运行期静默。
    """

    def __init__(
        self,
        max_concurrency: int,
        max_queue_size: int,
        queue_timeout_s: float,
    ) -> None:
        if max_concurrency <= 0:
            raise ValueError(
                f"并发预算必须为正数，实得 {max_concurrency}（照上游 createDispatcher 同此）"
            )
        if max_queue_size < 0:
            raise ValueError(f"队列上限不能为负数，实得 {max_queue_size}（0 表示不排队）")
        if not queue_timeout_s > 0:
            raise ValueError(f"排队等待超时必须为正数，实得 {queue_timeout_s}")
        self._max_concurrency = int(max_concurrency)
        self._queue_limit = int(max_queue_size)
        self._queue_timeout_s = float(queue_timeout_s)
        #: 运行中持有的许可数（排队中的不计——队列深度单独计）。
        self._held = 0
        #: 等待队列，先进先出。
        self._queue: Deque[_QueueItem] = deque()
        #: 属主 → 其排队项集合（`cancel_owner` 的撤销面）。
        self._waiters: dict[str, set[_QueueItem]] = {}
        #: 已停止的属主（照上游 `RemoteInvocationDispatcher.stoppedOwners`）：其后的获取一律按取消结算。
        self._stopped_owners: set[str] = set()

    # ── 只读面（执行器经这些读共享计数与参数）─────────────────────

    @property
    def max_concurrency(self) -> int:
        return self._max_concurrency

    @property
    def max_queue_size(self) -> int:
        return self._queue_limit

    @property
    def queue_timeout_s(self) -> float:
        return self._queue_timeout_s

    @property
    def in_flight(self) -> int:
        """在途数 = 运行中 + 排队中（上游 `running.size() + queue.size()`）。"""
        return self._held + len(self._queue)

    # ── 获取 ──────────────────────────────────────────────────────

    async def acquire(self, owner: str) -> None:
        """取得一个运行许可；队列为空档立即返回，否则入队等待。

        参数 owner：所属实例（注册 ID）；排队项与撤销按它登记。

        三级判定同步完成（判定与入队之间没有 `await`，同事件循环内并发调用
        不会同时看到同一个在途数——与执行器现行准入同形）：

        1. 有空许可 → 占一个许可，立即返回；
        2. 无空许可、队列未满 → 入队，等待移交或排队超时；
        3. 队列已满 → 抛 `RemoteBudgetQueueFull`。

        等待中：属主被 `cancel_owner` 撤销 → 抛 `RemoteBudgetOwnerCancelled`；
        排队超时 → 抛 `RemoteBudgetQueueWaitTimedOut`（该成员从队列摘出，
        不再在途）；等待任务自身被撤销 → 摘除后照常上抛
        （若许可恰好已移交到本项则先归还，不泄一个许可）。
        """
        # **已停止的属主不再发起新的远端调用**（照上游 `submit` 检查 `stoppedOwners`；C31）。
        if owner in self._stopped_owners:
            raise RemoteBudgetOwnerCancelled()
        if self._held < self._max_concurrency:
            self._held += 1
            return
        if self.in_flight >= self._max_concurrency + self._queue_limit:
            raise RemoteBudgetQueueFull()
        loop = asyncio.get_running_loop()
        future: asyncio.Future[object] = loop.create_future()
        item = _QueueItem(owner, future, deadline=time.monotonic() + self._queue_timeout_s)
        self._queue.append(item)
        self._waiters.setdefault(owner, set()).add(item)
        try:
            # **不用 `asyncio.wait_for`**：3.11 起它在「内层 future 已完成」分支走
            # `if fut.done(): return fut.result()`，把 CancelledError 当成正常返回——
            # 等待者恰好被移交的一瞬间被撤销时，取消语义被整体吞掉：下面的
            # `except CancelledError` 永不进入，已交出的许可漏在在途数里，
            # 调用方还把取消当成功继续发起远端调用。`asyncio.wait` 只等完成、
            # 不解释取消，任务被撤销时原样上抛（超时由返回值里的 done 集合判定）。
            await asyncio.wait({future}, timeout=self._queue_timeout_s)
        except asyncio.CancelledError:
            # 等待任务被撤销（宿主撤销批次）：若许可恰好已移交到本项（future 被置为
            # 移交结果 None）而任务没接住，许可就漏了——先归还。
            # **只认真正的移交**：超期（`_EXPIRED`）与属主撤销（`_CANCELLED`）都没交出许可，
            # 超期时 `release` 已把持有数减掉，这里再还一次持有数就到 -1，容量被突破（清单核查 B-01；
            # 照上游 `RemoteInvocationDispatcher` 只在运行集合移除成功时才归还）。
            if future.done() and not future.cancelled() and future.result() is None:
                self.release()
            raise
        finally:
            self._drop(item)
        if not future.done():
            # 排队超时：从队列摘出（上游 `expireQueued`），不再在途；许可从未交出，无需归还。
            raise RemoteBudgetQueueWaitTimedOut()
        if future.result() is _CANCELLED:
            raise RemoteBudgetOwnerCancelled()
        if future.result() is _EXPIRED:
            raise RemoteBudgetQueueWaitTimedOut()
        # 移交到手之后、真正发起之前复查属主是否已停止（照上游 `prepareStart`）：已停止就把许可还回去。
        if owner in self._stopped_owners:
            self.release()
            raise RemoteBudgetOwnerCancelled()

    # ── 归还与撤销 ────────────────────────────────────────────────

    def release(self) -> None:
        """归还一个许可：有存活排队项则移交给它（先进先出），否则运行数减一。

        **每持有一个许可恰好调用一次**——「从运行集合移除成功才释放」的纪律在
        调用方（批次执行器的在途登记）；本方法不做去重。移交时运行数不变
        （自己交出的就是对方接走的）。
        """
        now = time.monotonic() if self._queue else 0.0
        while self._queue:
            item = self._queue[0]
            if item.dead or item.future.done():
                self._queue.popleft()
                continue
            self._queue.popleft()
            # **移交前复查排队期限**（照上游 `nextDispatch`：排队超期即 `failExpired`；C31）：事件循环
            # 延迟时超时回调可能还没跑，已经超期的成员不得因此真正发起。
            if item.deadline and now > item.deadline:
                item.future.set_result(_EXPIRED)
                continue
            item.future.set_result(None)
            return
        self._held -= 1

    def cancel_owner(self, owner: str) -> None:
        """撤销属主的排队项（实例停止）：以取消结算，运行中项不撤销。

        被撤销的排队项在 `acquire` 端抛 `RemoteBudgetOwnerCancelled`，由调用方
        在所属实例内以 `REMOTE_CANCELLED`／`Hosted agent is stopping` 结算。
        重复调用或无排队项时为空操作（幂等）。
        """
        self._stopped_owners.add(owner)
        items: Optional[set[_QueueItem]] = self._waiters.pop(owner, None)
        if not items:
            return
        for item in items:
            if not item.future.done():
                item.future.set_result(_CANCELLED)
            # **同步摘出队列**（C31）：等 `acquire` 那端的 `finally` 再摘，中间这段排队容量仍被
            # 占着，别的属主会被误判为队列已满（照上游 `cancelOwner` 同步归还排队容量）。
            item.dead = True
            if item in self._queue:
                self._queue.remove(item)

    # ── 内部 ─────────────────────────────────────────────────────

    def _drop(self, item: _QueueItem) -> None:
        """把一项从队列与属主登记里摘除（幂等）。"""
        item.dead = True
        self._waiters.get(item.owner, set()).discard(item)
        if item in self._queue:
            self._queue.remove(item)


__all__ = [
    "OWNER_STOPPING_MESSAGE",
    "RemoteBudgetOwnerCancelled",
    "RemoteBudgetQueueFull",
    "RemoteBudgetQueueWaitTimedOut",
    "SharedRemoteBudget",
]
