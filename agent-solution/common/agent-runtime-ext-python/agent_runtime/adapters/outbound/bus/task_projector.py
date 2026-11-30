# coding: utf-8

"""Task 状态观察与投影：Task 进入等待输入或终态时，主动发总线投影。

## 它补的是三条 MUST

权威 `Technical-AF/docs/develop/02-features/`CL-3a3e359ed7d7``
（Task 进入 `INPUT_REQUIRED` 时必须发对应投影）、`:196`（**必须作为响应事件投影出现，
不能只作为 Task 查询结果存在**）、`:51`（完成、失败、取消或拒绝后必须发终态投影）。

修前：这三类投影只在**同步应答**路径上发（查询→响应、取消→终态），等待输入零处产生。
调用方于是收不到任何主动通知、只能轮询——而 `:196` 明禁那种形态，因为它根本不知道
该什么时候开始轮询。

## 形态照上游

上游 `agent-service-bus-consumer` 的两件：`a2a/ProjectingTaskStore.java` 包装标准
`TaskStore`、`save` 之后调观察者；`a2a/TaskStoreProjectionPostProcessor.java` 的
`project` 把 Task 状态翻成投影类别。本件逐项对齐，包括状态映射表、族的来源、
租户的取法、事件标识的构造、revision 的三级回落。

## 为什么 revision 必须进事件标识

同一个 Task 会多次进入等待输入——多轮交互（`FEAT-008` 的
`WORKING → INPUT_REQUIRED → WORKING`）是常态。事件标识不含 revision 时，
第二轮的投影会被第一轮的发布记录挡下，**调用方只收到第一次的通知，此后每一轮都静默**。
上游把它放进摘要正是为此。
"""
from __future__ import annotations

import hashlib
import logging
import time
from collections import OrderedDict
from typing import Any, Awaitable, Callable, Optional

from agent_runtime.adapters.bus_wire import state_name, streaming_event, terminal_facts
from agent_runtime.adapters.task_state_mapping import kind_of_state
from agent_runtime.application.bus_projection_relay import BusResponseRelay
from agent_runtime.domain.bus.admission import AdmissionState
from agent_runtime.domain.bus.event_types import ProjectionKind
from agent_runtime.domain.bus.projection import BusProjection, ProjectionOrderViolation
from agent_runtime.ports.bus import ObservedTask

_logger = logging.getLogger(__name__)


class ProjectingTaskStore:
    """包装标准任务存储：`save` 之后调观察者。

    **先落盘再观察，顺序不可调换**：反过来时投影发出去了而 Task 还没落盘，
    调用方拿着投影里的标识去查会查不到。

    **观察者抛出不牵连落盘**：投影是可观察面，它坏了不该让 Task 写不进去——
    那会把一个投影通道的故障变成整条执行链路的故障。
    """

    def __init__(
        self,
        inner: Any,
        *,
        observer: Callable[[Any], Awaitable[None]],
        tenant_of: Optional[Callable[[str], str]] = None,
    ) -> None:
        self._inner = inner
        self._observer = observer
        #: 按任务标识回答「这个 Task 属于哪个租户」，未知返回空串。
        #: 不接则读这一侧完全透明——默认不改变任何既有行为。
        self._tenant_of = tenant_of

    async def save(self, task: Any, context: Any = None) -> None:
        _stamp_status(task)
        await self._inner.save(task, context)
        try:
            await self._observer(task)
        except Exception:  # noqa: BLE001  见类文档：观察者抛出不牵连落盘
            _logger.warning(
                "Task 状态投影失败，落盘不受影响：task=%s",
                getattr(task, "id", "?"), exc_info=True,
            )

    async def get(self, task_id: str, context: Any = None) -> Any:
        """读快照；**归属已知且与调用方租户不符时当作不存在**。

        **为什么核验落在这一层**：协议库的 `on_get_task` 只按标识取，不看
        `params.tenant`（`a2a-sdk 1.0.0 · server/request_handlers/default_request_handler.py`
        的 `DefaultRequestHandler.on_get_task`）。上游 Java 侧把归属核验交给了那一跳
        （桥接传 `params.tenant()` 进 `onGetTask`），而 Python 这一侧那条防线是空的——
        同一份设计在两个协议库上落地效果不同，`CL-080a2ff2b87f`／`:164` 的禁令因此落空。

        **不改存量键面**：任务快照的 Redis 键面是冻结的对外契约，往键里加租户
        会让存量写入的快照读不出来。故核验落在总线自己的包装件上。

        **归属未知时放行**：非经总线创建的 Task 没有归属记录，一律拒绝会把一整类
        既有可行的查询关掉。这一层的职责是「有信息就核验」，不是「没信息就当越权」。
        剩余那一面由宿主的鉴权层承担（详设 §13 已登记）。

        **返回 `None` 而不是抛**：协议库据此抛标准的任务不存在错误，
        与上游同语义（其跨租户判据期望的正是 `TASK_NOT_FOUND`）。
        抛自定义异常会让对外错误码与本 runtime 的其余路径不一致。
        """
        task = await self._inner.get(task_id, context)
        if task is None or self._tenant_of is None:
            return task
        caller = str(getattr(context, "tenant", "") or "")
        if not caller:
            # 上下文不带租户 → 不是总线路径，本核验不适用。
            # 当成「租户为空、与归属不符」会让本 runtime 的主路径全部读空。
            return task
        owner = self._tenant_of(task_id)
        if owner and owner != caller:
            _logger.warning(
                "跨租户读取被拒：task=%s 调用方租户=%s", task_id, caller
            )
            return None
        return task

    async def delete(self, task_id: str, context: Any = None) -> None:
        await self._inner.delete(task_id, context)

    def __getattr__(self, name: str) -> Any:
        """其余方法原样透传——包装件只在写这一侧加动作。

        **不逐个列举**：任务存储的方法面随协议库演进，漏一个就让那条路径
        在包装之后消失，而调用方要到运行期才发现。
        """
        return getattr(self._inner, name)


#: 两张自持映射各自的容量上限，与同包判重存储的默认容量同源
#: （`memory_store.DEFAULT_CAPACITY`）——两者的键都随任务增长、
#: 保留窗口应当同量级，否则先满的那个先失效，而失效方式各不相同。
DEFAULT_SELF_HELD_CAPACITY = 4096


class _BoundedMap(OrderedDict):
    """带容量上限、按最久未用逐出的映射。

    **为什么不用普通字典**：这两张映射的键随任务增长且没有终态清理点，
    普通字典会一直涨到进程重启。同包的准入存储早已用这套范式
    （容量 + 最久未用逐出），此处沿用，不另发明。

    **逐出必须留声音**：静默逐出会让两处行为悄悄改变——
    归属核验从「拦下」变「放行」，修订号从「递增」变「重号」。
    两者都不报错、都不留痕，只有把逐出记出来，运维才有机会看见容量不够。
    """

    def __init__(self, *, capacity: int, what: str) -> None:
        super().__init__()
        if capacity <= 0:
            raise ValueError(f"{what}容量须为正数，实为 {capacity}")
        self._capacity = capacity
        self._what = what

    def remember(self, key: str, value: Any) -> None:
        """记一条并把它移到最近使用端，必要时逐出最久未用的那条。"""
        if key in self:
            self.move_to_end(key)
        self[key] = value
        while len(self) > self._capacity:
            evicted, _ = self.popitem(last=False)
            _logger.warning(
                "%s已满（上限 %d），逐出最久未用的一条：任务=%s。"
                "该任务后续行为将退回无记录时的路径",
                self._what, self._capacity, evicted,
            )

    def recall(self, key: str, default: Any = None) -> Any:
        """取一条并把它移到最近使用端——读也算使用，否则长任务会被先逐出。"""
        if key not in self:
            return default
        self.move_to_end(key)
        return self[key]


class TaskStateProjector:
    """把观察到的 Task 状态翻成总线投影。"""

    def __init__(
        self,
        *,
        admission: Any,
        publisher: Any,
        projections: Any,
        now: Optional[Callable[[], float]] = None,
        capacity: int = DEFAULT_SELF_HELD_CAPACITY,
        relay: Optional[BusResponseRelay] = None,
    ) -> None:
        self._admission = admission
        #: 发布中继（待修清单 N100）。不传即按记录存储与发布端建一个；装配期传进来则与用例层共用。
        self.relay = relay or BusResponseRelay(store=projections, publisher=publisher)
        self._now = now or time.time
        #: 受理时记下的「任务标识 → 租户」。**标准入口建的 Task 没有租户字段**
        #: （`FEAT-001` 的 Task 表面只有 id 与 contextId），故这条回落是常态路径。
        #:
        #: **有界**：键随任务增长且无终态清理点，故按容量最久未用逐出。
        #: 逐出的后果是归属由「已知」变「未知」，而未知一律放行——
        #: 那是安全防线的静默失效，故逐出会记警告。
        self._task_tenants = _BoundedMap(capacity=capacity, what="任务归属映射")
        #: revision 的自增回落。状态无时间戳、metadata 也没有时用它。
        #:
        #: **有界**：同上。逐出的后果是同一任务再来事件时从头编号，
        #: 而下游按「租户+任务+种类+修订号」判重——重号会被当成旧事件丢弃。
        #: 故容量须不低于判重存储的保留窗口，两者同源取值。
        self._fallback_revisions = _BoundedMap(capacity=capacity, what="修订号回落表")
        #: 任务存储，供 `project_current` 回读。装配期经 `attach_task_store` 接上。
        self._task_store: Optional[Any] = None

    def remember_tenant(self, task_id: str, tenant_id: str) -> None:
        """受理时记下这个 Task 属于哪个租户。"""
        if tenant_id:
            self._task_tenants.remember(task_id, tenant_id)

    def attach_task_store(self, store: Any) -> None:
        """接上任务存储，供 `project_current` 回读。装配期调用一次。"""
        self._task_store = store

    async def project_current(self, tenant_id: str, task_id: str) -> None:
        """按当前状态补投一次。

        **为什么需要它**：Task 的状态在执行期就落定了，而那时投影器可能还不知道
        这个 Task 属于哪个租户（标准入口建的 Task 没有租户字段），于是那一次落盘
        被跳过。受理完成后回读一次当前状态补投，把那个窗口补上。

        上游同法（`TaskStoreProjectionPostProcessor.projectCurrent`）。

        **拿不到存储时静默返回**：本方法是补漏，不是主路径——主路径是
        `ProjectingTaskStore` 在每次落盘时调 `observe`。
        """
        store = getattr(self, "_task_store", None)
        if store is None:
            return
        self.remember_tenant(task_id, tenant_id)
        try:
            # **不能传 `None` 上下文**：协议库的存储视图要读 `context.user`，
            # 传空即 `'NoneType' object has no attribute 'user'`——而这个异常被
            # 下面的 `except` 吞成一句日志，表现为「补投悄悄什么都没做」。
            # 与控制面桥同法（`a2a_bridge._call_context`）。
            from a2a.server.context import ServerCallContext  # noqa: PLC0415

            task = await store.get(task_id, ServerCallContext())
        except Exception:  # noqa: BLE001  回读失败不该让受理路径失败
            _logger.warning("补投时回读 Task 失败：task=%s", task_id, exc_info=True)
            return
        if task is not None:
            await self.observe(task)

    async def observe(self, task: ObservedTask) -> None:
        """观察一次 Task 状态；是投影时机就发。"""
        kind = kind_of_state(getattr(getattr(task, "status", None), "state", None))
        if kind is None:
            return

        task_id = str(getattr(task, "id", "") or "")
        tenant_id = self._tenant_of(task, task_id)
        if not tenant_id:
            # **两处都取不到租户就不投影**（`CL-080a2ff2b87f`）：投影带错租户等于把一个
            # 租户的任务状态发给另一个租户的订阅方，那比不发严重得多。
            # **只记调试级**（上游 `findAdmission` 取不到租户即静默返回空）：执行期间标准入口分配的任务标识还没写回
            # 准入记录、HTTP 直连建的 Task 本就不属于总线，这两种常态每次都会走到这里；记告警级会让每次阻塞调用
            # 都留一条告警（待修清单 N111）。
            _logger.debug("Task 状态投影缺租户，跳过：task=%s", task_id)
            return

        record = await self._admission.find_by_task_id(tenant_id, task_id)
        if record is None:
            # **没有准入记录就不投影**：那个 Task 不是本 runtime 经总线建的。
            # HTTP 直连建的 Task 也经过同一个存储，给它发总线投影会让一个
            # 从未经总线来过的调用凭空收到事件。上游同法。
            return

        revision = self._revision_of(task, task_id)
        event_id = _event_id(tenant_id, task_id, kind.value, revision)
        projection = BusProjection(
            kind=kind,
            family=record.family,
            tenant_id=tenant_id,
            event_id=event_id,
            causation_message_id="",
            correlation_id=record.correlation_id,
            trace_id=record.trace_id,
            occurred_at=self._now(),
            task_id=task_id,
            inline_payload=_state_payload(kind, task, revision, record.request_id),
            revision=revision,
            # 回应发回创建请求的来源（上游 `project`：来源取准入记录的目标、目标取其来源；待修清单 N110）
            source_service_id=record.target_service_id,
            target_service_id=record.source_service_id,
            route_handle=record.route_handle,
            idempotency_key=record.key.idempotency_key,
        )
        # **经发布中继发**（待修清单 N100）：已发布即跳过，发布成功才标记，失败按退避重试
        # （上游 `TaskStoreProjectionPostProcessor.project` 交 `BusTaskProjectionCoordinator.project`）。
        # 发布失败不回滚 Task（`CL-19931501239d`）。
        try:
            await self.relay.project(projection)
        except ProjectionOrderViolation as exc:
            # 次序违规只记日志（上游 `TaskStoreProjectionPostProcessor.project` 捕获 `IllegalStateException` 同；待修清单 N102）
            _logger.warning("状态投影次序违规，跳过：task=%s kind=%s（%s）", task_id, kind.value, exc)
        except Exception:  # noqa: BLE001  记录存储不可用：上游同样只记日志
            _logger.warning("投影记录不可用，跳过本次状态投影：task=%s kind=%s", task_id, kind.value, exc_info=True)

    async def repair(self, tenant_id: str, limit: int) -> int:
        """对本租户已受理的准入记录按当前状态各补投一次，返回补投的记录数。

        上游 `TaskStoreProjectionPostProcessor.repair`，修复扫描调它。
        """
        repaired = 0
        for record in await self._admission.list_records(tenant_id, limit):
            if record.state is AdmissionState.ADMITTED:
                await self.project_current(tenant_id, record.task_id)
                repaired += 1
        return repaired

    def tenant_of_task(self, task_id: str) -> str:
        """按任务标识回答归属；未知返回空串。

        **供读路径的归属核验用**（`ProjectingTaskStore.get`）。那一侧手上只有标识，
        没有 Task 对象——`_tenant_of` 需要 Task 才能读 metadata，这里只查自持映射。

        **未知返回空串而不是抛**：非经总线创建的 Task 本就不在映射里，
        那是常态不是异常，调用方据空串放行。
        """
        return self._task_tenants.recall(task_id, "")

    def _tenant_of(self, task: Any, task_id: str) -> str:
        """租户来源：metadata 优先，回落到受理时记下的那个。

        **metadata 优先**是因为它随 Task 走、跨进程仍在；自持映射只在本进程内。
        """
        metadata = getattr(task, "metadata", None) or {}
        from_meta = metadata.get("tenantId") if hasattr(metadata, "get") else None
        if from_meta:
            return str(from_meta)
        return self._task_tenants.recall(task_id, "")

    def _revision_of(self, task: Any, task_id: str) -> int:
        """revision 的三级取法，逐条对齐上游 `persistedRevision`。

        1. 状态时间戳——它随每次状态推进变化，是最自然的版本号
        2. metadata 里的 `revision`
        3. 自增回落——前两者都没有时，至少保证同一个 Task 的两次观察不同号
        """
        timestamp = getattr(getattr(task, "status", None), "timestamp", None)
        # **按类型分别取**：协议库的状态时间戳是 protobuf `Timestamp`
        # （有 `seconds`／`nanos` 两个字段），不是浮点——`float()` 它会抛
        # `float() argument must be a string or a real number`，而那个异常
        # 在消费循环里被当成「毒消息」交回重投，表现为整条事件反复失败。
        # 判据用浮点构造替身，故两种都要认。
        seconds = getattr(timestamp, "seconds", None)
        if seconds is not None:
            nanos = getattr(timestamp, "nanos", 0) or 0
            millis = int(seconds) * 1000 + int(nanos) // 1_000_000
            if millis:
                return millis
        elif isinstance(timestamp, (int, float)) and timestamp:
            return int(float(timestamp) * 1000)
        metadata = getattr(task, "metadata", None) or {}
        raw = metadata.get("revision") if hasattr(metadata, "get") else None
        if isinstance(raw, (int, float)):
            return int(raw)
        if isinstance(raw, str) and raw.isdigit():
            return int(raw)
        current = self._fallback_revisions.recall(task_id, 0) + 1
        self._fallback_revisions.remember(task_id, current)
        return current


def _stamp_status(task: Any) -> None:
    """状态没带时间戳时补上当前时刻（上游 Java 协议库 `TaskStatus` 构造时缺省即取 `OffsetDateTime.now(UTC)`）。

    状态投影的修订号取状态时间戳（上游 `persistedRevision`），而 Python 协议库有写状态不带时间戳的路径：
    执行抛错时 `ActiveTask._mark_task_as_failed` 写的失败态即如此。没有时间戳时修订号回落到自增计数，
    小于此前等待输入投影的毫秒修订号，终态投影被次序约束判「修订号须递增」、只记日志跳过，调用方收不到终态。
    落盘前补上，修订号随状态落定，此后重读同一快照得同一个号。
    """
    status = getattr(task, "status", None)
    has_field = getattr(status, "HasField", None)
    if status is not None and callable(has_field) and not has_field("timestamp"):
        status.timestamp.GetCurrentTime()


def _event_id(tenant_id: str, task_id: str, kind: str, revision: int) -> str:
    """投影事件标识 = 摘要(租户 ∥ 任务标识 ∥ 类别 ∥ revision)。

    **四项缺一不可**：缺租户则两个租户的同名 Task 互相挡；缺类别则同一 Task 的
    等待输入与终态互相挡；**缺 revision 则多轮交互只有第一轮发得出**——
    那是本函数最容易写漏的一项，上游把它放进摘要正是为此。
    """
    seed = "\x00".join((tenant_id, task_id, kind, str(revision)))
    return "evt-" + hashlib.sha256(seed.encode("utf-8", errors="replace")).hexdigest()[:24]


def _state_payload(kind: ProjectionKind, task: Any, revision: int, request_id: object) -> dict:
    """状态投影的数据，逐字照上游 `TaskStoreProjectionPostProcessor.project`。

    字段为 `taskState`（协议枚举名）、`revision`、`a2aResponse`——终态走
    `terminalFacts`（只留标识、contextId 与不带消息的状态），
    等待输入走 `streamingEvent`（整个 Task，输入需求在状态消息里）；
    请求标识取准入记录里创建请求的那个。终态不带数据、等待输入带自拟字段时，上游编解码器解不开。
    沿革见台账 NAR-0269。
    """
    state = getattr(getattr(task, "status", None), "state", None)
    frame = terminal_facts(request_id, task) if kind is ProjectionKind.TERMINAL else streaming_event(request_id, task)
    return {"taskState": state_name(state), "revision": revision, "a2aResponse": frame}
