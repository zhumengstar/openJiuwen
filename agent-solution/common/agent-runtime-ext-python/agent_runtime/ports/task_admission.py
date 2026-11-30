# coding: utf-8

"""任务级准入闸的端口（Feat-DFX-002b 准入控制与活跃任务查询）。

**为什么另立端口而不是让入口直接依赖 `RedisTaskAdmission`**：入口（A2A 执行器、
custom-rest 路由）不该知道准入靠的是槽位池还是别的机制——那是适配层的选择
（见 `adapters/outbound/concurrency/task_admission.py` 的模块文档，选槽位池是
因为端口没有原子自增原语，换一种缓存端口实现完全可能换掉这个选择）。方法面
只有两个：`try_acquire`（准入判定）、`release`（额度归还），不多不少，
与消费方实际用到的完全对齐。

`ActiveTaskQuery`/`ActiveTaskTracker`（Feat-DFX-002b 活跃任务查询）是一组独立职责的端口，
同一个理由：入口（`GET /v1/current_active_tasks` 路由，以及准入闸接入点）不该
知道活跃任务的登记靠的是 Redis 扫描键空间还是别的机制——那同样是适配层的选择
（见 `adapters/outbound/concurrency/task_quota.py` 的模块文档）。它们与
`TaskAdmissionGate` 是正交的端口：一个回答"这次请求能不能进"（准入判定），
一个回答"现在有哪些活跃任务"（只读查询/登记）；Java 参考实现把它们分成
`TaskAdmissionControl`/`TaskQuotaTracker` 两个组件，理由同样是职责分离。

`ActiveTaskQuery`（只读）与 `ActiveTaskTracker`（读+写，继承前者）拆成两个
Protocol 而不是一个：只读查询路由与登记/释放调用点是两批不同的消费方，
后者不该在类型上看见前者用不到的写方法——两者的取舍权衡见 `ActiveTaskTracker`
自身的 docstring。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional, Protocol, runtime_checkable


@runtime_checkable
class TaskAdmissionGate(Protocol):
    """任务级准入闸的消费方视角。"""

    async def try_acquire(self, task_id: str) -> Optional[str]:
        """尝试占用一个额度。成功返回占用凭据（释放时原样传回）；
        达到并发上限则返回 `None`——调用方据此返回准入拒绝响应，不创建任务。

        **凭据必须标识"哪一次占用"，不能只标识"哪个额度位"**（详设 §1.6.1）：
        额度位会被反复占用与释放，只凭位置无法分辨是不是自己那一次，
        释放时就会误伤他人的占用。
        """
        ...

    async def release(self, acquired: str) -> None:
        """释放一个已占用的额度。

        **对同一份凭据重复调用必须幂等**——多条收尾路径都可能触发释放，
        调用方不必自己去重。注意这是**结果幂等**，不等于"可以不做比对直接删"：
        实现必须先确认这份凭据对应的占用仍然是自己那一次（详设 §1.6.2）。
        """
        ...

    @property
    def max_concurrent_tasks(self) -> int:
        """配置的并发上限。

        **它存在的理由只有一个：日志格式是权威定的。** 上位详设 §3.4 把三条
        负载记录逐字写死，每一条都带 `maxConcurrent=`——而日志打在准入中间件里，
        中间件手上只有这个闸。不暴露它，那三条就打不全。

        取值是「不限制」时调用方在装配期就短路了，不会走到本端口。
        """
        ...

    async def current_count(self) -> int:
        """当前占用的额度数。

        **必须读与准入判定同一批数据**——这个值同时用于对外上报活跃任务数
        （详设 §2.3）。取自任务登记列表的长度是错的：登记条目损坏会被跳过，
        上报值于是低于真实占用，恰好朝"看起来还有余量"的方向误导。
        """
        ...


@dataclass(frozen=True)
class ActiveTaskInfo:
    """一条活跃任务登记（Feat-DFX-002b 活跃任务查询，权威响应契约"2.3 活跃任务查询契约"）。

    内部字段一律 snake_case（仓库既定风格），对外 JSON 要求 camelCase——
    `to_dict()` 是两者之间唯一的转换点，不让 FastAPI 直接序列化本类本身
    （那样会吐出 snake_case 键，破坏响应契约）。
    """

    task_id: str
    conversation_id: str
    status: str
    started_at: str

    def to_dict(self) -> dict[str, str]:
        """转成响应契约要求的键名：`taskId`/`conversationId`/`status`/`startedAt`。"""
        return {
            "taskId": self.task_id,
            "conversationId": self.conversation_id,
            "status": self.status,
            "startedAt": self.started_at,
        }


@dataclass(frozen=True)
class ConcurrencyLoadSnapshot:
    """活跃任务查询接口的完整响应载荷（Feat-DFX-002b 活跃任务查询）。

    `ext` 模块未加载（未接任何 `ActiveTaskQuery` 实现）时，消费方直接构造
    "空载荷"应答——`maxConcurrentTasks=-1`、`currentActiveTasks=0`、`tasks=[]`，
    权威契约"异常响应"一节明写这是 200，不是 404、不是错误。
    """

    max_concurrent_tasks: int
    current_active_tasks: int
    tasks: list[ActiveTaskInfo] = field(default_factory=list)

    def to_dict(self) -> dict[str, object]:
        """转成响应契约要求的键名：`maxConcurrentTasks`/`currentActiveTasks`/`tasks`。"""
        return {
            "maxConcurrentTasks": self.max_concurrent_tasks,
            "currentActiveTasks": self.current_active_tasks,
            "tasks": [task.to_dict() for task in self.tasks],
        }


@runtime_checkable
class ActiveTaskQuery(Protocol):
    """活跃任务查询的**只读**消费方视角（Feat-DFX-002b 活跃任务查询）。方法面只有一个只读
    查询——登记/释放动作在 `ActiveTaskTracker`（本模块下方）上，不在本端口上：
    本端口只服务 `GET /v1/current_active_tasks`（`build_active_task_router`）
    这一个只读消费方，它不该、也不需要看见 `on_task_working`/`on_task_released`。
    """

    async def snapshot(self) -> ConcurrencyLoadSnapshot:
        """取当前活跃任务的完整快照。"""
        ...


@runtime_checkable
class ActiveTaskTracker(ActiveTaskQuery, Protocol):
    """活跃任务跟踪器的**写侧**消费方视角（Feat-DFX-002b 活跃任务查询）——准入闸接入点
    （`build_rest_router`、`_admission_middleware_dispatch`，以及 `create_rest_app`/
    `create_a2a_app` 两个组合根）用它登记/释放。

    **继承 `ActiveTaskQuery` 而不是另起一个不相关的 Protocol**：准入闸接入点
    构造出的 `active_task_query` 实例（如 `RedisTaskQuotaTracker`）本就要同时
    喂给两处消费方——只读查询路由（`build_active_task_router`，只标注
    `ActiveTaskQuery`）与登记/释放调用点（本类型）——子类型可以直接传给两处，
    不必转换或分别持有两个引用。

    **为什么不让准入闸接入点也标 `Optional[ActiveTaskQuery]`**：那样会让静态
    检查看不见 `.on_task_working`/`.on_task_released` 这两个真实被调用的方法——
    本仓对"裸协议/裸 `Any` 掩盖依赖边"的既定纪律（`agent_runtime/ports/session.py`
    的 `SessionRequestStore` 同款理由：方法名写错要到运行期才知道）同样适用在
    这里，只是标错的协议比标 `Any` 更隐蔽——类型检查通过，方法却不存在。
    """

    async def on_task_working(
        self, correlation_id: str, *, task_id: str, conversation_id: str,
        status: str = "RUNNING",
    ) -> None:
        """写入/覆盖一条活跃任务登记。`correlation_id` 是登记的定位键
        （通常是准入闸返回的占用凭据），不是登记内容的一部分。
        """
        ...

    async def on_task_released(self, correlation_id: str) -> None:
        """释放一条活跃任务登记。必须幂等——多条收尾路径都可能触发释放。"""
        ...
