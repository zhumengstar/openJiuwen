# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""自定义 REST 入口推进 Task 状态的判据（遵从上位：状态语义归一到标准入口）。

## 它锁的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-008-user-interaction-interrupt-and-response.md:41`
是 MUST：「同一 Task 必须支持顺序发生多轮 `WORKING -> INPUT_REQUIRED -> WORKING`」；
同文 `:38` MUST 禁止新消息「隐式续接旧的 `INPUT_REQUIRED` Task」；
`Technical-AF/docs/develop/02-features/FEAT-022-custom-rest-api-agent-service-entrypoint.md:44`
MUST 要求这条入口的**状态**语义归一到标准入口。

修前这条入口对 Task 只写两种状态：中断时的 `INPUT_REQUIRED` 与取消时的 `CANCELED`。
`WORKING` 与 `COMPLETED` **一处写入点都没有**（全仓当时只有
`agent_runtime/adapters/inbound/a2a/executor.py` 那两处，属协议入口）。
后果不是内部差异：一个会话只要中断过一次，那个 `INPUT_REQUIRED` 就永远留着，
**此后每条新消息都被当成对它的续接输入**——用户的新问题被送进 `resume_query`。

存量在续轮开写 `WORKING`（`.legacy-oracle/applications/a2a_service/
orchestrator/handlers/remote_agent_handler.py:314`）、轮末落终态
（`.legacy-oracle/applications/a2a_service/orchestrator/executor.py:517-549`）；上游亦然
（`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
com/openjiuwen/service/app/controller/a2a/A2AAgentExecutor.java:98-102`，
`startWork()` 在 `if` 之外）。

## 取消这条为什么在同一份判据里

它与状态推进是同一个根因的两面：取消寻址此前只认「可续接」，
而可续接仅指 `INPUT_REQUIRED`。补上 `WORKING` 的写入点之后，
一个处于 `WORKING` 的 Task 才第一次真实存在于这条入口上，
「取消不到」也才从潜在变成可达。两条必须同时成立。

## 每条判据怎样会失败

- 本轮开始不推 `WORKING` → 第一条红
- 轮末不落终态 → 第二条红
- 状态推进不把旧状态消息存进 history → 第三条红（锚点被覆盖）
- 取消退回只认可续接的寻址口径 → 第四条红
- 存储故障重新被吞成「没有任务」 → 第五、六条红
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional, cast

import pytest
from a2a.types.a2a_pb2 import (
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_WORKING,
    ListTasksRequest,
    ListTasksResponse,
    Task,
)

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.a2a.chunk_mapper import recovery_point_from_task
from agent_runtime.adapters.inbound.rest.task_binding import (
    ConversationTaskConflict,
    RestTaskBinding,
    TaskStoreUnavailable,
)
from agent_runtime.domain.result import QueryChunk


class _Store:
    """带会话索引的最小任务存储。"""

    def __init__(self) -> None:
        self.tasks: dict[str, Task] = {}

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        return self.tasks.get(task_id)

    async def save(self, task: Task, context: Any) -> None:
        self.tasks[task.id] = task

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        wanted = params.context_id
        return ListTasksResponse(
            tasks=[t for t in self.tasks.values() if not wanted or t.context_id == wanted]
        )


def _binding() -> tuple[RestTaskBinding, _Store]:
    store = _Store()
    return RestTaskBinding(store, call_context=system_call_context()), store


def _only_task(store: _Store) -> Task:
    assert len(store.tasks) == 1, f"该会话下不该有多个 Task，实有 {len(store.tasks)} 个"
    return next(iter(store.tasks.values()))


def _interrupt(anchor: str) -> QueryChunk:
    return QueryChunk.of_interrupt(content="请补充手机号", interaction_id=anchor)


def test_a_new_turn_moves_the_task_out_of_input_required() -> None:
    """新一轮受理即把 Task 推到 `WORKING`——多轮 MUST 的前半段。

    这一条直接锁住那个七天窗口：不推 `WORKING`，中断态就永不退场。

    **这条判据能失败**：让本轮开始不推状态立刻转红。

    权威 `FEAT-008:42` MUST（长时挂起）：`INPUT_REQUIRED` 是**非终态**，Task 可以长时间
    等待客户端续接、查询、订阅或取消；FEAT-008 不设置 TTL、不定义自动过期。
    本判据让一个处在 `INPUT_REQUIRED` 的任务接住新一轮输入并走出该状态——
    走得出去，才证明它当初不是终态。
    """
    binding, store = _binding()

    asyncio.run(binding.begin_turn("conv-1"))
    asyncio.run(binding.remember_interrupt("conv-1", _interrupt("anchor-1")))
    assert _only_task(store).status.state == TASK_STATE_INPUT_REQUIRED, "前提被破坏"

    asyncio.run(binding.begin_turn("conv-1"))

    assert _only_task(store).status.state == TASK_STATE_WORKING, (
        "第二轮受理后 Task 仍停在等待输入——此后每条新消息都会被当成续接输入"
    )


def test_a_finished_turn_settles_on_a_terminal_state() -> None:
    """轮末落终态：正常完成 `COMPLETED`、失败 `FAILED`、中断不动。

    **这条判据能失败**：让轮末不落终态立刻转红。
    """
    binding, store = _binding()
    asyncio.run(binding.begin_turn("conv-1"))
    asyncio.run(binding.settle_turn("conv-1", interrupted=False, failed=False))
    assert _only_task(store).status.state == TASK_STATE_COMPLETED, (
        f"正常完成后 Task 是 {_only_task(store).status.state}，不是完成态"
    )

    binding, store = _binding()
    asyncio.run(binding.begin_turn("conv-2"))
    asyncio.run(binding.settle_turn("conv-2", interrupted=False, failed=True))
    assert _only_task(store).status.state == TASK_STATE_FAILED, (
        f"失败后 Task 是 {_only_task(store).status.state}，不是失败态"
    )

    binding, store = _binding()
    asyncio.run(binding.begin_turn("conv-3"))
    asyncio.run(binding.remember_interrupt("conv-3", _interrupt("anchor-3")))
    asyncio.run(binding.settle_turn("conv-3", interrupted=True, failed=False))
    assert _only_task(store).status.state == TASK_STATE_INPUT_REQUIRED, (
        "产生新中断的一轮被结算成了终态——那个等待点就此消失"
    )


def test_the_resume_anchor_survives_the_next_working_transition() -> None:
    """推 `WORKING` 不会冲掉上一轮的续接锚点。

    ## 为什么这条不走 `recovery_point`

    那个方法自己判了一次可续接，而 `WORKING` 本就不可续接——从那条路进去，
    锚点在不在都返回空串，判据会锚在错的地方。此处直接对 Task 回读锚点，
    走的是协议入口那份 `recovery_point_from_task` 的同一条查找顺序
    （先看状态消息、再倒序找 history 里的智能体消息）。

    **这条判据能失败**：让状态推进不把旧状态消息存进 history 立刻转红。
    """
    binding, store = _binding()
    asyncio.run(binding.begin_turn("conv-1"))
    asyncio.run(binding.remember_interrupt("conv-1", _interrupt("anchor-1")))

    asyncio.run(binding.begin_turn("conv-1"))  # 续接轮：WORKING 覆盖状态消息

    assert recovery_point_from_task(_only_task(store)) == "anchor-1", (
        "推进到 WORKING 之后锚点找不回了——多轮交互从第二轮起就断了"
    )


def test_cancel_reaches_a_task_that_is_still_working() -> None:
    """处于 `WORKING` 的 Task 也能被取消，不只是等待输入的那种。

    换一个新实例来取消（进程内表为空），强制走存储寻址——那正是取消口径
    起作用的地方，也正是多副本部署下的真实形态。

    **这条判据能失败**：把取消退回只认可续接的寻址口径立刻转红。

    权威 `FEAT-022:137`（场景表·查询或取消 Task）：若实现提供该能力，结果**必须是标准
    Task 与 cancel 语义的投影**；`FEAT-022:185`（错误场景表·取消或中断）要求保留标准取消
    或中断语义，且**不得承诺强制中断**底层模型、HTTP 或框架的阻塞调用。
    本判据核对取消真正落到仍在执行的那个标准任务上，其状态转为已取消。
    """
    binding, store = _binding()
    asyncio.run(binding.begin_turn("conv-1"))
    assert _only_task(store).status.state == TASK_STATE_WORKING, "前提被破坏"

    asyncio.run(RestTaskBinding(store, call_context=system_call_context()).cancel("conv-1"))

    assert _only_task(store).status.state == TASK_STATE_CANCELED, (
        f"执行中的 Task 取消后仍是 {_only_task(store).status.state}，"
        "而端点已经回了 cancel_requested"
    )


def test_a_finished_task_is_not_revived_through_the_cache() -> None:
    """缓存指向一个已终态的 Task 时，新一轮**另建**，不把它推回执行中。

    ## 这条锁的是两条寻址路径的一致性

    寻址有两条路：进程内缓存命中，与按会话列举存储。终态过滤若只作用在后者，
    同一个方法就会给出互相矛盾的答案——而缓存那条恰恰是热路径。

    可观察后果（两副本共用一个存储）：A 建了 T1 并把它记进缓存，B 把 T1 结算成
    完成态，A 的下一轮从缓存拿到 T1 直接推回 `WORKING`。客户端 `GetTask(T1)`
    见过完成之后又见它复活，新问题的结果落在一个它已认为结束的任务上。

    我方领域状态机对此有明文（`agent_runtime/domain/task/state_machine.py:49-50`
    的 `if is_terminal(src): return False`），存量在同一位置直接拒写
    （`.legacy-oracle/applications/a2a_service/orchestrator/state/
    task_state_manager.py:78-86`）。

    **这条判据能失败**：让缓存命中跳过终态过滤立刻转红。
    """
    binding, store = _binding()

    asyncio.run(binding.begin_turn("conv-1"))
    finished = _only_task(store)
    asyncio.run(binding.settle_turn("conv-1", interrupted=False, failed=False))
    assert finished.status.state == TASK_STATE_COMPLETED, "前提被破坏"

    # **把缓存捷径恢复到那个已终态的 Task 上**——这正是另一副本结算之后，
    # 本副本缓存里留着的形态。
    binding._task_ids["conv-1"] = finished.id  # noqa: SLF001

    asyncio.run(binding.begin_turn("conv-1"))

    assert store.tasks[finished.id].status.state == TASK_STATE_COMPLETED, (
        "已完成的 Task 被推回执行中——客户端见过终态之后又见它复活"
    )
    assert len(store.tasks) == 2, (
        f"新一轮没有另建 Task，存储里仍只有 {len(store.tasks)} 个"
    )


def test_concurrent_messages_share_one_task() -> None:
    """同一会话的并发消息只建**一个** Task，且第二条**不复用**正在工作的那个：回会话忙（409 的
    `conversation_busy`，上游 `CustomRestA2ATaskResolver.resolveTaskId`）。复用的话两个请求共用一个 Task，
    先结束的提前把另一个的 Task 结算掉（独立检视 2026-10-26）。

    没有串行化时两条消息各自查空、各自新建，落败的那个悬到存储过期为止；
    后续寻址取列举顺序里的第一个非终态任务，于是中断可能落在 A 上而续接读到 B。

    「实例内 async 并发」是「状态外置」原则明写要支撑的形态
    （`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:103`）。

    **这条判据能失败**：去掉按会话串行化立刻转红。
    """

    class _SlowStore(_Store):
        """每次存储调用让出一次事件循环——把竞态窗口暴露出来。

        不让出的话两条协程会各自跑完整段而不交错，判据看不见那个窗口。
        """

        async def get(self, task_id: str, context: Any) -> Optional[Task]:
            await asyncio.sleep(0)
            return await super().get(task_id, context)

        async def save(self, task: Task, context: Any) -> None:
            await asyncio.sleep(0)
            await super().save(task, context)

        async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
            await asyncio.sleep(0)
            return await super().list(params, context)

    store = _SlowStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _both() -> "list[Any]":
        return cast(
            "list[Any]",
            await asyncio.gather(
                binding.begin_turn("conv-1"), binding.begin_turn("conv-1"), return_exceptions=True
            ),
        )

    results = asyncio.run(_both())

    assert len(store.tasks) == 1, (
        f"同会话并发建出 {len(store.tasks)} 个 Task："
        f"{[(t.id, t.status.state) for t in store.tasks.values()]}"
    )
    busy = [r for r in results if isinstance(r, ConversationTaskConflict)]
    assert len(busy) == 1 and busy[0].code == "conversation_busy", f"第二条应回会话忙，实得 {results!r}"


def test_concurrent_interrupts_land_on_one_task() -> None:
    """并发的两次中断落在**同一个** Task 上，不各建一个。

    权威 `FEAT-008:40` MUST（单等待点推进）：在既有幂等机制排除重复提交后，
    同一时刻只推进一个等待点。并发中断各建一个任务时，两个都停在等待输入，
    而客户端补的输入可能应答的是另一个等待点。

    ## 为什么这条与上一条要分开

    「查不到就新建」这段读—改—写在两个方法里各有一份（`begin_turn` 与
    `remember_interrupt`），**它们是两处独立的落点**。只锁其中一处时，
    另一处的变异照样全绿——敏感点门禁按文本定位，命中的恰好是这一处。

    并发中断各建一个 Task 的后果：两个都停在等待输入，续接读到列举顺序里的第一个，
    而客户端补的那条输入可能是对另一个等待点的应答。

    **这条判据能失败**：去掉 `remember_interrupt` 的串行化立刻转红。
    """

    class _SlowStore(_Store):
        async def get(self, task_id: str, context: Any) -> Optional[Task]:
            await asyncio.sleep(0)
            return await super().get(task_id, context)

        async def save(self, task: Task, context: Any) -> None:
            await asyncio.sleep(0)
            await super().save(task, context)

        async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
            await asyncio.sleep(0)
            return await super().list(params, context)

    store = _SlowStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _both() -> None:
        await asyncio.gather(
            binding.remember_interrupt("conv-1", _interrupt("anchor-a")),
            binding.remember_interrupt("conv-1", _interrupt("anchor-b")),
        )

    asyncio.run(_both())

    assert len(store.tasks) == 1, (
        f"并发中断建出 {len(store.tasks)} 个 Task——续接会读到其中一个，"
        f"而客户端补的输入可能是对另一个等待点的应答："
        f"{[(t.id, t.status.state) for t in store.tasks.values()]}"
    )


class _BrokenStore:
    """存储故障替身：读、列举、写一律抛——`RedisUnavailableError` 的最小形态。"""

    class Down(RuntimeError):
        pass

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        raise self.Down("存储不可用")

    async def save(self, task: Task, context: Any) -> None:
        raise self.Down("存储不可用")

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        raise self.Down("存储不可用")


def test_a_storage_failure_never_looks_like_an_absent_task() -> None:
    """读不到与「没有这个会话」不是一回事——故障必须上抛。

    权威 `FEAT-008:45` MUST（明确运行时失败）：任务不存在或不可访问、状态不允许续接、
    恢复上下文不可用时，须给出**明确的运行时失败**，而不是退化成「当作新问题执行」。

    同仓的韧性装饰器把这条写成了红线
    （`agent_runtime/adapters/outbound/cache_redis/resilient.py:15-17`：
    「读失败不退化为 `None`（那等价于谎称『键不存在』）」）。装饰器老老实实抛，
    消费侧吞掉它就等于在红线之后又把语义伪造了回来：客户端的续接输入会被
    当成全新问题执行，**没有任何错误信号**。

    **这条判据能失败**：把存储异常重新吞成 `None` 立刻转红。
    """
    binding = RestTaskBinding(_BrokenStore(), call_context=system_call_context())

    with pytest.raises(TaskStoreUnavailable):
        asyncio.run(binding.recovery_point("conv-1"))


class _SaveBroken(_Store):
    """只有落盘失败的存储：读与列举正常。

    ## 为什么必须读写分离

    上一版这条判据用的是「读写全抛」的替身，于是异常在**列举那一步**就抛出来了，
    `pytest.raises` 照样捕获得到——把保存路径的异常吞回去，判据依然绿。
    实测过：变异「保存失败重新吞掉」不转红，它锚的其实是列举那道防线。
    要锚住落盘这一道，前面每一道都必须是通的。
    """

    async def save(self, task: Task, context: Any) -> None:
        raise _BrokenStore.Down("存储不可用")


class _GetBroken(_Store):
    """只有按标识读失败的存储：列举与写正常。

    ## 为什么单独要它

    `_get` 是**热路径**——进程内表命中时每一轮都走它，而它是三处上抛里唯一
    没被锚住的一处：读写全抛的替身让异常在列举那步就抛了，只有把前面每一道
    都放通，才轮得到这一道。独立复核实测：变异「按标识读失败重新吞成 None」
    在只有那两条判据时全绿。
    """

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        raise _BrokenStore.Down("存储不可用")


def test_a_broken_point_read_is_not_swallowed_either() -> None:
    """按标识读失败同样上抛——**这是进程内表命中时走的那一条**。

    吞掉它的后果与列举那处相同：客户端的续接输入被当成全新问题执行，
    而这条路径比列举更热（缓存命中即走它）。

    **这条判据能失败**：把按标识读的异常重新吞成 `None` 立刻转红。
    """
    store = _GetBroken()
    binding = RestTaskBinding(store, call_context=system_call_context())
    # 先让进程内表记下一个标识——否则寻址不会走 `_get` 这一支。
    store.tasks["t-1"] = Task(id="t-1", context_id="conv-1")
    binding._task_ids["conv-1"] = "t-1"  # noqa: SLF001  锚点就在这条私有捷径上

    with pytest.raises(TaskStoreUnavailable):
        asyncio.run(binding.recovery_point("conv-1"))


def test_a_failed_save_is_not_reported_as_success() -> None:
    """落盘失败不能静默返回——否则中断帧照发而 Task 上没有等待点。

    **这条判据能失败**：把保存异常重新吞成一条告警立刻转红。

    权威 `FEAT-022:182`（错误场景表·runtime 不可执行）：须返回**可诊断错误**，
    **不得伪造成功响应**。落盘失败若被吞成一条告警，调用方拿到的就是一个成功信封，
    而任务上根本没有等待点——这正是「伪造成功」的具体形态。
    """
    binding = RestTaskBinding(_SaveBroken(), call_context=system_call_context())

    with pytest.raises(TaskStoreUnavailable):
        asyncio.run(binding.remember_interrupt("conv-1", _interrupt("anchor-1")))


def test_a_failed_task_is_not_revived_either() -> None:
    """**失败终态**与完成终态同处置：新一轮另建，不把失败的那个推回执行中。

    ## 为什么要单独判失败态

    同族那条只判完成态。终态过滤若按状态枚举逐个写（而不是按「是不是终态」判），
    漏掉失败态是最容易发生的一种——**失败路径的判据本来就比成功路径少**，
    而失败之后的续轮恰恰是客户最常走的那条：出错了、再问一次。

    可观察后果：上一轮失败的 Task 被推回执行中，客户端 `GetTask` 见过失败之后
    又见它复活，而新问题的结果落在一个它已认为结束的任务上。

    **这条判据能失败**：把终态判定改成只认完成态（例如 `state == COMPLETED`
    而不是 `is_terminal(state)`）立刻转红。
    """
    binding, store = _binding()

    asyncio.run(binding.begin_turn("conv-f"))
    failed = _only_task(store)
    asyncio.run(binding.settle_turn("conv-f", interrupted=False, failed=True))
    assert failed.status.state == TASK_STATE_FAILED, "前提被破坏：这一轮没有落成失败态"

    # 恢复缓存捷径到那个已失败的 Task 上——另一副本结算之后本副本缓存里的形态。
    binding._task_ids["conv-f"] = failed.id  # noqa: SLF001

    asyncio.run(binding.begin_turn("conv-f"))

    assert store.tasks[failed.id].status.state == TASK_STATE_FAILED, (
        "已失败的 Task 被推回执行中——客户端见过失败之后又见它复活"
    )
    assert len(store.tasks) == 2, (
        f"失败之后的新一轮没有另建 Task，存储里仍只有 {len(store.tasks)} 个"
    )


# ── 起轮照上游 `CustomRestA2ATaskResolver.resolveTaskId`：读完所有页再判 ────────────────────


class _PagedStore(_Store):
    """按页列举：每页一条，页标记是下一条的序号；`repeat_token` 为真时第二页起总给同一个标记。"""

    def __init__(self, *, repeat_token: bool = False, blank_last: str = "") -> None:
        super().__init__()
        self.repeat_token = repeat_token
        #: 末页给的页标记（上游以 `nextPageToken == null || isBlank()` 判末页，空白也算末页）。
        self.blank_last = blank_last
        self.pages: list[str] = []

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        self.pages.append(params.page_token)
        tasks = [t for t in self.tasks.values() if t.context_id == params.context_id]
        index = int(params.page_token or "0")
        last = index + 1 >= len(tasks)
        nxt = self.blank_last if last else ("1" if self.repeat_token else str(index + 1))
        return ListTasksResponse(tasks=tasks[index:index + 1], next_page_token=nxt)


def _seed(store: _Store, *tasks: tuple) -> None:
    from a2a.types.a2a_pb2 import ROLE_USER, Message, Part, TaskStatus

    for task_id, state, with_history in tasks:
        task = Task(id=task_id, context_id="conv-1", status=TaskStatus(state=state))
        if with_history:
            task.history.append(Message(message_id=f"m-{task_id}", role=ROLE_USER, parts=[Part(text="hi")]))
        store.tasks[task_id] = task


async def _turn(binding: RestTaskBinding) -> str:
    try:
        return await binding.begin_turn("conv-1")
    except ConversationTaskConflict as exc:
        return exc.code


@pytest.mark.parametrize(
    ("seeded", "want"),
    [
        ((("t-a", TASK_STATE_COMPLETED, False), ("t-b", TASK_STATE_INPUT_REQUIRED, False),
          ("t-c", TASK_STATE_WORKING, False)), "conversation_task_ambiguous"),
        ((("t-a", TASK_STATE_COMPLETED, False), ("t-b", 999, False)), "conversation_task_conflict"),
        ((("t-a", TASK_STATE_COMPLETED, False), ("t-b", TASK_STATE_CANCELED, False),
          ("t-c", TASK_STATE_INPUT_REQUIRED, False)), "t-c"),
        ((("shadow:agent-x:t-p", TASK_STATE_WORKING, True),), "conversation_task_conflict"),
    ],
    ids=["two-active-across-pages", "unrecognized-state", "input-required-on-the-last-page", "shadow-with-history"],
)
def test_a_turn_follows_the_upstream_resolver_over_all_pages(seeded: tuple, want: str) -> None:
    """读完所有页、按上游四分：正式且非已知终态即活跃（认不出的状态也算），两个以上活跃回 `conversation_task_ambiguous`，
    唯一活跃者按状态续接或回冲突；带历史而非终态的影子任务回 `conversation_task_conflict`。

    期望值逐条取上游 `CustomRestA2ATaskResolver.resolveTaskId` 与 `loadTasks`（agent-solution `origin/common`）。
    检视 2026-10-27 实测：此前找到第一个合用的即返回，第三页的工作中 Task 读不到；认不出的状态被当成空会话新起一轮。
    """
    store = _PagedStore()
    _seed(store, *seeded)
    got = asyncio.run(_turn(RestTaskBinding(store, call_context=system_call_context())))
    assert got == want, f"起轮应为 {want!r}，实得 {got!r}"
    if want == "t-c":
        assert store.pages == ["", "1", "2"], f"应逐页读到末页，实读 {store.pages}"


def test_a_shadow_task_without_history_is_skipped() -> None:
    """不带历史的影子任务按上游 `isKnownShadow` 跳过，会话视为没有活跃 Task、新起一轮。"""
    store = _PagedStore()
    _seed(store, ("shadow:agent-x:t-p", TASK_STATE_WORKING, False))
    got = asyncio.run(_turn(RestTaskBinding(store, call_context=system_call_context())))
    assert got not in {"conversation_task_conflict", "shadow:agent-x:t-p"} and got in store.tasks, (
        f"应新起一轮，实得 {got!r}"
    )


def test_a_repeated_page_token_is_a_store_failure() -> None:
    """页标记重复即存储故障（上游 `loadTasks`「TaskStore returned a repeated page token」→ 503）。"""
    store = _PagedStore(repeat_token=True)
    _seed(store, ("t-a", TASK_STATE_COMPLETED, False), ("t-b", TASK_STATE_COMPLETED, False),
          ("t-c", TASK_STATE_COMPLETED, False))
    with pytest.raises(TaskStoreUnavailable):
        asyncio.run(RestTaskBinding(store, call_context=system_call_context()).begin_turn("conv-1"))


def test_a_shadow_task_is_never_taken_as_a_continuation() -> None:
    """续接判定同样不认影子 Task：会话里只有一个要求输入的影子 Task 时，续接锚点为空，起轮新建正式 Task。

    检视 2026-10-27 实测：影子过滤只用在起轮选 Task 上时，路由先判续接（锚点取自影子 Task）、起轮再新建正式 Task，
    于是在新 Task 上执行续接。
    """
    store = _PagedStore()
    _seed(store, ("shadow:agent-x:t-p", TASK_STATE_INPUT_REQUIRED, False))
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _run() -> tuple:
        return await binding.recovery_point("conv-1"), await _turn(binding)

    anchor, started = asyncio.run(_run())
    assert anchor is None, f"影子 Task 不该给出续接锚点，实得 {anchor!r}"
    assert started != "shadow:agent-x:t-p" and started in store.tasks, f"应新建正式 Task，实得 {started!r}"


@pytest.mark.parametrize("page", [None, object()], ids=["null-page", "page-without-tasks"])
def test_a_malformed_list_page_is_a_store_failure(page: Any) -> None:
    """列表页为空值或没有任务字段即存储故障（上游 `loadTasks`「TaskStore returned a null page」「… a page without tasks」）。"""

    class _Broken(_Store):
        async def list(self, params: ListTasksRequest, context: Any) -> Any:
            return page

    with pytest.raises(TaskStoreUnavailable):
        asyncio.run(RestTaskBinding(_Broken(), call_context=system_call_context()).begin_turn("conv-1"))


def test_a_store_failure_before_the_turn_is_a_503_envelope() -> None:
    """起轮前的存储故障经 REST 入口回 503 `task_store_unavailable`（上游 `CustomRestFailure(503, "task_store_unavailable",
    "The task store is unavailable")`）。检视 2026-10-27 实测：此前异常逸出路由，对外是 500 纯文本。
    """
    from fastapi.testclient import TestClient

    from agent_runtime.bootstrap.rest_app import create_rest_app
    from agent_runtime.tests.doubles import ConformingHandler

    store = _PagedStore(repeat_token=True)
    _seed(store, ("t-a", TASK_STATE_COMPLETED, False), ("t-b", TASK_STATE_COMPLETED, False),
          ("t-c", TASK_STATE_COMPLETED, False))
    with TestClient(create_rest_app(ConformingHandler(), task_store=store), raise_server_exceptions=False) as client:
        response = client.post(
            "/v1/proj/agents/agent-x/conversations/conv-1", json={"input": {"query": "hi"}, "stream": False}
        )
    assert response.status_code == 503, f"应回 503，实得 {response.status_code} {response.text[:200]}"
    body = response.json()
    assert body.get("error") == "task_store_unavailable", body
    assert body.get("message") == "The task store is unavailable", body


@pytest.mark.parametrize("blank", [" ", "\t", "  \n"], ids=["space", "tab", "spaces-newline"])
def test_a_blank_page_token_ends_the_listing(blank: str) -> None:
    """末页给空白页标记即读完（上游 `loadTasks`：`nextPageToken == null || nextPageToken.isBlank()`）。

    镜像检视 2026-10-27 实测：空白标记被当成下一页，再读一页又拿到同一个标记，正常会话请求成了存储故障。
    """
    store = _PagedStore(blank_last=blank)
    _seed(store, ("t-a", TASK_STATE_COMPLETED, False), ("t-b", TASK_STATE_INPUT_REQUIRED, False))
    got = asyncio.run(_turn(RestTaskBinding(store, call_context=system_call_context())))
    assert got == "t-b", f"应续接末页上要求输入的 Task，实得 {got!r}"


def test_the_503_envelope_survives_a_failing_release() -> None:
    """起轮前存储故障回 503 时，归还额度这一步再失败也不改变对外结论（照样 503 信封，不变成 500）。

    全量检视 2026-10-27 实测：活跃登记存储与任务存储同时不可用时，归还额度抛出，503 变成 500 纯文本。
    """
    from fastapi.testclient import TestClient

    from agent_runtime.bootstrap.rest_app import create_rest_app
    from agent_runtime.tests.doubles import ConformingHandler

    class _BrokenTracker:
        async def snapshot(self):  # noqa: ANN201
            raise RuntimeError("登记存储不可用")

        async def on_task_working(self, correlation_id: str, *, task_id: str, conversation_id: str) -> None:
            return None

        async def on_task_released(self, correlation_id: str) -> None:
            raise RuntimeError("登记存储不可用")

    store = _PagedStore(repeat_token=True)
    _seed(store, ("t-a", TASK_STATE_COMPLETED, False), ("t-b", TASK_STATE_COMPLETED, False),
          ("t-c", TASK_STATE_COMPLETED, False))
    app = create_rest_app(ConformingHandler(), task_store=store, active_task_query=cast(Any, _BrokenTracker()))
    with TestClient(app, raise_server_exceptions=False) as client:
        response = client.post(
            "/v1/proj/agents/agent-x/conversations/conv-1", json={"input": {"query": "hi"}, "stream": False}
        )
    assert response.status_code == 503, f"应回 503，实得 {response.status_code} {response.text[:200]}"
    assert response.json().get("error") == "task_store_unavailable", response.text[:200]
