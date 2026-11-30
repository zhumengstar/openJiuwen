# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""自定义 REST 入口的续接状态：**复用标准 Task**，不自持私有登记。

权威 `CL-81951e981550` 逐字要求「必须复用标准 Agent 执行、**Task**、错误、取消、中断和租户
上下文，**不得建立私有执行链路或私有状态 owner**」；同文的 `CL-637f381ea25c` 要求本入口的
状态语义归一到标准入口。续接判定若依据入口适配器里的一张进程内表，两条入口各持一份、可独立
漂移：一个等待点经协议入口消费掉后，REST 侧那张表仍留着，下一条 REST 消息还会被当作续接。

形态照存量：存量 `dispatch.py` 由 Executor 按 `context.current_task.status.state` 判断是否为
INPUT_REQUIRED 续轮，`_ensure_task_mapping` 维护 conversation→task 绑定——判定在标准 Task 上，
路由只做绑定。上游同一口径：自定义 REST 桥（`CustomRestA2ATaskResolver.resolveTaskId`）按会话
找到处于要求输入的 Task 即续接，再交标准入口 `A2AAgentExecutor.execute`，后者同样按 Task 状态
判续接，存储里的中断值可有可无。

锚点读写复用 A2A 侧那一份：写入用 `chunk_mapper` 的中断状态消息形态、读回用它的
`recovery_point_from_task`——**两条入口读写同一个位置**，这正是「不得建立私有状态 owner」的
落点。同一轮多个中断同样用协议入口的合成件（`chunk_mapper.wait_status_event`）合成一个等待点、
一次写入（`remember_interrupts`），与 A2A 执行器同一条规则。

宿主没给任务存储时，本件不可用——那时续接**退回入口自持的有界登记表**，
并在装配期记一条告警。**不硬失败**：只起自定义 REST 一条入口、又不接任务存储的装配
是合法的（Task 生命周期本由协议入口那一侧承载）；但那种装配下
「复用标准 Task」这条 MUST 不成立，须让部署方看得见。沿革见台账 NAR-0185。
"""
from __future__ import annotations

import asyncio
import logging
import uuid
from collections.abc import Sequence
from contextlib import asynccontextmanager
from typing import Any, AsyncIterator, Optional

from a2a.types.a2a_pb2 import ListTasksRequest

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
    canceled_status_event,
    completed_status_event,
    failed_status_event,
    recovery_point_from_task,
    result_to_status_event,
    submitted_task,
    wait_status_event,
    working_status_event,
)
from agent_runtime.adapters.inbound.a2a.state_bridge import task_domain_state
from agent_runtime.adapters.inbound.rest.waiting_registry import BoundedWaitingRegistry
from agent_runtime.adapters.shadow import is_shadow
from agent_runtime.domain.bus.envelope import is_java_blank
from agent_runtime.domain.task.state_machine import TaskState, is_terminal
from agent_runtime.domain.waiting.continuation import can_continue

_logger = logging.getLogger(__name__)


class TaskStoreUnavailable(RuntimeError):
    """任务存储不可用——**与执行失败区分开的故障类型**。

    没有它时，存储故障在流式路径上与「智能体执行失败」不可区分：`router.py` 的出帧兜底
    （`except Exception` → 补失败终态帧）会把两者吞成同一种失败帧，「状态没落下去」对外
    表现成「智能体跑失败了」，而下一轮的续接语义已经被破坏。本类型让兜底能显式放过它——
    存储故障要作为存储故障可见。沿革见台账 NAR-0186。
    """


class ConversationTaskConflict(RuntimeError):
    """会话里已有的 Task 不允许本轮起轮：入口回 409，码与文案逐字取上游
    `CustomRestA2ATaskResolver.resolveTaskId` 的 `CustomRestFailure(409, …)`。

    同会话并发的第二个请求见到的是处于提交或工作中的 Task：复用它会让两个请求共用一个 Task，
    先结束的那个提前把另一个的 Task 结算掉（独立检视 2026-10-26 实测）。
    """

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


#: 起轮时会话里那一个非终态 Task 的状态 → 409 的码与文案（上游 `resolveTaskId` 同表）。
#: 要求输入的那一态是续接、复用它，不在表里。
_TURN_CONFLICTS = {
    TaskState.SUBMITTED: ("conversation_busy", "The conversation is currently processing another request"),
    TaskState.WORKING: ("conversation_busy", "The conversation is currently processing another request"),
    TaskState.AUTH_REQUIRED: ("conversation_not_resumable", "The conversation cannot be resumed with a normal input message"),
}
_UNRECOGNIZED_STATE = ("conversation_task_conflict", "The conversation task state is unrecognized")
#: 影子 Task 带了历史又不是终态：上游不认得它是什么，回冲突。
_UNRECOGNIZED_SHADOW = ("conversation_task_conflict", "The conversation contains an unrecognized active task")
_AMBIGUOUS = ("conversation_task_ambiguous", "The conversation contains multiple active tasks")

#: 按会话列举 Task 的每页条数（上游 `CustomRestA2ATaskResolver.PAGE_SIZE`）。
_PAGE_SIZE = 100


class _LockEntry:
    """一把会话串行化锁，连同它当前的使用者计数。

    ## 计数存在的唯一理由：判定「这条能不能删」

    锁表要收敛（否则每个来过的会话都留一把，进程活多久涨多久），而**收敛的判据
    不能是「旧不旧」**——旧的那把完全可能正被持有。判据只能是「还有没有人在用」，
    这需要一个计数。

    **计数在 `acquire` 之前加、`release` 之后减**：等在锁上的协程同样算使用者。
    只按 `Lock.locked()` 判会漏掉它们——那一瞬持有者刚释放、等待者还没被调度醒来，
    条目会被删掉，等待者醒来后写回的是一把已经不在表里的锁，
    而后来者建的是另一把。计数把这个窗口关上。

    **不需要加锁保护计数本身**：asyncio 是单线程事件循环，加减与判零之间没有
    `await`，不会被切走。
    """

    __slots__ = ("lock", "users")

    def __init__(self) -> None:
        self.lock = asyncio.Lock()
        self.users = 0


class RestTaskBinding:
    """会话 → 标准 Task 的绑定，以及基于 Task 状态的续接判定。

    **绑定表是进程内的**，与 Task 存储同档：默认装配下 Task 存储本身就是进程内的
    （`InMemoryTaskStore`），跨副本能力由部署方注入的存储决定，本件不额外承诺。
    这与既定裁定一致——权威 `CL-b08c474fc02d` 的 MUST 只到「当前实例内恢复」，
    我方根设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` 的 `§3.2` 据此裁定「等待点与等待截止不建」。
    **本件不是在建等待点，是在复用 Task 已有的状态**。
    """

    def __init__(self, task_store: Any, *, call_context: Any = None) -> None:
        self._store = task_store
        # **调用上下文不能是 None**：协议库的存储按上下文解析出的属主分区，
        # 传 None 时它在 `owner_resolver` 处直接抛属性错误。
        # 未注入时用系统上下文——与批次执行件装配处
        #（`bootstrap/remote_wiring.py` 的 `call_context`）同一条理由：
        # 开了认证的宿主须显式给，否则本入口写入的任务与请求链路写入的落在不同分区。
        # 沿革见台账 NAR-0187。
        self._context = call_context if call_context is not None else system_call_context()
        #: 会话 → 任务标识。**它只是寻址索引，不是状态**——「这个会话在不在等待」
        #: 由 Task 的状态回答，本表答不了；索引丢了最坏是重新起一个 Task。
        #: **有界**：中断后被放弃的会话走不到任何清理点（`_forget` 只在落终态时调），
        #: 无界时每个这样的会话都常驻一条。用同一个有界映射件，超限逐出最旧者。
        #: 沿革见台账 NAR-0188。
        self._task_ids: "BoundedWaitingRegistry[str, str]" = BoundedWaitingRegistry()
        #: 会话 → 串行化锁。**护的是「查不到就新建」那段读—改—写**：没有它时，同一会话的
        #: 两条并发消息各自查空、各自新建，同一会话下挂两个 `WORKING`，落败的那个悬到存储
        #: 过期为止；后续寻址取列举顺序里的第一个非终态任务，中断可能落在 A 上而续接读到 B。
        #:
        #: **只护同实例内**。存量在跨副本这一层用的是 Redis 原子写（存量 `dispatch.py` 的
        #: `probe_generate` 里 `set_nx(conv_task_key, …)`），而根设计 `L2-overview.md` §3.2
        #: 已裁定「会话绑定键不建」，本件够不着那个键面；跨副本的同会话并发登记为已知限制，
        #: 见 `internal/ledger/ISSUE-LEDGER.md`。「实例内 async 并发」是「状态外置」原则
        #: 明写要支撑的形态（`L2-overview.md` §1），本锁正是护它那一半。
        #:
        #: **用完即删，不设容量上限**，与上面的索引表相反：索引表丢一条只是退化为一次新查询，
        #: 锁表丢一条则互斥当场消失——按容量逐出最旧者且读取不刷新位置时，被逐出的恰可能是
        #: 正被持有的那一把。条目在最后一个使用者退出临界区时删除，**不依赖任何清理点被
        #: 走到**；表的规模收敛于当前在途的会话数，由并发本身封顶，不随历史会话数增长，
        #: 且不以丢掉在用的条目为代价。沿革见台账 NAR-0189。
        self._locks: "dict[str, _LockEntry]" = {}
        #: **终态写入的单写者串行表**，与会话锁分开。
        #:
        #: 会话锁管的是「一轮的临界区」，落终态按既定判据不进那把锁
        #: （`test_session_lock_survives_pressure.py` 的
        #: `test_settling_a_turn_does_not_drop_a_lock_another_turn_is_holding`
        #: 构造的正是「另一轮停在临界区里」，纳进同一把锁即挂死）。
        #: 而终态互相覆盖的窗口只能靠互斥消掉——落终态与取消都在这把锁内
        #: 「读新鲜快照 → 判终态 → 写」，先到的那个终态是结论。
        #:
        #: **锁序恒为 会话锁 → 终态锁**（取消持会话锁时再取它，落终态只取它），无环。
        self._terminal_locks: "dict[str, _LockEntry]" = {}

    async def recovery_point(self, conversation_id: str) -> Optional[str]:
        """该会话若处于可续接状态，返回续接锚点（取不到锚点时为空串）；不可续接返回 None。

        **判据是 Task 的状态**，经领域层的 `can_continue` 判定——
        与协议入口 `adapters/inbound/a2a/executor.py` 走的是同一条规则：上游
        `A2AAgentExecutor.execute` 在 Task 处于要求输入时走续接，存储里的中断值可有可无。
        **「可续接」与「有锚点」分开返回**：两者合成一个串时，不带锚点的等待点会被入口当成
        新请求，与协议入口不一致。沿革见台账 NAR-0190。
        """
        task = await self._task_of(conversation_id)
        if task is None:
            return None
        state = task_domain_state(task)
        if state is None or not can_continue(state):
            return None
        return recovery_point_from_task(task)

    async def permission_pending(self, conversation_id: str) -> dict[str, str]:
        """该会话当前挂起的**权限确认**待决清单 `{调用标识: 中断种类}`（详设 §4.6.4/T87）。

        **必须在 `begin_turn` 之前调用**：`begin_turn` 会把 Task 的状态消息覆盖成工作中，
        之后再读，中断值已经被换掉，清单必空——而空清单会让确认载荷通不过来路校验，
        表现为「用户点了允许、系统当普通续接处理」。

        取法照详设：`permission_pending_from_task` 从**存储里的 Task** 取中断值再交领域层
        `permission_pending_of` 解析；客户端带来的同名键不采信。没有 Task、或 Task 不可
        续接时返回空映射（该形态下没有确认可受理）。
        """
        from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
            permission_pending_from_task,
        )

        task = await self._task_of(conversation_id)
        if task is None:
            return {}
        return permission_pending_from_task(task)

    async def remember_interrupt(
        self, conversation_id: str, chunk: Any, *, turn_cancelled: bool = False
    ) -> None:
        """只有一个中断的轮次：等同于 `remember_interrupts` 传入单元素序列。"""
        await self.remember_interrupts(conversation_id, (chunk,), turn_cancelled=turn_cancelled)

    async def remember_interrupts(
        self, conversation_id: str, chunks: Sequence[Any], *, turn_cancelled: bool = False
    ) -> None:
        """把**一轮收齐的全部中断**合成一个等待点记到**标准 Task** 上；每轮只调一次。

        状态推到要求输入，提示与中断键写进状态消息。**状态消息的构造复用协议入口那一份**——
        两条入口写的是同一个位置、同一种形态，读回时才可能互相读懂；另起一套等于把私有状态
        换个地方放：

        - 只有一个中断：`chunk_mapper.result_to_status_event`，与 A2A 执行器对一个中断的一轮
          同一份规则（`chunk_mapper._wait_point`）；端侧工具等待点写进 Task 的正文因此是说明文字
          （`Client tool invocation required: <工具名>`，空白时 `Input required`）
        - 多于一个：`chunk_mapper.wait_status_event`，与 A2A 执行器同一个合成件——上游
          `JiuwenCoreAgentHandler.streamQuery` 把一轮的中断收齐、经 `normalizeInterrupts`
          只发一次，自定义 REST 桥（`CustomRestA2ABridge.executeBlocking`／`executeStream`）
          经 `requestHandler.onMessageSend`／`onMessageSendStream` 走同一个执行器，形态相同

        按帧各写一次会让后写的覆盖先写的：Task 上只剩最后一个提示，续接被绑到最后一个锚点。

        Task 不存在则新建——REST 请求可能是该会话的第一次调用，
        那时协议入口那边还没有为它建过 Task。

        **寻址口径是「任意非终态」**，不是「可续接」：本轮开始时 `begin_turn` 已把
        Task 推到 `WORKING`，用可续接口径找不到它，于是会另建一个 Task ——
        同一会话下挂两个，而中断落在新的那个上、`WORKING` 那个永远悬着。沿革见台账 NAR-0191。
        """
        async with self._lock_for(conversation_id):
            task = await self._task_of(conversation_id, continuable_only=False)
            # **拿不到可寻址 Task 时新建一个**——这是首次中断的正常路径：
            # 该会话还没经过 `begin_turn`，本来就没有 Task。
            #
            # 曾一度改成「拿不到就不落」，理由是「取消之后不该凭空造出活跃状态」。
            # 那条理由本身成立，但它**把两种 `None` 混为一谈**：一种是会话已被终结，
            # 一种是会话从没建过 Task。改完之后首次中断整条路径失效，
            # 八条判据当场转红（`test_rest_cancel_advances_task_state.py` 一类的
            # 前提断言直接落空：「中断没有落下 Task」）。
            #
            # 已终结那一种由下面的终态守卫拦，**不该由「找不到」来兼职**：
            # `cancel` 与本方法持同一把会话锁，取消要么尚未发生、要么已经完成，
            # 中间态看不到；已完成时 Task 仍在存储里（`cancel` 只解除索引、不删），
            # 寻址得到、终态守卫拦下。
            if task is None:
                # **建新的之前先问一句：这一轮是不是已经被取消了。**
                #
                # `_task_of` 用 `_accepts` 过滤，其判据是 `not is_terminal(state)`——一个
                # `CANCELED` 的 Task 在缓存路径与存储列举路径**都被滤掉**，这里拿到的 `None` 与
                # 「会话从没建过 Task」完全同形。若据此另建一个并把中断落上去，取消落在旧 Task、
                # 中断锚点落在新 Task，**同一会话下 Task 分叉**，会话仍显示为要求输入态。会话锁
                # 只保证两侧不交错，挡不住「取消跑完之后中断另造一个」，**两处缺一不可。**
                #
                # **依据由入口层给，不在本层查**。本层能拿到的两样都分辨不出来：进程内索引表是
                # 有界逐出的缓存，越过容量即失效；按会话向存储列举也不行——「本轮刚被取消」与
                # 「上一轮已完成、来了新消息」在存储上同形（都是一个终态 Task），而两者要求相反
                # （前者不建、后者必须另建，判据 `test_rest_binding_survives_restart.py`）。
                # 真正的分辨依据是「这一轮有没有被取消」，那是**本轮请求内的事实**，
                # 只有入口层手里的协作式取消报告知道。故由调用方传入。
                #
                # 编排层在每一帧让出之前把句柄的取消事实同步反映给报告（`application/serve.py`
                # 的 `stream_query`），故两条入口读到的是同一个事实。它在流式路径上也不恒为假：
                # 远端委派屏障未满足时（同文件的 `_forward`），中断帧不经中继循环的取消判断即产出。
                # 沿革见台账 NAR-0192。
                if turn_cancelled:
                    _logger.info(
                        "本轮已被取消，中断锚点不再落、也不另建：会话=%s", conversation_id
                    )
                    return
                task = submitted_task(
                    task_id=self._new_task_id(conversation_id),
                    context_id=conversation_id,
                )
            # **已终结的 Task 不得被推回要求输入态**。
            #
            # 寻址得到不等于可写：取消端点推完终态后不删 Task，本方法的
            # `_task_of(continuable_only=False)` 仍可能经会话索引之外的路径拿到它；直接推进会写出
            # `WORKING → CANCELED → INPUT_REQUIRED`——**取消之后会话回到等待输入**。
            # **回源一次再判**：`_task_of` 可能返回取消发生之前读到的那份快照，
            # 据它判定会放行一次已经终结的 Task。按标识重新取，拿到的是当前事实。
            # 沿革见台账 NAR-0193。
            fresh = await self._get(task.id)
            state = task_domain_state(fresh if fresh is not None else task)
            if state is not None and is_terminal(state):
                _logger.info(
                    "Task 已是终态（%s），中断锚点不再落：会话=%s",
                    state, conversation_id,
                )
                return
            if fresh is not None:
                task = fresh
            event = _wait_event(chunks, task_id=task.id, context_id=conversation_id)
            if event is None:  # 非中断帧不该走到这里；不静默改状态
                return
            # **写入前再判一次终态**。上面那次判定与这里之间隔着 `result_to_status_event`
            # 与存储回源，而**存储的读写本身就是让出点**——取消可以在这个窗口里完成，写出
            # `WORKING → CANCELED → INPUT_REQUIRED`，取消之后会话仍处于要求输入态。
            #
            # 判两次不是冗余：第一次省掉无谓的构造，第二次才是那道闸。沿革见台账 NAR-0194。
            latest = await self._get(task.id)
            if latest is not None:
                latest_state = task_domain_state(latest)
                if latest_state is not None and is_terminal(latest_state):
                    _logger.info(
                        "写入前复查发现 Task 已终态（%s），中断锚点不落：会话=%s",
                        latest_state, conversation_id,
                    )
                    return
                task = latest
                self._advance(task, event.status)
            else:
                self._advance(task, event.status)
            await self._save(task)

    async def cancel(self, conversation_id: str) -> None:
        """把该会话的 Task 推到取消终态——收到取消时调用；寻址索引保留（见方法末尾的说明）。

        自定义 REST 这一侧没有别的取消链路推进 `CANCELED`：`chunk_mapper.canceled_status_event`
        的唯一调用点是协议库的 `AgentExecutor.cancel` 回调（`adapters/inbound/a2a/executor.py`），
        只有 A2A 的 `CancelTask` 走得到，REST 的 `/cancel` 不经过它。不在这里推终态，权威
        `CL-9aaf216e24fc` 的 MUST「必须保留标准取消或中断语义」与 `CL-81951e981550`「必须复用
        标准……取消……」都落空。存量在同一端点同样写终态（存量 `executor.py` 的 `run_agent` 的
        `cancel_task` 取到根任务标识后 `update_task_status(task_id, "CANCELED")`）。

        **只推终态，不承诺强制中断**：同条 MUST 的后半是「**不得承诺强制中断**底层模型、HTTP
        或框架阻塞调用」。本方法只改 Task 状态；真正叫停在途执行的是编排层的
        `cancel_active`（置取消标志 + 通知处理器），二者分工不变。

        Task 不存在时是空操作——取消可能在执行刚结束时到达。

        **寻址不看是否可续接**：只认 `INPUT_REQUIRED` 的口径会让正在 `WORKING` 的 Task
        取消不到，而端点仍回 `cancel_requested`——对外说取消了、实际没有。存量同端点不看状态。

        **这段必须在会话锁内**：取消与中断锚点写的是同一个 Task，而存储的每一次读写都是让出点；
        中断锚点那一侧「读状态 → 判非终态 → 写 `INPUT_REQUIRED`」中间隔着两次让出，取消可以
        整个挤进去，写出 `WORKING → CANCELED → INPUT_REQUIRED`——客户端调了取消，会话却停在
        要求输入态。在中断锚点那一侧逐层加复查堵不住（复查与写入之间仍有让出点），**唯一能消掉
        这个窗口的是让两侧互斥**。沿革见台账 NAR-0195。
        """
        async with self._lock_for(conversation_id):
            # **终态写入再套一层单写者串行**：会话锁挡不住落终态那一侧——它按既定
            # 判据不进会话锁。两个终态写入方在这把锁内串行，先到的那个是结论。
            async with self._terminal_lock_for(conversation_id):
                task = await self._task_of(conversation_id, continuable_only=False)
                if task is not None:
                    self._advance(task, canceled_status_event(
                        task_id=task.id, context_id=conversation_id
                    ).status)
                    await self._save(task)
        # **不解除索引**——留着它指向那个终态 Task：解除它会让下一轮 `_task_of` 多查一次存储。
        # 正确性不挂在索引上（它是有界逐出的缓存，并发越限即失效）：在途中断能否被拦住，
        # 依据是入口层传入的 `turn_cancelled`，取自本轮请求内的协作式取消报告。
        #
        # 留着不会让它被误当续接：续接判定走 `_task_of(continuable_only=True)`，
        # 其 `_accepts` 只认 `INPUT_REQUIRED`，终态一律不接。
        # 也不会泄漏：下一轮 `begin_turn` 的 `_new_task_id` 覆盖同一个键。沿革见台账 NAR-0196。

    async def begin_turn(self, conversation_id: str) -> str:
        """本轮执行开始：把该会话的 Task 推到 `WORKING`，**返回它的标识**。

        Task 不存在则先建。

        **返回标识而不是 `None`**：调用方要把它写进请求上下文，
        否则 `ctx.task_id` 恒空——远端委派批次拿不到父任务标识，
        FEAT-027 的投射轨在这条入口上一帧都产不出来，
        而对外表现是「一切正常，只是看不到下游的踪迹」。

        权威依据：`CL-435fc9704bee` 的 MUST「同一 Task 必须支持顺序发生多轮
        `WORKING -> INPUT_REQUIRED -> WORKING`」；同文的 `CL-d6334b90d7af` MUST 禁止新消息
        「隐式续接旧的 `INPUT_REQUIRED` Task」；`CL-637f381ea25c` MUST 要求自定义 REST 入口的
        **状态**语义归一到标准入口。缺这一步，会话只要中断过一次，那个 `INPUT_REQUIRED` 就一直
        留着，此后每一条新消息都被当成对它的续接、用旧锚点走 `resume_query`——用户问的新问题被
        送进另一条执行路径，窗口长达 Task 的整个存活期。

        与协议入口归一：`agent_runtime/adapters/inbound/a2a/executor.py` 的 `execute` 无条件发
        `WORKING`，照上游 `A2AAgentExecutor.execute` 的 `startWork()` 在 `if` 之外。存量同样在
        续轮开写 `WORKING`（存量 `remote_agent_handler.py` 的 `_emit_delegate_step_boundary`）。

        **新轮与续接轮都推**——与上游同形；续接轮的锚点已由 `_advance` 存进 history，
        不会因此丢失。沿革见台账 NAR-0197。
        """
        async with self._lock_for(conversation_id):
            #: 照上游 `resolveTaskId` 读完该会话所有页再判（`_resolve_turn_task`）：只有唯一活跃且要求输入的
            #: Task 能被新一轮接上，其余活跃情形回 409、不复用。会话锁只把起轮串行化，不替代这一判定。
            task = await self._resolve_turn_task(conversation_id)
            if task is None:
                task = submitted_task(
                    task_id=self._new_task_id(conversation_id), context_id=conversation_id
                )
            self._advance(task, working_status_event(
                task_id=task.id, context_id=conversation_id
            ).status)
            await self._save(task)
            return task.id

    async def settle_turn(
        self, conversation_id: str, *, interrupted: bool, failed: bool
    ) -> Optional[TaskState]:
        """本轮执行结束：落终态，**返回结算后的 Task 状态**（找不到 Task 时返回空）。

        返回值给同步信封的投影用（Feat-Func-022b §4.7）：信封里的状态必须与外置 Task 一致，
        不能由接入层再推一份，否则会分叉（取消途中投完成态、同轮先中断后失败投失败态）。

        - 产生新中断：终态不动——`remember_interrupt` 已落 `INPUT_REQUIRED`，那是本轮的终点；
        - 失败：`FAILED`——存量 `dispatch.py` 的 `run()` 捕获异常后入队失败状态事件，
          协议入口这一侧亦然；
        - 正常完成：`COMPLETED`——权威 `CL-8b5e5539bc9c`「以 completed/failed/canceled 或
          interrupted 类状态收束」。

        **失败落 `FAILED` 而不是退回等待态**：退化路径（未接任务存储）的 `_settle_waiting`
        对失败保留原锚点、让客户端再试，那是入口自持登记表的自造语义；接了标准 Task
        之后按 `CL-637f381ea25c` 归一到标准入口，而标准入口与存量在失败时都落终态。

        Task 不存在时是空操作——该会话本轮没有落过任何状态（例如探针请求）。沿革见台账 NAR-0198。
        """
        if interrupted:
            return TaskState.INPUT_REQUIRED
        # **本段不进会话锁的临界区**：落终态与同会话另一轮的临界区并行，纳进同一把锁就要等
        # 那一轮放锁，而那一轮停在临界区里时即挂死（判据
        # `test_settling_a_turn_does_not_drop_a_lock_another_turn_is_holding`）。
        #
        # 但**旧快照不能用来判转移**：`_advance` 的终态拒绝看的是手里这个对象的状态，
        # 而这里拿到的可能是取消发生之前的 `WORKING`，`WORKING → COMPLETED` 从它看完全合法，
        # 于是出现 `WORKING → COMPLETED → CANCELED` 的反向序列——**本轮已正常完成、终答已发给
        # 客户端，Task 却显示成取消**。在这里补一次回源再判也堵不上：回源那一次 `await` 本身
        # 就是新的让出点，判定与写入之间隔着的让出点，正是竞态发生的地方。
        #
        # **消掉窗口的是终态写入锁，不是条件写**：根设计明文不做比较并写入
        # （总体设计 §8.2），故改由「落终态与取消走同一个单写者串行」——
        # 读、判、写整段在 `_terminal_lock_for` 内完成，锁内那次读拿到的是新鲜快照。
        # 它与会话锁分开：落终态按既定判据不进会话锁（见上），而两把锁的持有顺序
        # 恒为 会话锁 → 终态锁（取消那一侧），无环。沿革见台账 NAR-0199。
        async with self._terminal_lock_for(conversation_id):
            # **先把已知标识取出来**：`_task_of` 未命中时会把进程内索引那一条清掉
            # （见 `_task_from_store`「缓存命中也要过同一道过滤」），而并发取消落终态
            # 之后正是「未命中」——不先取，下面就查不到那个站住的终态 Task 了。
            known_task_id = self._task_ids.get(conversation_id)
            task = await self._task_of(conversation_id, continuable_only=False)
            if task is None:
                # 两种情形同形：该会话本轮没落过任何状态（探针请求），
                # 或**并发的取消已经先落了终态**——`_task_of` 按 `not is_terminal`
                # 过滤，终态 Task 与「从没建过」在这里长得一模一样。
                #
                # 后者要把**站住的那个终态**返回去：返回值喂同步信封的状态投影，
                # 投一个没站住的状态正是 issue #152 修掉的那类分叉（信封说完成、
                # Task 是取消）。**竞态输掉的一侧要如实报出赢的那个。**
                return await self._settled_state_of(known_task_id)
            event = (
                failed_status_event(task_id=task.id, context_id=conversation_id)
                if failed
                else completed_status_event(task_id=task.id, context_id=conversation_id)
            )
            self._advance(task, event.status)
            await self._save(task)
        # 终态之后该会话不再有活跃 Task，寻址索引与串行化锁一并解除——
        # 留着索引会让下一轮的 `_task_of` 多查一次存储，留着锁则每来过一个会话就多一把。
        self._forget(conversation_id)
        return TaskState.FAILED if failed else TaskState.COMPLETED

    async def fail_started_turn(self, conversation_id: str, task_id: str) -> bool:
        """起轮之后、处理器执行之前失败：**只把本轮起的那个 Task**（`begin_turn` 返回的标识）结算成失败。

        不按会话重选「当前非终态 Task」：本轮在登记阶段停住期间，同会话可能已被取消、再起了新一轮（单实例
        即可发生），按会话选会把正在执行的新一轮错写成失败（全量检视 2026-10-30 实测）。该标识已终态或
        读不到即不写，返回是否写了。与落终态同走终态写入锁。
        """
        async with self._terminal_lock_for(conversation_id):
            task = await self._get(task_id)
            if task is None or not self._accepts(task, continuable_only=False):
                return False
            self._advance(task, failed_status_event(task_id=task.id, context_id=conversation_id).status)
            await self._save(task)
        if self._task_ids.get(conversation_id) == task_id:
            self._forget(conversation_id)
        return True

    # ── 内部 ────────────────────────────────────────────────────────

    async def _task_of(
        self, conversation_id: str, *, continuable_only: bool = True
    ) -> Optional[Any]:
        """找回该会话当前的 Task。**真相源是任务存储的会话索引，不是进程内表。**

        `continuable_only` 决定寻址口径，见 `_task_from_store`：续接判定要可续接的那个，
        状态推进与取消要任意非终态的那个。

        只靠进程内表时，进程重启后表为空：正处于中断等待中的会话，下一条消息被当作全新查询，
        而那个中断的 Task 仍以 `INPUT_REQUIRED` 留在存储里，中断时还会另建一个 Task。存量在这一点
        上是跨重启、跨副本的（存量 `task_state_manager.py` 的
        `CONV_TASK_KEY = "session:{}:a2a_task_id"`，`dispatch.py` 的 `probe_generate` 在 Redis
        未命中时还从数据库回源）。

        用已有的会话索引，**不新建任何键**：`adapters/inbound/a2a/task_store.py` 有会话索引与
        `list(context_id=…)`（走索引前缀而非全量扫描），上游用的也是这条
        （`A2AEnabledServeOrchestrator` 的
        `taskStore.list(ListTasksParams.builder().contextId(conversationId).build())`），故根设计
        `L2-overview.md` §3.2「会话绑定键、请求缓存键不建」的裁定不受触碰。

        进程内表只是缓存（省一次列举往返）：命中即用，未命中就查存储，存储也没有时才是真的没有。
        存储不支持列举（未注入或替身）时回落到进程内表。

        **缓存命中也要过同一道过滤**（`_accepts`，两条路径共用）：缓存里的标识只是寻址捷径，
        不携带「它仍然可用」这个含义。命中即返回的话，副本 B 已把 Task 落成 `COMPLETED`、副本 A
        的缓存仍指向它，A 的下一轮会把它推回 `WORKING`；单进程内协议入口的 `CancelTask` 之后同理。
        领域状态机明文禁止终态再转移（`state_machine.py` 的 `check_transition`），存量在同一位置
        同样拒写（存量 `task_state_manager.py` 的 `update_task_status`），并在上一轮已终态时重建
        新 Task。沿革见台账 NAR-0200。
        """
        task_id = self._task_ids.get(conversation_id)
        if task_id:
            task = await self._get(task_id)
            if task is not None and self._accepts(task, continuable_only=continuable_only):
                return task
            # 缓存指向的 Task 已不合用——只在它**已终态、读不到或认不出**时解除这条捷径，
            # 否则每一轮都要白查一次存储，且下游会误以为该会话仍绑着它。
            # **仍非终态（工作中）的不解除**：续接资格查询（`continuable_only=True`）读到工作中的 Task 只是
            # 「这轮不能续接」，不是「会话没有 Task」；数据库档没有会话索引，解除之后起轮把正忙的会话判成空会话、
            # 在工作中的 Task 旁另起一个，取消也找不到它（全量检视 2026-10-30 实测）。
            if task is None or not self._accepts(task, continuable_only=False):
                self._task_ids.pop(conversation_id, None)
        return await self._task_from_store(
            conversation_id, continuable_only=continuable_only
        )

    @staticmethod
    def _accepts(task: Any, *, continuable_only: bool) -> bool:
        """这个 Task 合不合本次寻址的口径——**两条寻址路径共用的唯一判定**。

        续接要「可续接」（仅 `INPUT_REQUIRED`），状态推进与取消要「任意非终态」。
        状态翻译不出来时不接受：无从判定不等于可用，而这条路径的下一步是写状态。
        **影子 Task 一律不接受**：它是远端委派的内部记账，不是会话的 Task；续接判定认了它而起轮不认时，
        路由会在新建的正式 Task 上执行续接（检视 2026-10-27 实测）。起轮对影子的判法见 `_resolve_turn_task`。
        """
        if is_shadow(getattr(task, "id", "")):
            return False
        state = task_domain_state(task)
        if state is None:
            return False
        return can_continue(state) if continuable_only else not is_terminal(state)

    async def _get(self, task_id: str) -> Optional[Any]:
        """按标识取 Task。**存储故障不吞**——见 `_task_from_store` 的说明。"""
        try:
            return await self._store.get(task_id, self._context)
        except Exception as exc:  # noqa: BLE001  包装成可识别的故障类型，不吞
            raise TaskStoreUnavailable(f"读取任务失败：{task_id}") from exc

    async def _task_from_store(
        self, conversation_id: str, *, continuable_only: bool
    ) -> Optional[Any]:
        """按会话索引查存储里该会话的 Task。

        两种寻址口径：

        - `continuable_only=True` —— 续接判定用：只认 `can_continue`（仅 `INPUT_REQUIRED`）。
          同一会话下可能留着多个已终态的 Task，续接要的是仍在等待输入的那一个。
        - `continuable_only=False` —— **状态推进与取消用：任意非终态**。只认可续接时，正在
          `WORKING` 的 Task 取消不到，端点却仍回 `cancel_requested`；存量同端点（存量
          `executor.py` 的 `run_agent` 的 `cancel_task`）按会话绑定键取根任务、不看状态直接写
          `CANCELED`，权威 `CL-9aaf216e24fc` 的 MUST「必须保留标准取消或中断语义」要的是后者。

        终态判定复用领域层的 `is_terminal`——已终态的 Task 不该被再推进，
        那是状态机守卫的既定规则（`agent_runtime/domain/task/state_machine.py` 的 `is_terminal`）。

        **存储故障一律上抛，不翻译成「没有这个会话」**：返回 `None` 的含义是「该会话没有任务」，
        客户端的续接输入会被静默当成全新问题执行。Redis 韧性装饰器
        （`agent_runtime/adapters/outbound/cache_redis/resilient.py`）的红线是故障下只会失败、
        绝不返回看起来正常的值（读失败不退化为 `None`），消费侧同样不得吞掉。状态既已外置，
        外置存储的失败就必须是可见的失败。

        **存储不支持列举**（`list` 缺失，或存储声明 `LISTS_CONVERSATION_TASKS = False`——数据库档的
        `list` 恒返回空页，不是「该会话没有任务」）不是故障，是替身、未注入列举能力或数据库档的合法装配，
        那时回落进程内表。沿革见台账 NAR-0201。
        """
        tasks = await self._list_conversation_tasks(conversation_id)
        for task in tasks or ():
            if self._accepts(task, continuable_only=continuable_only):
                # 回填进程内表，下一次省一次列举往返。
                self._task_ids[conversation_id] = task.id
                return task
        return None

    async def _list_conversation_tasks(self, conversation_id: str) -> Optional[list]:
        """该会话的全部 Task：**逐页读到末页**，每条按标识再取一次当前值（上游 `loadTasks` 同法）。

        只读第一页、或找到一个合用的就停时，后面页上的 Task 读不到——起轮会在一个仍在工作的 Task
        旁边另起一个，续接与取消落空。存储不支持列举时返回 `None`（见 `_task_from_store`）；
        列举失败、取当前值失败、页标记重复都是存储故障。

        **按声明判能力，不按方法有无**：数据库档带 `list` 方法但恒返回空页（`task_store_db.py` 的已知限制），
        按方法有无判会把空页当成「该会话没有任务」——起轮不回落进程内表、在等待输入的 Task 旁另起一个，
        远端追问的续接丢失（2026-10-30 镜像检视实测，!972 合入后）。会话重置的清理件同一判法
        （`conversation_cleanup.py` 的 `purge_conversation_tasks`）。
        """
        if getattr(self._store, "LISTS_CONVERSATION_TASKS", True) is False:
            return None
        lister = getattr(self._store, "list", None)
        if lister is None:
            return None
        tasks: list = []
        page_token, seen_tokens = "", set()
        while True:
            request = ListTasksRequest()
            request.context_id = conversation_id
            request.page_size = _PAGE_SIZE
            request.page_token = page_token
            try:
                response = await lister(request, self._context)
            except Exception as exc:  # noqa: BLE001  包装成可识别的故障类型，不吞
                raise TaskStoreUnavailable(f"按会话列举任务失败：{conversation_id}") from exc
            #: 空页、没有任务字段的页是存储故障（上游 `loadTasks` 同），不当成空会话。
            if response is None or getattr(response, "tasks", None) is None:
                raise TaskStoreUnavailable(f"按会话列举任务得到畸形的页：{conversation_id}")
            for summary in response.tasks:
                if not getattr(summary, "id", ""):
                    continue
                current = await self._get(summary.id)
                if current is not None and current.context_id == conversation_id:
                    tasks.append(current)
            page_token = getattr(response, "next_page_token", "") or ""
            #: 空白标记即末页（上游 `nextPageToken == null || nextPageToken.isBlank()`）：当成下一页时再读一页又拿到
            #: 同一个标记，正常会话请求成了存储故障（镜像检视 2026-10-27 实测）。
            if is_java_blank(page_token):
                return tasks
            if page_token in seen_tokens:
                raise TaskStoreUnavailable(f"按会话列举任务的页标记重复：{conversation_id}")
            seen_tokens.add(page_token)

    async def _resolve_turn_task(self, conversation_id: str) -> Optional[Any]:
        """起轮时该会话可接上的 Task，照上游 `CustomRestA2ATaskResolver.resolveTaskId` 读完所有页再判。

        - 正式 Task（标识不带影子前缀）只要不是已知终态就算活跃，**认不出的状态也算**：无从判定不等于
          可用，当成空会话会在它旁边另起一个 Task；
        - 影子 Task 不带历史或已是已知终态即跳过，其余影子 Task 回 `conversation_task_conflict`；
        - 没有活跃的即新起一轮（返回空）；两个以上回 `conversation_task_ambiguous`；唯一那个要求输入就续接，
          提交或工作中回 `conversation_busy`，待认证回 `conversation_not_resumable`，其余回 `conversation_task_conflict`。

        存储不支持列举时退回进程内表（`_task_of`）：那条路径只认 `_accepts` 接受的 Task（认不出状态的与影子 Task
        先被滤掉），不做多活跃识别；这一形态出现在替身、未注入列举能力的装配与数据库档
        （声明 `LISTS_CONVERSATION_TASKS = False`）里。
        """
        tasks = await self._list_conversation_tasks(conversation_id)
        if tasks is None:
            cached = await self._task_of(conversation_id, continuable_only=False)
            tasks = [] if cached is None else [cached]
        active = []
        for task in tasks:
            state = task_domain_state(task)
            terminal = state is not None and is_terminal(state)
            if not is_shadow(task.id):
                if not terminal:
                    active.append(task)
            elif not terminal and len(task.history) > 0:
                raise ConversationTaskConflict(*_UNRECOGNIZED_SHADOW)
        if not active:
            return None
        if len(active) > 1:
            raise ConversationTaskConflict(*_AMBIGUOUS)
        task = active[0]
        state = task_domain_state(task)
        if state is TaskState.INPUT_REQUIRED:
            self._task_ids[conversation_id] = task.id
            return task
        raise ConversationTaskConflict(*(_UNRECOGNIZED_STATE if state is None else _TURN_CONFLICTS.get(state, _UNRECOGNIZED_STATE)))

    @asynccontextmanager
    async def _terminal_lock_for(self, conversation_id: str) -> "AsyncIterator[None]":
        """持有该会话的**终态写入锁**跑完一段临界区（表的记账与会话锁同一套）。

        落终态与取消是仅有的两个终态写入方，二者在这把锁内串行；锁内那次读拿到的
        才是新鲜快照，终态守卫才真的拦得住后到的那一个。

        **不是在会话锁之外另造一条并发正确性路线**：跨副本仍靠部署实例亲和
        （宿主义务 H-CONC-1），本锁只消掉**单实例内**两个终态写入方互相覆盖的窗口。
        根设计明文不做比较并写入，这正是它给出的替代形态（总体设计 §8.2）。
        """
        async with self._serialize(self._terminal_locks, conversation_id):
            yield

    @asynccontextmanager
    async def _lock_for(self, conversation_id: str) -> "AsyncIterator[None]":
        """持有该会话的串行化锁跑完一段临界区；最后一个使用者退出时删表。

        **按会话而不是全局**：全局锁会把所有会话的每一次状态推进串起来，
        而竞态只发生在同一会话内部——不同会话写的是不同的 Task。

        做成上下文管理器而不是「返回一把锁」：返回锁时，表的收敛只能靠外部另找时机删，而
        「什么时候没人用了」在表外看不出来；按容量逐出又会把正被持有的那把逐掉。进出临界区这两个
        时点是**唯一**能准确回答「使用者加一 / 减一」的地方，所以判定与删除都放在这里。调用方的
        写法是 `async with self._lock_for(会话标识):`。

        **`finally` 里无条件减一**：临界区内抛异常时若不减，该条目的计数永远回不到零，
        表上留一条永不删除的记录——泄漏会从「按会话」变成「按出错次数」。沿革见台账 NAR-0202。
        """
        async with self._serialize(self._locks, conversation_id):
            yield

    @staticmethod
    @asynccontextmanager
    async def _serialize(
        table: "dict[str, _LockEntry]", conversation_id: str
    ) -> "AsyncIterator[None]":
        """两把锁共用的一套表记账——**新增一张表不等于新增一套生命周期规则**。

        规则与下方 `_lock_for` 的说明逐字相同：加一在 `acquire` 之前、`finally` 里
        无条件减一、最后一个使用者退出时删自己那一条。抄一份会漂移，故只此一处。
        """
        entry = table.get(conversation_id)
        if entry is None:
            entry = _LockEntry()
            table[conversation_id] = entry
        # **加一在 `acquire` 之前**：从这一行到拿到锁之间要 `await`，
        # 期间持有者可能释放并走到下面的删表判定；此时本协程已计入使用者，
        # 条目不会被删掉，醒来后拿到的仍是同一把锁。
        entry.users += 1
        try:
            async with entry.lock:
                yield
        finally:
            entry.users -= 1
            if entry.users == 0:
                # 只删自己这一条，且只在确实是最后一个使用者时删——
                # 期间若有新使用者进来，计数不为零，条目留给它。
                table.pop(conversation_id, None)

    async def _settled_state_of(self, task_id: Optional[str]) -> Optional[TaskState]:
        """按标识读回**已经站住**的终态；没有则返回空。

        只在落终态输掉竞态时走到（`_task_of` 因终态过滤返回空的那一支）。
        **按标识直取，不经 `_accepts` 过滤**——要的正是被它滤掉的那个终态 Task。

        标识由调用方在 `_task_of` 之前取好：那一步未命中时会清掉进程内索引，
        之后再查就查不到了。
        """
        if not task_id:
            return None
        task = await self._get(task_id)
        if task is None:
            return None
        state = task_domain_state(task)
        return state if state is not None and is_terminal(state) else None

    def _forget(self, conversation_id: str) -> None:
        """该会话已无活跃 Task：解除寻址索引。

        **不碰锁表**——两张锁表的生命周期都只归 `_serialize` 管（最后一个使用者退出时删）。
        早先这里也 `pop` 一次锁表，理由是「否则每个来过的会话都留一把」；
        用完即删之后那个理由已不成立，而这一行本身是一条竞态：
        本方法在临界区**之外**调用，此刻同会话的另一条协程完全可能刚建好条目
        并持有着锁——把它删掉，第三条协程来时会新建另一把，互斥当场消失。
        与按容量逐出的那个缺陷同源：**判定「能不能删」的依据只能是使用者计数**。
        """
        self._task_ids.pop(conversation_id, None)

    def _new_task_id(self, conversation_id: str) -> str:
        task_id = str(uuid.uuid4())
        self._task_ids[conversation_id] = task_id
        return task_id

    async def _save(self, task: Any) -> None:
        """落盘 Task。**存不下就是失败，不记一条告警了事**。

        吞掉保存异常会让对外说成功、实际没落：中断帧照发给客户端而 Task 上没有等待点，下一条
        消息续接不上；取消端点回 `cancel_requested` 而 Task 仍是原状态。Redis 韧性装饰器
        （`agent_runtime/adapters/outbound/cache_redis/resilient.py`）的「状态推进写入时不可用 |
        写失败**上抛**——调用方不推进状态」正指本方法。沿革见台账 NAR-0203。
        """
        try:
            await self._store.save(task, self._context)
        except Exception as exc:  # noqa: BLE001  同上
            raise TaskStoreUnavailable(f"保存任务失败：{task.id}") from exc

    @staticmethod
    def _advance(task: Any, status: Any) -> None:
        """把 Task 推到新状态，**旧状态消息先进 history**。

        协议库在状态更新时做的正是这件事
        （`.venv/lib/python3.12/site-packages/a2a/server/tasks/task_manager.py` 的 `save_task_event`
        的 `task.history.append(task.status.message)`）。本入口不经协议库的
        TaskManager，故须自己复刻——否则 `WORKING` 会把中断锚点从 `status.message`
        冲掉，而锚点回读的第二顺位恰恰是「history 里倒序第一条智能体消息」
        （`agent_runtime/adapters/inbound/a2a/chunk_mapper.py` 的 `_interrupt_message`）。
        不复刻就等于：多轮交互的第二轮开始，前一轮的锚点永久消失。
        """
        if task.status.HasField("message"):
            task.history.append(task.status.message)
        task.status.CopyFrom(status)


def _wait_event(chunks: Sequence[Any], *, task_id: str, context_id: str) -> Optional[Any]:
    """一轮收齐的中断 → 写进 Task 的**一个**等待状态事件；没有中断返回空。

    只有一个时走单帧映射（非中断帧映射为空，调用方据此不改状态）；多于一个时走协议入口的
    批量合成件，形态见 `chunk_mapper.wait_status_event`。
    """
    if not chunks:
        return None
    if len(chunks) == 1:
        return result_to_status_event(chunks[0], task_id=task_id, context_id=context_id)
    return wait_status_event(chunks, task_id=task_id, context_id=context_id)


def turn_outcome_state(report: Any, *, interrupted: bool, failed: bool) -> TaskState:
    """一轮执行的结算状态——**结算与同步信封共用的一份规则**（Feat-Func-022b §4.7）。

    | 本轮结果 | 状态 | 依据 |
    |---|---|---|
    | 协作式取消且不正常结算（关停等） | `WORKING` | 一个终态都不落（022b §7.2） |
    | 调用方主动取消 | `CANCELED` | 取消端点已落取消终态，本轮不覆盖它 |
    | 产生新中断 | `INPUT_REQUIRED` | 与 `settle_turn` 同序 |
    | 失败 | `FAILED` | |
    | 其余 | `COMPLETED` | |

    **中断与失败同时为真只剩客户端断连一种**：本轮出现错误帧或执行异常时，入口已丢弃收齐的
    中断、按未中断传入（照上游 `JiuwenCoreAgentHandler.streamQuery` 遇错误帧即返回、不发收齐
    的中断，见 `router._TurnWaits.fail`），这里得到的是失败态；断连时入口把失败标志置真，而
    等待点已落下，本轮仍以等待点收束。

    接了任务存储时以 `settle_turn` 的回读值为准，本函数只在未接存储（退化路径）
    或存储里找不到 Task 时兜底——两者的优先序必须一致，否则信封与外置 Task 分叉。
    沿革见台账 NAR-0204。
    """
    if report.cancelled and not report.settles_normally:
        return TaskState.WORKING
    if report.cancelled:
        return TaskState.CANCELED
    if interrupted:
        return TaskState.INPUT_REQUIRED
    if failed:
        return TaskState.FAILED
    return TaskState.COMPLETED
