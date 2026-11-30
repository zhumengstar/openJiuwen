# coding: utf-8
# pytest 类内判据保持实例方法：改 @staticmethod 后 coverage 的 test_function
# 动态上下文记不到它们——实测 35 条判据跑过且通过，覆盖数据里零上下文，
# 直接让 clause-evidence 上 76 条权威条款失去锚点。判据必须能被门禁看见。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator


"""FEAT-017 状态投影判据：观察 Task 状态变化，主动发投影。

## 它补的是三条 MUST 的落地

权威 `Technical-AF/docs/develop/02-features/FEAT-017-bus-event-subscription-consumption.md:48`
（Task 进入 `INPUT_REQUIRED` 时必须发对应投影）、`:196`（**必须作为响应事件投影出现，
不能只作为 Task 查询结果存在**）、`:51`（Task 完成、失败、取消或拒绝后必须发终态投影）。

修前：三类投影只在**同步应答**路径上发（查询→响应、取消→终态），等待输入零处产生。
调用方于是收不到任何主动通知，只能轮询查询——而 `:196` 明禁那种形态。

## 照上游的形态

上游 `agent-service-bus-consumer` 的两件：`a2a/ProjectingTaskStore.java` 包装标准
`TaskStore`，`save` 之后调观察者；`a2a/TaskStoreProjectionPostProcessor.java` 的
`project` 把 Task 状态翻成投影类别。本件取同一形态，逐项对齐：

| 上游 | 本件 |
|---|---|
| `INPUT_REQUIRED`／`AUTH_REQUIRED` → `INPUT_REQUIRED` 投影 | 同 |
| 四个终态（完成／失败／取消／拒绝）→ `TERMINAL` 投影 | 同 |
| 其余状态不发 | 同 |
| 族取自准入记录的 `sourceFamily` | 同 |
| 租户优先读 `task.metadata["tenantId"]`，回落自持映射；取不到**不投影** | 同 |
| 事件标识 = 摘要(租户 ∥ 任务标识 ∥ 类别 ∥ revision) | 同 |
| revision 取状态时间戳 → metadata → 自增回落 | 同 |

## 为什么 revision 必须进事件标识

同一个 Task 会多次进入等待输入（多轮交互）。事件标识不含 revision 时，第二轮的
投影会被第一轮的发布记录挡下——**调用方只收到第一次的通知，此后每一轮都静默**。
上游把它放进摘要正是为此。
"""
from __future__ import annotations

import asyncio
import json
import re
from dataclasses import replace
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.bus.task_projector import (
    ProjectingTaskStore,
    TaskStateProjector,
)
from agent_runtime.domain.bus.admission import AdmissionKey, AdmissionRecord
from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
from agent_runtime.domain.bus.projection import BusProjection

_NOW = 1_800_000_000.0

#: 协议库的状态取值。**具名不写裸数字**——数字与状态名的对应关系随协议版本变。
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_REJECTED,
    TASK_STATE_SUBMITTED,
    TASK_STATE_WORKING,
)


class _Task:
    """Task 替身：只带本件读的那几项。"""

    def __init__(self, task_id: str, state: int, *, metadata: Optional[dict] = None,
                 timestamp: float = 0.0, message: object = None) -> None:
        self.id = task_id
        self.status = _Status(state, timestamp, message)
        self.metadata = metadata if metadata is not None else {}


class _Status:
    def __init__(self, state: int, timestamp: float, message: object = None) -> None:
        self.state = state
        self.timestamp = timestamp
        #: 等待输入时的提示消息。**字段名照协议库的 `TaskStatus.message` 抄**——
        #: 先前替身自己起名 `update`，本文件全绿而真链路上取不到任何东西。
        #: 标准入口把中断正文与续接锚点写在它上面
        #: （`adapters/inbound/a2a/chunk_mapper.py` 的 `interrupt_message`），
        #: 投影按 `FEAT-017:79` 从这里取「输入需求描述」与「可恢复上下文引用」。
        self.message = message


class _Admission:
    """准入存储替身：按任务标识反查。"""

    def __init__(self) -> None:
        self.rows: dict[tuple[str, str], AdmissionRecord] = {}

    def add(self, tenant_id: str, task_id: str, family: EventFamily) -> None:
        key = AdmissionKey(tenant_id=tenant_id, idempotency_key=f"idem-{task_id}")
        self.rows[(tenant_id, task_id)] = AdmissionRecord(
            key=key, task_id=task_id, family=family,
            correlation_id=f"corr-{task_id}", trace_id="tr-1", request_digest="d", created_at=_NOW,
        )

    async def find_by_task_id(self, tenant_id: str, task_id: str):
        return self.rows.get((tenant_id, task_id))

    async def list_records(self, tenant_id: str, limit: int):
        return [r for (t, _), r in self.rows.items() if t == tenant_id][:limit]


class _Publisher:
    def __init__(self) -> None:
        self.sent: list[BusProjection] = []

    async def publish(self, projection: BusProjection) -> None:
        self.sent.append(projection)


class _Projections:
    def __init__(self) -> None:
        self.seen: set[tuple[str, str]] = set()
        self.appended: dict[tuple[str, str], object] = {}

    async def append(self, projection) -> bool:
        key = (projection.tenant_id, projection.event_id)
        if key in self.appended:
            return False
        self.appended[key] = projection
        return True

    async def is_published(self, tenant_id: str, event_id: str) -> bool:
        return (tenant_id, event_id) in self.seen

    async def mark_published(self, tenant_id: str, event_id: str) -> None:
        """只记已发布成功的（`seen`）；落过而未发布的在 `appended` 里。"""
        self.seen.add((tenant_id, event_id))

    async def pending(self, tenant_id: str, limit: int) -> list:
        rows = [p for (t, e), p in self.appended.items() if t == tenant_id and (t, e) not in self.seen]
        return rows[:limit]


async def _noop(task) -> None:
    """什么都不做的观察者——本组判据验的是读这一侧。"""


class _Ctx:
    """协议库调用上下文的替身，只承载本判据关心的租户字段。"""

    def __init__(self, tenant: str = "") -> None:
        self.tenant = tenant


def _ctx(*, tenant: str = "") -> _Ctx:
    return _Ctx(tenant)


def _projector(**over) -> tuple[TaskStateProjector, _Admission, _Publisher, _Projections]:
    admission, publisher, projections = _Admission(), _Publisher(), _Projections()
    proj = TaskStateProjector(
        admission=admission, publisher=publisher, projections=projections,
        now=lambda: _NOW, **over,
    )
    return proj, admission, publisher, projections


def _observe(proj, task, tenant_id="t-1"):
    proj.remember_tenant(task.id, tenant_id)
    asyncio.run(proj.observe(task))


class TestStateToProjectionKind:
    """状态 → 投影类别的映射，逐条对齐上游 `TaskStoreProjectionPostProcessor.project`。"""

    def test_input_required_projects_input_required(self) -> None:
        """TC-017-033、TC-017-024 Task 进等待输入 → 发对应投影（`FEAT-017:48`、`FEAT-017:169`、`FEAT-017:

        **`:196` 明禁「只作为查询结果存在」**：不主动发时，调用方只能轮询，
        而它根本不知道该什么时候开始轮询。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED))
        assert [p.event_type for p in publisher.sent] == ["INVOCATION_INPUT_REQUIRED"]

    def test_no_projection_ever_carries_stream_content(self) -> None:
        """TC-017-022 走完整生命周期，**每一条投影的载荷里都没有流内容**（`FEAT-017:57`）。

        **这是行为面，不是形态校验**：领域值对象上那道守卫判的是「构造一条
        带流内容键的投影会被拒」，而本条判的是「跑完一整轮，实际发出去的
        每一条都不带」。前者证明防线存在，后者证明防线在这条链路上生效——
        投影器若从 Task 上抄了什么带进载荷，形态校验拦不住（键名不在黑名单里
        就放行），而本条会看见它。

        **逐条查而不是查最后一条**：中间任何一条漏出流内容都是泄漏。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)

        # Task 的 metadata 里塞进流内容——真实框架会往那里放各种东西
        noisy = {"chunks": ["逐", "字"], "sseFrames": ["data: x"], "revision": 7}
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED,
                             metadata=dict(noisy), timestamp=1000.0))
        _observe(proj, _Task("task-1", TASK_STATE_COMPLETED,
                             metadata=dict(noisy), timestamp=2000.0))

        assert publisher.sent, "一条投影都没发，本条会恒过"
        for projection in publisher.sent:
            payload = projection.inline_payload or {}
            leaked = {"chunks", "sseFrames", "frames", "delta"} & set(payload)
            assert not leaked, (
                f"投影载荷带出了流内容 {sorted(leaked)}——"
                f"逐字流块与 SSE 帧不得经总线发布：{projection.event_type} {payload}"
            )

    def test_the_terminal_projection_is_the_last_one_for_that_correlation(self) -> None:
        """TC-017-015 终态之后不再有同 correlation 的投影（详设 §4.4）。

        **调用方按终态收尾**：收到终态就释放本次调用的上下文、停止订阅。
        终态之后再来一条，它要么被丢弃（调用方已不再监听），要么让
        一个已经收尾的调用重新活过来——两种都是错的，而后者更糟。

        本条走完整生命周期：等待输入 → 终态 → 再观察一次同一个 Task。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)

        # **必须给时间戳**：真实 Task 的状态带时间戳，投影事件标识由它派生。
        # 不给则走自增回落，同一状态的两次观察拿到不同 revision，各发一条——
        # 那是判据构造不真实，不是产品行为。实测踩过。
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED, timestamp=1000.0))
        _observe(proj, _Task("task-1", TASK_STATE_COMPLETED, timestamp=2000.0))
        before = len(publisher.sent)
        # 终态之后再观察同一份快照——例如另一条重投事件触发的回读。
        # 状态与时间戳都没变，故 revision 相同，投影去重要拦住它。
        _observe(proj, _Task("task-1", TASK_STATE_COMPLETED, timestamp=2000.0))

        assert publisher.sent[-1].kind is ProjectionKind.TERMINAL, (
            f"终态不是最后一条：{[p.kind for p in publisher.sent]}"
        )
        assert len(publisher.sent) == before, (
            "终态之后又发了投影——调用方已按终态收尾，这条要么被丢弃、"
            f"要么让一个已收尾的调用重新活过来：{[p.kind for p in publisher.sent]}"
        )

    def test_a_rejected_task_projects_terminal_not_rejected(self) -> None:
        """TC-017-016 Task 建好之后进拒绝态 → 发**终态**投影，不发拒绝投影（详设 §4.4）。

        **两个「拒绝」不是一回事**：`*_REJECTED` 是「这次调用没被受理」，
        而 Task 已经建好之后进 `REJECTED` 状态是「受理了、执行的结论是拒绝」。
        发成前者会让调用方以为自己的请求从未进入系统，于是重试——
        而那个 Task 已经在那里，重试建出第二个。

        **这条是状态倒退的防线**：接受投影已经发出去了，其后的任何投影
        都不能把状态往回带。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)

        _observe(proj, _Task("task-1", TASK_STATE_REJECTED))

        kinds = [p.kind for p in publisher.sent]
        assert kinds == [ProjectionKind.TERMINAL], (
            f"Task 建好后的拒绝态发成了别的：{kinds}"
        )
        assert ProjectionKind.REJECTED not in kinds, (
            "发了 `*_REJECTED`——调用方会以为请求从未进入系统而重试，"
            "而那个 Task 已经在那里"
        )

    @pytest.mark.parametrize(
        "state",
        [
            TASK_STATE_COMPLETED,
            TASK_STATE_FAILED,
            TASK_STATE_CANCELED,
            TASK_STATE_REJECTED,
        ],
    )
    def test_every_terminal_state_projects_terminal(self, state) -> None:
        """TC-017-034 **四个**终态逐个发终态投影（`FEAT-017:51`）。

        权威逐字列的是「完成、失败、取消或拒绝」四种，产品侧的映射
        （`agent_runtime/adapters/task_state_mapping.py` 的 `kind_of_state`）也是四种。
        **此前这里只参数化了前三个**——把 `TASK_STATE_REJECTED` 从产品映射里删掉，
        本判据纹丝不动，而被拒绝的调用方永远收不到终态通知。
        独立复核抓出这处漏项，同文件头部的对照表当时写的就是四态，与参数表自相矛盾。

        分开测才知道是哪一个在承重——合并时任一漏判都会被其他状态的通过掩盖。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        _observe(proj, _Task("task-1", state))
        assert [p.kind for p in publisher.sent] == [ProjectionKind.TERMINAL]

    @pytest.mark.parametrize("state", [TASK_STATE_SUBMITTED, TASK_STATE_WORKING])
    def test_intermediate_states_project_nothing(self, state) -> None:
        """中间态不发投影——**它们不是权威列出的投影时机**。

        每次状态变化都发会让调用方收到一串无意义的事件，而权威只要求
        等待输入与终态这两个转折点。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        _observe(proj, _Task("task-1", state))
        assert publisher.sent == []


class TestFamilyComesFromAdmission:
    """族取自准入记录，不按当前上下文猜（`FEAT-017:195`）。"""

    def test_an_a2a_task_projects_with_the_a2a_family(self) -> None:
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.A2A_CALL)
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED))
        assert publisher.sent[0].event_type == "A2A_CALL_INPUT_REQUIRED"

    def test_a_task_without_an_admission_record_is_not_projected(self) -> None:
        """**没有准入记录就不投影**——那个 Task 不是本 runtime 经总线建的。

        HTTP 直连建的 Task 也会经过同一个存储；给它发总线投影会让一个从未
        经总线来过的调用凭空收到事件。上游同法（`findAdmission` 返回空即不投）。
        """
        proj, _, publisher, _ = _projector()
        _observe(proj, _Task("task-unknown", TASK_STATE_INPUT_REQUIRED))
        assert publisher.sent == []


class TestTenantResolution:
    """租户来源：metadata 优先，回落自持映射，取不到不投影。"""

    def test_the_metadata_tenant_wins(self) -> None:
        """Task 的 metadata 带租户时用它——那是最权威的来源。"""
        proj, admission, publisher, _ = _projector()
        admission.add("t-real", "task-1", EventFamily.INVOCATION)
        task = _Task("task-1", TASK_STATE_INPUT_REQUIRED, metadata={"tenantId": "t-real"})
        proj.remember_tenant("task-1", "t-wrong")   # 自持映射记的是另一个
        asyncio.run(proj.observe(task))
        assert publisher.sent and publisher.sent[0].tenant_id == "t-real"

    def test_it_falls_back_to_the_remembered_tenant(self) -> None:
        """metadata 无租户时回落到受理时记下的那个。

        标准入口建的 Task 没有租户字段（`FEAT-001` 的 Task 表面只有 id 与 contextId），
        故这条回落是常态路径，不是异常兜底。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED), tenant_id="t-1")
        assert publisher.sent[0].tenant_id == "t-1"

    def test_without_any_tenant_it_does_not_project(self) -> None:
        """TC-017-035 两处都取不到租户时**不投影**（`FEAT-017:56`）。

        **不猜、不用默认租户**：投影带错租户等于把一个租户的任务状态发给另一个租户
        的订阅方，那比不发严重得多。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        asyncio.run(proj.observe(_Task("task-1", TASK_STATE_INPUT_REQUIRED)))
        assert publisher.sent == []


class TestRevisionKeepsMultiTurnProjections:
    """revision 进事件标识——多轮交互的每一轮都要发得出。"""

    def test_two_turns_of_input_required_both_project(self) -> None:
        """TC-017-036 同一个 Task 两次进等待输入，**两次都发**。

        **这是 revision 存在的全部理由**：事件标识不含它时，第二轮被第一轮的
        发布记录挡下——调用方只收到第一次的通知，此后每一轮都静默。
        多轮交互（`FEAT-008` 的 `WORKING → INPUT_REQUIRED → WORKING`）是常态。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED, timestamp=100.0))
        _observe(proj, _Task("task-1", TASK_STATE_WORKING, timestamp=200.0))
        _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED, timestamp=300.0))
        assert len(publisher.sent) == 2, (
            f"多轮等待输入只发了 {len(publisher.sent)} 次——第二轮被幂等挡下了"
        )

    def test_the_same_revision_is_published_once(self) -> None:
        """同一 revision 重复观察只发一次——发布幂等（`FEAT-017:55`）。

        Task 存储可能对同一状态多次 `save`（例如附加产物），那不该产生多条投影。
        """
        proj, admission, publisher, _ = _projector()
        admission.add("t-1", "task-1", EventFamily.INVOCATION)
        for _ in range(3):
            _observe(proj, _Task("task-1", TASK_STATE_INPUT_REQUIRED, timestamp=100.0))
        assert len(publisher.sent) == 1


class _Inner:
    """任务存储替身。**模块级定义**——判据里的嵌套类在 `class` 体内取不到
    `self`，`class _X(self._Inner)` 会在定义期就报未定义。
    """
    def __init__(self) -> None:
        self.saved: list[Any] = []
        self.got: list[str] = []
        self.rows: dict[str, Any] = {}

    async def save(self, task, context=None):
        self.saved.append(task)
        self.rows[task.id] = task

    async def get(self, task_id, context=None):
        # **真读真写**：恒返回 `None` 时，「跨租户读不到」与「本租户读得到」
        # 会绿在同一个与租户无关的原因上。
        self.got.append(task_id)
        return self.rows.get(task_id)

    @staticmethod
    async def delete(task_id, context=None):
        ...


class TestProjectingTaskStore:
    """包装件：`save` 之后观察，其余方法原样透传。"""

    def test_save_delegates_then_observes(self) -> None:
        """**先落盘再观察**——顺序不可调换。

        反过来时投影发出去了而 Task 还没落盘，调用方拿着投影里的标识去查会查不到。
        """
        order: list[str] = []

        class _RecordingInner(_Inner):
            async def save(self, task, context=None):
                order.append("save")
                await super().save(task, context)

        async def _observe(task):
            order.append("observe")

        store = ProjectingTaskStore(_RecordingInner(), observer=_observe)
        asyncio.run(store.save(_Task("task-1", TASK_STATE_WORKING), None))
        assert order == ["save", "observe"]

    def test_a_cross_tenant_read_of_a_bus_created_task_is_refused(self) -> None:
        """跨租户读一个**经总线创建**的 Task 时不返回它（`FEAT-017:56`／`:164`）。

        **为什么这一层不得不管**：协议库的 `on_get_task` 只按标识取
        （`a2a-sdk 1.0.0 · server/request_handlers/default_request_handler.py` 的
        `DefaultRequestHandler.on_get_task`，读 `params.id` 后直接 `task_store.get`，
        不看 `params.tenant`）。上游 Java 侧把归属核验交给了那一跳
        （`openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-bus-consumer/`
        `src/main/java/com/openjiuwen/service/bus/consumer/a2a/RequestHandlerBusA2aBridge.java`
        的 `ensureSubscribable` 与查询路径，均传 `params.tenant()` 进 `onGetTask`），
        **而 Python 这一侧那条防线是空的**——同一份设计在两个协议库上落地效果不同。

        **不改存量键面**：任务快照的 Redis 键面是冻结的对外契约，
        往键里加租户会让存量写入的快照读不出来。故核验落在总线自己的包装件上。
        """
        inner = _Inner()
        task = _Task("task-1", TASK_STATE_WORKING)
        asyncio.run(inner.save(task, None))
        store = ProjectingTaskStore(inner, observer=_noop, tenant_of=lambda tid: "t-owner")

        got = asyncio.run(store.get("task-1", _ctx(tenant="t-intruder")))
        assert got is None, "跨租户读到了别人的 Task"

    def test_a_same_tenant_read_still_returns_the_task(self) -> None:
        """本租户读照常返回——核验的是归属，不是把读路径关掉。"""
        inner = _Inner()
        asyncio.run(inner.save(_Task("task-1", TASK_STATE_WORKING), None))
        store = ProjectingTaskStore(inner, observer=_noop, tenant_of=lambda tid: "t-owner")

        got = asyncio.run(store.get("task-1", _ctx(tenant="t-owner")))
        assert got is not None and got.id == "task-1"

    def test_a_task_with_no_known_tenant_is_not_refused(self) -> None:
        """**归属未知时放行**，不是拒绝。

        非经总线创建的 Task（例如客户端直连标准入口建的）没有租户归属记录。
        对它们一律拒绝会把一整类既有可行的查询关掉，而这一层的职责是
        「有信息就核验」而不是「没信息就当作越权」。剩余那一面无从核验，
        由宿主的鉴权层承担——详设 §13 已登记。
        """
        inner = _Inner()
        asyncio.run(inner.save(_Task("task-1", TASK_STATE_WORKING), None))
        store = ProjectingTaskStore(inner, observer=_noop, tenant_of=lambda tid: "")

        got = asyncio.run(store.get("task-1", _ctx(tenant="t-anyone")))
        assert got is not None, "归属未知的 Task 被误拒"

    def test_a_context_without_a_tenant_does_not_trigger_the_check(self) -> None:
        """调用上下文不带租户时不核验——本进程内的既有调用路径都是这一形态。

        **不加这条会有回归**：把「上下文无租户」当成「租户为空、与归属不符」，
        会让所有非总线路径的读一律返回空，而那是本 runtime 的主路径。
        """
        inner = _Inner()
        asyncio.run(inner.save(_Task("task-1", TASK_STATE_WORKING), None))
        store = ProjectingTaskStore(inner, observer=_noop, tenant_of=lambda tid: "t-owner")

        assert asyncio.run(store.get("task-1", None)) is not None
        assert asyncio.run(store.get("task-1", _ctx(tenant=""))) is not None

    def test_without_a_tenant_resolver_the_wrapper_stays_transparent(self) -> None:
        """不接归属解析时包装件在读这一侧完全透明——默认不改变任何既有行为。"""
        inner = _Inner()
        asyncio.run(inner.save(_Task("task-1", TASK_STATE_WORKING), None))
        store = ProjectingTaskStore(inner, observer=_noop)
        assert asyncio.run(store.get("task-1", _ctx(tenant="t-anyone"))) is not None

    def test_other_methods_pass_through(self) -> None:
        """读与删原样透传——包装件只在写这一侧加动作。"""
        inner = _Inner()

        async def _noop(task):
            ...

        store = ProjectingTaskStore(inner, observer=_noop)
        asyncio.run(store.get("task-1", None))
        assert inner.got == ["task-1"]

    def test_an_observer_failure_does_not_break_the_save(self) -> None:
        """观察者抛出时**不牵连落盘**——投影是可观察面，它坏了不该让 Task 写不进去。

        反过来会让一个投影通道的故障变成整条执行链路的故障。
        """
        inner = _Inner()

        async def _boom(task):
            raise RuntimeError("投影通道断了")

        store = ProjectingTaskStore(inner, observer=_boom)
        asyncio.run(store.save(_Task("task-1", TASK_STATE_WORKING), None))
        assert len(inner.saved) == 1, "观察者抛出把落盘也带崩了"


def _proto_task(task_id: str, state: Any, message: object = None) -> object:
    """协议库的 Task：状态投影的数据按它的 JSON 形态编（上游 `A2aJsonRpcResponseSerializer`）。"""
    from a2a.types import a2a_pb2

    task = a2a_pb2.Task(id=task_id, context_id="ctx-1")
    task.status.state = state
    if message is not None:
        task.status.message.CopyFrom(message)
    return task


def test_the_input_required_projection_carries_the_whole_task_like_upstream() -> None:
    """等待输入投影的数据：`taskState`、`revision`、`a2aResponse`——整个 Task 的流式事件帧，输入需求正文与续接锚点在
    状态消息里（待修清单 N109）。

    上游 `TaskStoreProjectionPostProcessor.project`：等待输入走 `A2aJsonRpcResponseSerializer.streamingEvent(requestId,
    task)`，JDK 17 实测帧形态 `{"jsonrpc":"2.0","id":…,"result":{"task":{…,"status":{"state":…,"message":{…}}}}}`。
    权威 `FEAT-017:79` 要的输入需求描述与可恢复上下文引用都在这条帧里。**怎样才会失败**：此前带自拟的
    `prompt`／`recoveryPointId` 两项，上游编解码器解不开。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-1", EventFamily.INVOCATION)
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import _interrupt_message

    _observe(proj, _proto_task("task-1", TASK_STATE_INPUT_REQUIRED, _interrupt_message("请提供账户号", "ia-1")))

    payload = publisher.sent[-1].inline_payload
    assert payload is not None
    assert payload["taskState"] == "TASK_STATE_INPUT_REQUIRED"
    assert set(payload) == {"taskState", "revision", "a2aResponse"}
    frame = payload["a2aResponse"]
    task = frame["result"]["task"]
    assert (frame["jsonrpc"], task["id"], task["status"]["state"]) == ("2.0", "task-1", "TASK_STATE_INPUT_REQUIRED")
    message = task["status"]["message"]
    assert [part.get("text") for part in message["parts"]] == ["请提供账户号"]
    # 逐字段比对取值本身：协议库 `Struct` 经 JSON 映射后是普通字符串，不是调试文本
    assert message["metadata"]["_interrupt"]["recovery_point_id"] == "ia-1"


def _waiting_message(payload: Any) -> Any:
    """等待输入投影帧里 Task 的状态消息（`a2aResponse.result.task.status.message`）。"""
    return payload["a2aResponse"]["result"]["task"]["status"]["message"]


def test_a_client_tool_wait_carries_every_call_id_in_the_frame() -> None:
    """端侧工具等待点：中断键照上游不写锚点键，调用标识随整个 Task 在帧里带出。

    上游端侧工具等待点的中断键是交互项（单个）或批量信封（多个），没有 `recovery_point_id`；
    上游等待输入投影带整个 Task（`TaskStoreProjectionPostProcessor.project` 的 `streamingEvent`），
    调用方从状态消息的 `_interrupt` 取续接所需的调用标识（待修清单 N109 之后的形态）。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-ct", EventFamily.INVOCATION)
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import _interrupt_message
    from agent_runtime.domain.interrupt_anchor import PendingToolCall

    _observe(proj, _proto_task(
        "task-ct", TASK_STATE_INPUT_REQUIRED,
        _interrupt_message(
            "读文件",
            "",
            (PendingToolCall("call-A", "readFile"), PendingToolCall("call-B", "getLocation")),
        ),
    ))

    interrupt = _waiting_message(publisher.sent[-1].inline_payload)["metadata"]["_interrupt"]
    assert [item.get("toolCallId") for item in interrupt.get("items") or []] == ["call-A", "call-B"], interrupt


def test_a_single_remote_member_wait_carries_the_member_call_in_the_frame() -> None:
    """远端成员等输入时父 Task 的中断值照上游 `publicInterrupt` 写（不带 `recovery_point_id`），
    等待输入投影帧里带着它：正文是成员的提问，中断值里有等输入成员的调用标识（权威 `CL-a3a2249a79cf`）。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-rm", EventFamily.INVOCATION)
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import _interrupt_message
    from agent_runtime.application.remote_batch import RemoteBatchSettlement
    from agent_runtime.domain.remote.delegation import OUTCOME_PENDING_INPUT, MemberOutcome

    envelope = RemoteBatchSettlement.public_interrupt(
        [MemberOutcome(tool_call_id="call-a", outcome=OUTCOME_PENDING_INPUT, content="请提供卡号")],
        {"call-a": "billing"},
    )
    _observe(proj, _proto_task(
        "task-rm", TASK_STATE_INPUT_REQUIRED,
        _interrupt_message(envelope["message"], "call-a", (), envelope),
    ))

    message = _waiting_message(publisher.sent[-1].inline_payload)
    assert [part.get("text") for part in message["parts"]] == ["请提供卡号"], message
    interrupt = message["metadata"]["_interrupt"]
    assert [(item.get("toolCallId"), item.get("toolName")) for item in interrupt.get("items") or []] == [
        ("call-a", "billing")
    ], interrupt


def _client_tool_wait_message(*calls: tuple[str, str], arguments: dict | None = None) -> object:
    """经入站的真实构造件造端侧工具等待点的状态消息（多个待决时正文为 `interaction batch`）。

    `arguments` 给每个调用同一份模型参数，用来判参数是否随投影带出。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import wait_status_event
    from agent_runtime.domain.interrupt_anchor import PendingToolCall
    from agent_runtime.domain.result import QueryChunk

    chunks = [
        QueryChunk.of_interrupt(
            content='{"tool_call_id": "%s"}' % call_id,
            interaction_id=call_id,
            pending_call=PendingToolCall(
                call_id, tool_name, arguments=dict(arguments or {}),
                message=f"Client tool invocation required: {tool_name}",
            ),
        )
        for call_id, tool_name in calls
    ]
    return wait_status_event(chunks, task_id="task-ct", context_id="ctx-ct").status.message


def test_a_multi_pending_wait_carries_every_pending_call_and_the_batch_text() -> None:
    """同一等待点上两个待决调用 → 等待输入投影帧带出**全部**调用，正文是批量信封的 `interaction batch`。

    期望取自上游：上游 A2A 执行件的等待状态消息正文取中断值的 `message`，同一轮多个交互项的
    批量信封里它是 `interaction batch`（`JiuwenCoreAgentHandler.normalizeInterrupts`）；上游总线投影
    带的是整个 Task，批量信封原样在其中（`TaskStoreProjectionPostProcessor.project`）。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-ct", EventFamily.INVOCATION)

    _observe(proj, _proto_task(
        "task-ct", TASK_STATE_INPUT_REQUIRED,
        _client_tool_wait_message(("call-A", "readFile"), ("call-B", "getLocation")),
    ))

    message = _waiting_message(publisher.sent[-1].inline_payload)
    assert [part.get("text") for part in message["parts"]] == ["interaction batch"], message
    batch = message["metadata"]["_interrupt"]
    assert batch.get("message") == "interaction batch", batch
    assert [item.get("toolCallId") for item in batch.get("items") or []] == ["call-A", "call-B"], batch
    assert [item.get("toolName") for item in batch.get("items") or []] == ["readFile", "getLocation"], batch


def test_a_single_pending_client_tool_wait_carries_the_item() -> None:
    """单个待决调用的等待点投影帧：正文是交互项的说明文字（照上游 `A2AAgentExecutor.statusMessage`
    取中断值的 `message`），**交互项随整个 Task 带出**——工具名与参数只在它上面。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-ct", EventFamily.INVOCATION)

    _observe(proj, _proto_task(
        "task-ct", TASK_STATE_INPUT_REQUIRED,
        _client_tool_wait_message(("call-A", "readFile"), arguments={"path": "/a"}),
    ))

    message = _waiting_message(publisher.sent[-1].inline_payload)
    assert [part.get("text") for part in message["parts"]] == ["Client tool invocation required: readFile"], message
    item = message["metadata"]["_interrupt"]
    assert item.get("toolCallId") == "call-A", item
    assert item.get("toolName") == "readFile", item
    assert (item.get("context") or {}).get("arguments") == {"path": "/a"}, item


def _single_interaction_wait(item: dict, anchor: str) -> object:
    """入站层对单个带框架交互项的一般中断写出的等待状态消息（产品构造件，待修清单 N29）。"""
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import result_to_status_event
    from agent_runtime.domain.result import QueryChunk

    event = result_to_status_event(
        QueryChunk.of_interrupt(content="{}", interaction_id=anchor, interaction=item), task_id="t", context_id="c"
    )
    assert event is not None
    return event.status.message


def test_a_single_approval_wait_carries_its_interaction_item() -> None:
    """审批轨挂起的单个服务端工具（交互项带 `toolCallId`）：总线投影帧带出整份交互项（含框架原始载荷）。

    待修清单 N29 之后单个一般中断的中断值是整份交互项；上游投影带整个 Task，中断值原样在其中。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-ap", EventFamily.INVOCATION)
    item = {"type": "__interaction__", "index": 3, "payload": {"k": "v"}, "message": "Approve tool search?",
            "toolCallId": "call-1", "toolName": "search"}

    _observe(proj, _proto_task("task-ap", TASK_STATE_INPUT_REQUIRED, _single_interaction_wait(item, "call-1")))

    message = _waiting_message(publisher.sent[-1].inline_payload)
    assert [part.get("text") for part in message["parts"]] == ["Approve tool search?"], message
    carried = message["metadata"]["_interrupt"]
    assert carried.get("toolCallId") == "call-1" and carried.get("toolName") == "search", carried
    assert carried.get("payload") == {"k": "v"}, carried


def test_protobuf_numbers_in_the_wait_frame_stay_doubles_like_upstream() -> None:
    """protobuf 结构值的数字保持双精度，与上游 Java 保留浮点表示一致。"""
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-n", EventFamily.INVOCATION)
    item = {"type": "__interaction__", "index": 3, "payload": {"n": 1, "ratio": 0.5}, "message": "Approve?",
            "toolCallId": "call-1", "toolName": "search"}

    _observe(proj, _proto_task("task-n", TASK_STATE_INPUT_REQUIRED, _single_interaction_wait(item, "call-1")))

    payload = publisher.sent[-1].inline_payload
    assert payload is not None
    carried = _waiting_message(payload)["metadata"]["_interrupt"]
    assert isinstance(carried["index"], float) and carried["index"] == 3.0, carried
    assert isinstance(carried["payload"]["n"], float) and carried["payload"]["ratio"] == 0.5, carried
    encoded = json.dumps(payload["a2aResponse"], separators=(",", ":"))
    assert re.search(r'"index":3\.0[,}]', encoded), encoded


def test_the_terminal_projection_carries_only_the_terminal_facts() -> None:
    """终态投影的帧只留标识、contextId 与状态，状态不带消息（上游 `terminalFacts` 去掉 artifacts、history、metadata，
    重建状态时消息传 `null`；待修清单 N109）。挡住「终态帧带上上一轮的中断提示」。
    """
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-2", EventFamily.INVOCATION)
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import _interrupt_message

    _observe(proj, _proto_task("task-2", TASK_STATE_COMPLETED, _interrupt_message("上一轮的提问", "ia-old")))

    payload = publisher.sent[-1].inline_payload
    assert payload is not None
    assert payload["taskState"] == "TASK_STATE_COMPLETED"
    assert payload["a2aResponse"]["result"] == {
        "task": {"id": "task-2", "contextId": "ctx-1", "status": {"state": "TASK_STATE_COMPLETED"}}
    }


def test_the_frame_carries_the_request_id_of_the_creating_call() -> None:
    """状态投影帧里的请求标识取准入记录里创建请求的那个（上游 `admission.requestId()`；待修清单 N109）。"""
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-4", EventFamily.INVOCATION)
    key = ("t-1", "task-4")
    admission.rows[key] = replace(admission.rows[key], request_id="r-42")

    _observe(proj, _proto_task("task-4", TASK_STATE_COMPLETED))

    payload = publisher.sent[-1].inline_payload
    assert payload is not None
    assert payload["a2aResponse"]["id"] == "r-42"


@pytest.mark.parametrize("blank", ["", "   "])
def test_a_single_pending_call_without_a_message_reads_input_required(blank: str) -> None:
    """交互项的说明文字为空或全空白时，等待状态消息正文取 `Input required`——照上游
    `A2AAgentExecutor.statusMessage`（`isBlank` 即取它）。此前退回那一帧的投影 JSON（空串）
    或原样发空白（全空白），两者都不是上游的形态。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import wait_status_event
    from agent_runtime.domain.interrupt_anchor import PendingToolCall
    from agent_runtime.domain.result import QueryChunk

    chunk = QueryChunk.of_interrupt(
        content='{"tool_call_id": "call-A"}', interaction_id="call-A",
        pending_call=PendingToolCall("call-A", "readFile", message=blank),
    )
    message = wait_status_event([chunk], task_id="t", context_id="c").status.message
    assert [part.text for part in message.parts] == ["Input required"], message


@pytest.mark.parametrize("not_blank", [" ", "  ", "\u0085"])
def test_characters_java_does_not_treat_as_blank_are_kept_as_the_wait_text(not_blank: str) -> None:
    """只由不换行空格（U+00A0、U+2007、U+202F）或 U+0085 组成的说明文字原样作正文：Java
    `String.isBlank` 按 `Character.isWhitespace` 判，这些字符不算空白，上游照发。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import wait_status_event
    from agent_runtime.domain.interrupt_anchor import PendingToolCall
    from agent_runtime.domain.result import QueryChunk

    chunk = QueryChunk.of_interrupt(
        content='{"tool_call_id": "call-A"}', interaction_id="call-A",
        pending_call=PendingToolCall("call-A", "readFile", message=not_blank),
    )
    message = wait_status_event([chunk], task_id="t", context_id="c").status.message
    assert [part.text for part in message.parts] == [not_blank], message

    # 同一等待点的总线投影帧正文与状态消息一致，不因 Python `strip` 把它们当空白而丢掉
    proj, admission, publisher, _ = _projector()
    admission.add("t-1", "task-nb", EventFamily.INVOCATION)
    _observe(proj, _proto_task("task-nb", TASK_STATE_INPUT_REQUIRED, message))
    frame_message = _waiting_message(publisher.sent[-1].inline_payload)
    assert [part.get("text") for part in frame_message["parts"]] == [not_blank], frame_message
