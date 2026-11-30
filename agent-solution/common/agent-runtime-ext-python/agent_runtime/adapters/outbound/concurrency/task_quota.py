# coding: utf-8

"""活跃任务跟踪器（Feat-DFX-002b 活跃任务查询）：`RedisTaskQuotaTracker` 实现 `ActiveTaskTracker`。

照 Java 把「准入计数」（`TaskAdmissionControl`）与「活跃任务跟踪」（`TaskQuotaTracker`）
分成两个组件；Redis 键前缀也分开（`ACTIVE_TASK_KEY_PREFIX`、`SLOT_KEY_PREFIX`），
按前缀枚举活跃任务时不会扫到槽位占用键。

`correlation_id` 由调用方给，有两类：准入闸的占用凭据（槽位键会复用，不天然唯一），
或准入闸缺席时现场生成的 `uuid4`。前一类的登记与解除不交叉，靠调用方在全部释放点固定
「先解除登记、再释放槽位」的顺序；本类只如实登记与解除。

登记条目带 TTL，默认复用 `DEFAULT_SLOT_TTL_S`：占用者崩溃时登记不应永久留着，
其上界与槽位 TTL 是同一件事。沿革见台账 NAR-0280。
"""
from __future__ import annotations

import json
import logging
from datetime import datetime, timezone
from typing import Optional

from agent_runtime.adapters.outbound.concurrency.task_admission import DEFAULT_SLOT_TTL_S
from agent_runtime.application.task_admission import ACTIVE_TASK_KEY_PREFIX, active_task_key
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.task_admission import (
    ActiveTaskInfo,
    ActiveTaskTracker,
    ConcurrencyLoadSnapshot,
    TaskAdmissionGate,
)

_logger = logging.getLogger(__name__)

#: 登记条目落盘的字段名。**与 `ActiveTaskInfo.to_dict()` 的对外键名逐字一致**——
#: 内部落盘形态与对外响应形态用同一套 camelCase 名字，省一次心智翻译；
#: 这不是"响应契约渗进了存储层"，落盘格式仍完全由本模块自己定义与解释，
#: 只是选了一个碰巧与对外契约相同的记法。
_FIELD_TASK_ID = "taskId"
_FIELD_CONVERSATION_ID = "conversationId"
_FIELD_STATUS = "status"
_FIELD_STARTED_AT = "startedAt"

#: 未显式指定 `status` 时的默认值，与 `on_task_working` 签名的默认值一致。
DEFAULT_TASK_STATUS = "RUNNING"


class RedisTaskQuotaTracker:
    """活跃任务跟踪器的 Redis 实现（`ActiveTaskTracker` 端口）。

    `max_concurrent_tasks` 是并发上限的原样透传值（-1 表示不限制），构造时存下，
    `snapshot()` 原样拼进返回值；它不影响登记，`on_task_working` 对任何取值都写入。

    登记只取决于本类是否被注入，与准入闸是否存在无关：准入闸缺席或不限制时，接入点
    （`build_rest_router`、`_admission_middleware_dispatch`）现场生成 `uuid4` 作
    correlation_id 照常登记与解除，所以 `max-concurrent-tasks=-1` 时
    `currentActiveTasks` 仍返回实际数（权威契约）。沿革见台账 NAR-0281。
    """

    def __init__(
        self, redis: RuntimeRedisClient, *, max_concurrent_tasks: int,
        entry_ttl_s: int = DEFAULT_SLOT_TTL_S,
        admission: Optional[TaskAdmissionGate] = None,
    ) -> None:
        self._redis = redis
        self._max_concurrent_tasks = max_concurrent_tasks
        self._entry_ttl_s = entry_ttl_s
        #: 准入闸——`snapshot()` 的 `currentActiveTasks` 从它取权威计数（详设 §2.3）。
        #: 为 `None` 只在"未配置准入闸或配成不限制"时出现，那时没有额度可数，
        #: 回落到登记条数是唯一可能的取数源，且该形态下不存在容量误导。
        self._admission = admission

    async def on_task_working(
        self, correlation_id: str, *, task_id: str, conversation_id: str,
        status: str = DEFAULT_TASK_STATUS,
    ) -> None:
        """写入/覆盖一条活跃任务登记。

        `correlation_id` 只当 Redis 键的后缀用，**不写进登记内容**——它是调用方
        持有的占用凭据（准入闸给出的槽位键/诊断标记），或调用方现场生成的
        `uuid4`（准入闸未配置/配置为不限制时的兜底值，见模块文档「登记的两类
        correlation_id 来源」），与响应契约的字段无关，登记内容只含响应契约
        要求的四个字段。用 `set`（覆盖式登记）而非 `setnx`：这里是"登记/更新"
        语义，不是"一次性领取"，同一个 `correlation_id` 上后一次调用应当覆盖
        前一次的内容（例如状态从 `WORKING` 变为 `INPUT_REQUIRED`）。
        """
        payload = {
            _FIELD_TASK_ID: task_id,
            _FIELD_CONVERSATION_ID: conversation_id,
            _FIELD_STATUS: status,
            _FIELD_STARTED_AT: datetime.now(timezone.utc).isoformat(),
        }
        await self._redis.set(
            active_task_key(correlation_id),
            json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            ttl_s=self._entry_ttl_s,
        )

    async def on_task_released(self, correlation_id: str) -> None:
        """删除一条活跃任务登记。

        **幂等**——重复释放同一个 `correlation_id` 只是多一次 `delete`，不产生
        副作用、不报错，理由同 `RedisTaskAdmission.release`：多条收尾路径
        （任务终态/`INPUT_REQUIRED`/异常）都可能触发释放，不该要求调用方自己去重。
        """
        await self._redis.delete(active_task_key(correlation_id))

    async def snapshot(self) -> ConcurrencyLoadSnapshot:
        """枚举全部活跃任务登记，拼成响应契约要求的完整快照。

        **损坏/不可解析的条目直接跳过，不抛异常**——一条坏数据不该拖垮整个查询。
        这是仓库既有的容错风格（`agent_runtime/domain/remote/delegation.py` 的
        `BatchMemberEntry.from_dict`：形状不符即返回 `None`，调用方过滤掉
        `None`，不让一条读不懂的条目让整次列举失败）。
        """
        raw_keys = [key async for key in self._redis.scan(f"{ACTIVE_TASK_KEY_PREFIX}*")]
        keys = [k.decode("utf-8") if isinstance(k, (bytes, bytearray)) else k for k in raw_keys]
        tasks: list[ActiveTaskInfo] = []
        if keys:
            values = await self._redis.mget(keys)
            for key, raw in zip(keys, values, strict=True):
                info = _parse_entry(raw)
                if info is None:
                    if raw is not None:
                        _logger.warning("活跃任务登记条目无法解析，已跳过：%s", key)
                    continue
                tasks.append(info)
        return ConcurrencyLoadSnapshot(
            max_concurrent_tasks=self._max_concurrent_tasks,
            current_active_tasks=await self._current_active_tasks(len(tasks)),
            tasks=tasks,
        )

    async def _current_active_tasks(self, listed: int) -> int:
        """活跃任务数：**优先取准入闸的权威计数**，而不是上面列举到的条数。

        两者在故障态下会分叉，且分叉方向危险：`snapshot()` 会**跳过解析不了的
        登记条目**（那个容错要保留，一条坏数据不该拖垮整次查询），于是坏条目
        让列举结果变短，而它对应的准入槽位**仍被真实占用**——上报值低于真实
        占用，运维据此以为"还有余量"，恰是最不该出现的误导方向。

        准入闸的计数直接数槽位键，与 503 判定读同一批数据，因此"查到的活跃数"
        与"下一个请求会不会被拒"永远自洽（详设 §2.3）。

        `self._admission is None` 时（未配准入闸或配成不限制）没有槽位可数，
        回落到列举条数——那是唯一可能的取数源，且该形态下不存在额度上限，
        不会误导容量判断。
        """
        if self._admission is None:
            return listed
        return await self._admission.current_count()


class HostedActiveTaskAggregator:
    """进程级活跃任务聚合查询（Feat-Func-037b §4.7.3）。

    各实例跟踪器以 `admission=None` 构造（§4.7.3）——快照里的活跃数是该实例
    列表条数，不是进程级闸计数。本件只在**无参聚合**时自行读闸：有闸时
    `currentActiveTasks` 读闸计数一次，无闸（不限制额度）时取各实例列表条数之和；
    `maxConcurrentTasks` 始终是进程共享上限（有闸取闸上限，无闸 -1）。`tasks` 按登记
    顺序拼接各实例的任务列表。两个口径不可相加是上游既有取舍，照做。
    """

    def __init__(
        self, gate: Optional[TaskAdmissionGate], ordered_trackers
    ) -> None:
        # gate：进程级准入闸（或 None＝不限制/未配置）。
        # ordered_trackers：按登记顺序的 (agent_id, 跟踪器或 None) 列表。
        self._gate = gate
        self._ordered = list(ordered_trackers)

    @property
    def has_any_tracker(self) -> bool:
        """并发特性是否配置（全实例无跟踪器即未配置）。"""
        return any(tracker is not None for _agent_id, tracker in self._ordered)

    async def _live_trackers(self, live_ids) -> list:
        """只取仍在目录里登记的实例的跟踪器，保持登记顺序。"""
        live = list(live_ids)
        out: list[tuple[str, Optional["ActiveTaskTracker"]]] = []
        for agent_id, tracker in self._ordered:
            if agent_id in live and tracker is not None:
                out.append((agent_id, tracker))
        return out

    async def aggregate(self, live_ids) -> dict[str, object]:
        """无参聚合：拼 `tasks`、读闸一次定 `currentActiveTasks`。"""
        tasks: list[dict[str, str]] = []
        listed = 0
        for _agent_id, tracker in await self._live_trackers(live_ids):
            snapshot = await tracker.snapshot()
            tasks.extend(info.to_dict() for info in snapshot.tasks)
            listed += len(snapshot.tasks)
        if self._gate is None:
            return {
                "maxConcurrentTasks": -1,
                "currentActiveTasks": listed,
                "tasks": tasks,
            }
        return {
            "maxConcurrentTasks": self._gate.max_concurrent_tasks,
            "currentActiveTasks": await self._gate.current_count(),
            "tasks": tasks,
        }

    async def single(self, agent_id: str, live_ids) -> Optional[dict[str, object]]:
        """带参：只读目标实例跟踪器；未登记或无跟踪器返回 None（路由答 404）。"""
        for _agent_id, tracker in await self._live_trackers(live_ids):
            if _agent_id == agent_id:
                snapshot = await tracker.snapshot()
                max_ct = (
                    -1 if self._gate is None else self._gate.max_concurrent_tasks
                )
                return {
                    "maxConcurrentTasks": max_ct,
                    "currentActiveTasks": snapshot.current_active_tasks,
                    "tasks": [info.to_dict() for info in snapshot.tasks],
                }
        return None


def _parse_entry(raw: Optional[bytes]) -> Optional[ActiveTaskInfo]:
    """从落盘字节还原一条 `ActiveTaskInfo`；形状不符或字段缺失返回 `None`。

    **不抛**——快照里可能混有解析失败的残留（写入过程中被截断、别的写入方
    留下的东西），一条读不懂的条目应当被跳过，而不是让整次查询失败。
    """
    if raw is None:
        return None
    try:
        payload = json.loads(raw)
    except (TypeError, ValueError):
        return None
    if not isinstance(payload, dict):
        return None
    task_id = payload.get(_FIELD_TASK_ID)
    conversation_id = payload.get(_FIELD_CONVERSATION_ID)
    status = payload.get(_FIELD_STATUS)
    started_at = payload.get(_FIELD_STARTED_AT)
    # 逐个 `isinstance` 而不是 `all(...)` 生成式：类型检查器穿不过生成式做收窄，
    # 那样写下面四个入参各报一个 `arg-type`。沿革见台账 NAR-0282。
    if not (isinstance(task_id, str) and isinstance(conversation_id, str)
            and isinstance(status, str) and isinstance(started_at, str)):
        return None
    return ActiveTaskInfo(
        task_id=task_id, conversation_id=conversation_id,
        status=status, started_at=started_at,
    )
