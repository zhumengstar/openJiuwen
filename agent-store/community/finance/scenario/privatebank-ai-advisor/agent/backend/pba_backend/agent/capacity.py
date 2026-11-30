# -*- coding: utf-8 -*-
"""并发/速率/队列容量守卫（REQ-0076，规格 §15.6，M2 本地机制）。

- 每租户/用户并发、创建速率、队列深度上限；超限背压（429 + retry_after）。
- 不能无限创建子任务：超并发上限直接拒绝（背压），不是无限排队。
- 内存计数器仅是限流加速；权威事实在 DB（任务状态/幂等键），进程重启后从 DB 重建占用。
- 演示默认值非银行 SLO；真实硬件/模型模式基准（P50/P95/P99）属 M4 容量协议，不冒充。
"""
from __future__ import annotations

import threading
import time
from collections import defaultdict, deque

from pydantic import BaseModel, Field

CAPACITY_SCHEMA_VERSION = "pba-capacity-1"

# 演示默认（可配置；非银行 SLO，规格 §15.6"待确认的测试负载建议"）
DEFAULT_MAX_CONCURRENT_TASKS = 10      # 每租户同时运行中任务
DEFAULT_MAX_TASKS_PER_MINUTE = 20      # 每用户每分钟创建数
DEFAULT_MAX_QUEUE_DEPTH = 50           # 每租户待运行队列深度
RETRY_AFTER_S = 5


class CapacityConfig(BaseModel):
    max_concurrent_tasks: int = Field(default=DEFAULT_MAX_CONCURRENT_TASKS, ge=1)
    max_tasks_per_minute: int = Field(default=DEFAULT_MAX_TASKS_PER_MINUTE, ge=1)
    max_queue_depth: int = Field(default=DEFAULT_MAX_QUEUE_DEPTH, ge=1)
    schema_version: str = CAPACITY_SCHEMA_VERSION


class BackpressureError(Exception):
    """背压拒绝（携带占用快照与建议等待）。"""

    def __init__(self, message: str, *, retry_after_s: int, current: dict[str, int]):
        super().__init__(message)
        self.retry_after_s = retry_after_s
        self.current = current


class CapacityGuard:
    """线程安全容量守卫：并发占用 / 滑动窗口速率 / 队列深度。

    - occupy/release 由任务生命周期调用（创建时 occupy，进入终态时 release）
    - authoritative=False：内存计数仅加速；重启后需从 DB 重建（rebuild_from_db）
    - FEAT-20261027-47（R32/CAPACITY-ANSWER-ACCOUNTING）：额度按 task_id
      登记集合绑定——同一任务在同一生命周期只持有一个额度（enqueue 幂等、
      release 幂等），tenant 计数由登记集派生，不独立累加。等待/答复/续接
      不重复占位，取消/失败/成功只释放自己持有的额度，不双重释放。
    """

    def __init__(self, config: CapacityConfig | None = None):
        self.config = config or CapacityConfig()
        self._lock = threading.Lock()
        self._running: dict[str, int] = defaultdict(int)  # tenant -> 运行中（派生）
        self._queued: dict[str, int] = defaultdict(int)  # tenant -> 排队（派生）
        self._task_state: dict[str, tuple[str, str]] = {}  # key -> (tenant_id, "queued"|"running")
        self._released_keys: set[str] = set()  # release 幂等标记（防重复兼容递减）
        self._created_window: dict[str, deque] = defaultdict(deque)  # user -> timestamps

    def _recount(self, tenant_id: str) -> None:
        """由登记集重算各租户计数（调用方持有锁；登记含租户归属，不串扰）。"""
        running: dict[str, int] = defaultdict(int)
        queued: dict[str, int] = defaultdict(int)
        for tenant, state in self._task_state.values():
            if state == "running":
                running[tenant] += 1
            elif state == "queued":
                queued[tenant] += 1
        for t in list(self._running):
            self._running[t] = running.get(t, 0)
        for t in list(self._queued):
            self._queued[t] = queued.get(t, 0)
        self._running[tenant_id] = running.get(tenant_id, 0)
        self._queued[tenant_id] = queued.get(tenant_id, 0)

    # ---------- 创建准入（三限齐查） ----------

    def admit(self, tenant_id: str, username: str) -> None:
        """创建任务准入：并发/队列/速率任一超限 → BackpressureError。"""
        now = time.monotonic()
        with self._lock:
            running = self._running[tenant_id]
            queued = self._queued[tenant_id]
            if running + queued >= self.config.max_concurrent_tasks:
                raise BackpressureError(
                    f"并发上限 {self.config.max_concurrent_tasks} 已满（运行中 {running} + 排队 {queued}），拒绝创建（背压，不无限排队）",
                    retry_after_s=RETRY_AFTER_S,
                    current={
                        "running_tasks": running,
                        "queued_tasks": queued,
                        "limit": self.config.max_concurrent_tasks},
                )
            if queued >= self.config.max_queue_depth:
                raise BackpressureError(
                    f"队列深度 {queued} 已达上限 {self.config.max_queue_depth}",
                    retry_after_s=RETRY_AFTER_S,
                    current={"queued_tasks": queued, "limit": self.config.max_queue_depth},
                )
            window = self._created_window[username]
            while window and now - window[0] >= 60.0:
                window.popleft()
            if len(window) >= self.config.max_tasks_per_minute:
                raise BackpressureError(
                    f"创建速率超限：{self.config.max_tasks_per_minute}/分钟（用户 {username}）",
                    retry_after_s=RETRY_AFTER_S,
                    current={"created_last_minute": len(window), "limit": self.config.max_tasks_per_minute},
                )
            window.append(now)

    # ---------- 生命周期（R32/CAPACITY-ANSWER-ACCOUNTING：按 task 绑定单额度） ----------

    def occupy(self, tenant_id: str, task_id: str = "") -> None:
        """运行占位：有 task_id 幂等登记（迁移到 running，不重复计数）。"""
        with self._lock:
            self._task_state[task_id or self._anon_key(tenant_id)] = (tenant_id, "running")
            self._recount(tenant_id)

    def enqueue(self, tenant_id: str, task_id: str = "") -> None:
        """排队占位：同一 task_id 重复 enqueue 只持一个额度（幂等）。

        已处于 running 的任务（如答复续接）不降级回 queued——运行中任务
        的答复续接不重新排队，额度由 running 登记继续持有。
        """
        with self._lock:
            key = task_id or self._anon_key(tenant_id)
            current = self._task_state.get(key)
            if current is None:
                self._task_state[key] = (tenant_id, "queued")
                self._released_keys.discard(key)  # 重新占位清幂等标记
            else:
                tenant, state = current
                if state != "running":
                    self._task_state[key] = (tenant, "queued")
            self._recount(tenant_id)

    def release(self, tenant_id: str, task_id: str = "") -> None:
        """终态释放：只释放该任务自己持有的额度；无 task_id 走匿名槽位。

        幂等：同 key 重复释放第一次已 pop，第二次不得走兼容递减路径误减
        其他任务的计数（R32/CAPACITY-ANSWER-ACCOUNTING 反例合同）。
        """
        with self._lock:
            key = task_id or self._anon_key(tenant_id)
            if key in self._task_state:
                self._task_state.pop(key, None)
                self._released_keys.add(key)  # 幂等标记：重复释放不再走兼容递减
                self._recount(tenant_id)
                return
            # 兼容路径：key 不在登记集 → 曾被释放过（幂等，不动计数）
            if key in self._released_keys:
                return
            # 从未登记（如直调 occupy 后状态丢失）→ 按计数递减一次并留幂等标记
            if self._queued[tenant_id] > 0:
                self._queued[tenant_id] -= 1
            elif self._running[tenant_id] > 0:
                self._running[tenant_id] -= 1
            self._released_keys.add(key)

    @staticmethod
    def _anon_key(tenant_id: str) -> str:
        """匿名槽位（每租户一个）：兼容无 task_id 的旧调用/直调场景。"""
        return f"_anon_{tenant_id}"

    # ---------- 观测（只读） ----------

    def snapshot(self, tenant_id: str, username: str | None = None) -> dict:
        now = time.monotonic()
        with self._lock:
            window = self._created_window[username] if username else deque()
            recent = sum(1 for t in window if now - t < 60.0) if username else 0
            return {
                "schema_version": CAPACITY_SCHEMA_VERSION,
                "tenant_id": tenant_id,
                "limits": {
                    "max_concurrent_tasks": self.config.max_concurrent_tasks,
                    "max_tasks_per_minute": self.config.max_tasks_per_minute,
                    "max_queue_depth": self.config.max_queue_depth,
                },
                "current": {
                    "running_tasks": self._running[tenant_id],
                    "queued_tasks": self._queued[tenant_id],
                    "created_last_minute": recent,
                },
                "authoritative": False,  # 内存计数仅加速，权威事实在 DB
                "note": "演示容量守卫（mock 容量标签）；真实硬件/模型模式 P50/P95/P99 基准属 M4 容量协议，不冒充",
            }

    def rebuild_from_db(
        self,
        tenant_id: str,
        running_states: list[str],
        queued_states: list[str],
        counts: dict[str, int],
        running_task_ids: list[str] | None = None,
        queued_task_ids: list[str] | None = None,
    ) -> None:
        """进程重启后从 DB 重建占用（REQ-0067：内存缓存不是持久事实）。

        R32/CAPACITY-ANSWER-ACCOUNTING：重建即登记（与 enqueue 同一守恒口径，
        计数由登记集派生，重启后 per-task 增量维护不再泄漏）。

        R33/CAPACITY-COLD-REBUILD：按真实 task_id 登记（不再用匿名占位键）——
        重启后各任务终态（完成/取消/答复续接）按 task_id 幂等释放，
        只释放自己持有的额度，不残留 `_rebuild_*` 匿名旧占位、不误减
        其他任务计数。counts 兼容旧调用（仅计数量无 ID 清单时仍归一为
        匿名槽位，但生产路径（app.py 启动重建）一律传真实 task_id 清单）。
        """
        with self._lock:
            # 丢弃旧登记（重启=全新内存态），仅保留其他租户已重建的登记
            rebuild_prefix = f"_rebuild_{tenant_id}_"
            anon_key = self._anon_key(tenant_id)
            self._task_state = {
                k: v for k, v in self._task_state.items()
                if not k.startswith(rebuild_prefix) and k != anon_key
            }
            self._released_keys = {
                k for k in self._released_keys if not k.startswith(rebuild_prefix) and k != anon_key
            }
            # R33：真实 task_id 登记（running/queued 两类）——幂等去重，
            # 同一 task_id 跨 running/queued 清单只保留首个类别。
            seen: set[str] = set()
            for tid in running_task_ids or []:
                if tid and tid not in seen:
                    seen.add(tid)
                    self._task_state[tid] = (tenant_id, "running")
            for tid in queued_task_ids or []:
                if tid and tid not in seen:
                    seen.add(tid)
                    self._task_state[tid] = (tenant_id, "queued")
            # 兼容路径：无 task_id 清单的旧调用按 counts 重建匿名槽位
            if not seen:
                for i in range(counts.get("running", 0)):
                    self._task_state[f"_rebuild_{tenant_id}_running_{i}"] = (tenant_id, "running")
                for i in range(counts.get("queued", 0)):
                    self._task_state[f"_rebuild_{tenant_id}_queued_{i}"] = (tenant_id, "queued")
            self._recount(tenant_id)


# 进程级单例（演示单节点；多 worker 部署属 M4，见 docs/operations/multi-worker.md）
_guard: CapacityGuard | None = None


def get_capacity_guard() -> CapacityGuard:
    global _guard
    if _guard is None:
        _guard = CapacityGuard()
    return _guard


def reset_capacity_guard_for_tests() -> CapacityGuard:
    """测试隔离：换新守卫，清空跨测试累积的滑动窗口（单测内存态，不影响生产路径）。"""
    global _guard
    _guard = CapacityGuard()
    return _guard
