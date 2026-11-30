# coding: utf-8

"""总线投影的发布中继与修复扫描。

## 照上游三件

- `BusTaskProjectionCoordinator.project`：已发布即跳过；先落投影记录（`append`，同一事件标识只落一次），
  再交中继发布。
- `BusResponseRelay.attempt`：发布成功之后才 `markPublished`；失败按指数退避再试，
  发布或标记失败均重试整次发布，第 n 次失败后等 `initialBackoff × 2^(n-1)`，
  总次数到上限即停，投影留在「未发布」。
- `BusProjectionRepairer.repair` 与 `BusProjectionRepairScheduler`：定时取本租户未发布的投影交中继重发，
  再对已受理的 Task 按当前状态补投一次（`TaskStoreProjectionPostProcessor.repair`）。

**发布失败不让消费不确认**：上游 `submit` 在首次发布失败后照样返回「已交出」，消费确认；
重发是中继与修复扫描的事，不交给总线重投。

## 状态外置

「落过没有」「发过没有」都在投影记录端口里（进程内与 Redis 两版），本件只持有尚未到点的重试协程。
进程重启后那些协程随之消失，未发布的投影由修复扫描从记录里捡回来。沿革见台账 NAR-0484。
"""
from __future__ import annotations

import asyncio
import logging
from typing import Awaitable, Callable, Iterable, Optional, Set

from agent_runtime.domain.bus.projection import BusProjection
from agent_runtime.ports.bus import BusResponsePublisher, ProjectionStore

_logger = logging.getLogger(__name__)

#: 缺省参数，逐字照上游 `BusConsumerProperties.Tuning`：发布最多 5 次、首次退避 100 毫秒、修复间隔 5 秒，
#: 每轮修复最多取 100 条（`BusProjectionRepairScheduler.repair` 的 `repair(100)`）。
DEFAULT_MAX_ATTEMPTS = 5
DEFAULT_INITIAL_BACKOFF_S = 0.1
DEFAULT_REPAIR_INTERVAL_S = 5.0
REPAIR_BATCH = 100

#: 退避指数的上限（上游 `1L << Math.min(attempt - 1, 20)`）。
_MAX_BACKOFF_EXPONENT = 20

#: 关停时等已排重试跑完的上限（上游 `BusResponseRelay.close` 的 `awaitTermination(30, SECONDS)`）。
DEFAULT_DRAIN_S = 30.0


class BusResponseRelay:
    """投影发布中继：落记录、发布、失败按退避重试。"""

    def __init__(
        self,
        *,
        store: ProjectionStore,
        publisher: BusResponsePublisher,
        max_attempts: int = DEFAULT_MAX_ATTEMPTS,
        initial_backoff_s: float = DEFAULT_INITIAL_BACKOFF_S,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
    ) -> None:
        if max_attempts < 1 or initial_backoff_s <= 0:
            raise ValueError(f"中继参数须为正：次数={max_attempts} 退避={initial_backoff_s}")
        self._store = store
        self._publisher = publisher
        self._max_attempts = max_attempts
        self._initial_backoff_s = initial_backoff_s
        self._sleep = sleep
        #: 尚未到点的重试协程。**持有引用**：事件循环只弱引用任务，不持有会被回收而静默不跑。
        self._scheduled: Set["asyncio.Task[None]"] = set()
        #: 已关停：不再排新的重试（上游 `shutdown` 之后 `schedule` 被拒收）。
        self._closed = False

    async def project(self, projection: BusProjection) -> bool:
        """发一条投影：已发布或已落过记录返回 `False`，否则落记录、发布一次（失败排退避重试）、返回 `True`。

        上游 `BusTaskProjectionCoordinator.project` 加 `BusResponseRelay.submit`。落记录抛出的异常（记录存储不可用）
        原样抛给调用方，由调用方决定重投还是记日志。Redis 可能已落投影记录、只在次序写回时失败；
        这类部分成功的记录仍由修复扫描补发，后续追加从已落盘事实恢复顺序屏障。
        """
        if await self._store.is_published(projection.tenant_id, projection.event_id):
            return False
        if not await self._store.append(projection):
            return False
        await self._attempt(projection, 1)
        return True

    async def retry(self, projection: BusProjection) -> None:
        """重发一条已落记录的投影（修复扫描用），从第一次尝试算起。"""
        await self._attempt(projection, 1)

    async def aclose(self, drain_s: float = DEFAULT_DRAIN_S) -> None:
        """关停：此后不再排新的重试；已排的照上游跑完，至多等 `drain_s` 秒，到时仍未完的取消。

        上游 `close` 调 `scheduler.shutdown()` 再 `awaitTermination(30 秒)`：
        `ScheduledThreadPoolExecutor` 缺省在 `shutdown` 之后仍执行已排的延迟任务，而关停后
        再排的会被拒收。不直接取消未到点的重试：缺省无 Redis 的部署用进程内记录、重启即丢，
        取消后那些投影再也发不出去。关停之后首次发布失败的投影不排重试、记告警，
        投影留在记录里（Redis 版由下次启动的修复扫描捡回）。沿革见台账 NAR-0485。
        """
        self._closed = True
        tasks = list(self._scheduled)
        if not tasks:
            return
        _, late = await asyncio.wait(tasks, timeout=drain_s)
        for task in late:
            task.cancel()
        await asyncio.gather(*late, return_exceptions=True)

    async def _attempt(self, projection: BusProjection, attempt: int) -> None:
        """照 Java 把发布与标记作为一次尝试；标记失败可重发同一事件标识。

        修复扫描独立读取未标记记录，可能在退避到期前重发；不承诺物理发布仅一次。
        标记成功后，退避重试与修复扫描均跳过该事件。
        """
        try:
            if await self._store.is_published(projection.tenant_id, projection.event_id):
                return
            await self._publisher.publish(projection)
            await self._store.mark_published(projection.tenant_id, projection.event_id)
        except Exception:  # noqa: BLE001  发布或标记失败按退避重试，不牵连调用方（上游同）
            _logger.warning(
                "投影第 %s 次发布失败：事件=%s", attempt, projection.event_id, exc_info=True
            )
            if attempt < self._max_attempts:
                self._later(lambda: self._attempt(projection, attempt + 1), self._backoff(attempt), projection)

    def _backoff(self, attempt: int) -> float:
        return self._initial_backoff_s * (1 << min(attempt - 1, _MAX_BACKOFF_EXPONENT))

    def _later(self, step: Callable[[], Awaitable[None]], delay: float, projection: BusProjection) -> None:
        """隔 `delay` 秒再创建并等待下一步。已关停即拒收：投影留在记录里，记告警。"""
        if self._closed:
            _logger.warning("发布中继已关停，不再排重试：事件=%s（投影留在记录里待修复扫描）", projection.event_id)
            return
        task = asyncio.get_running_loop().create_task(self._run_later(step, delay))
        self._scheduled.add(task)
        task.add_done_callback(self._scheduled.discard)

    async def _run_later(self, step: Callable[[], Awaitable[None]], delay: float) -> None:
        await self._sleep(delay)
        await step()


class BusProjectionRepairer:
    """修复扫描一轮：重发本租户未发布的投影，再对已受理的 Task 补投当前状态。"""

    def __init__(
        self,
        *,
        store: ProjectionStore,
        relay: BusResponseRelay,
        tenants: Callable[[], Iterable[str]],
        repair_task_states: Optional[Callable[[str, int], Awaitable[int]]] = None,
    ) -> None:
        """参数 tenants：本轮扫哪些租户，装配时即配置的那一个（上游按配置的租户扫）。"""
        self._store = store
        self._relay = relay
        self._tenants = tenants
        self._repair_task_states = repair_task_states

    async def repair(self, limit: int = REPAIR_BATCH) -> int:
        """跑一轮，返回重发的投影条数（上游 `BusProjectionRepairer.repair`，逐租户）。"""
        if limit <= 0:
            raise ValueError(f"每轮条数须为正数，实为 {limit}")
        repaired = 0
        for tenant_id in list(self._tenants()):
            pending = await self._store.pending(tenant_id, limit)
            for projection in pending:
                await self._relay.retry(projection)
            if self._repair_task_states is not None:
                await self._repair_task_states(tenant_id, limit)
            repaired += len(pending)
        return repaired
