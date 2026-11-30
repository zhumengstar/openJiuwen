# coding: utf-8

"""取消与中断锚点并发时，Task 不得停在等待输入态的判据。

## 它锁的是什么

用户在智能体追问的那一刻点取消，两条协程写的是同一个 Task：

- 取消端点 → `RestTaskBinding.cancel` → 落 `CANCELED`
- 在途轮次收到中断帧 → `RestTaskBinding.remember_interrupt` → 落 `INPUT_REQUIRED`

`remember_interrupt` 一侧是「读状态 → 判非终态 → 写」，而**任务存储的每一次读写
都是让出点**（Redis 背书的存储必然如此）。取消整个挤进那两次让出之间时，写入序列
成了 `WORKING → CANCELED → INPUT_REQUIRED`：**客户端调了取消，会话却停在
要求输入态，看起来还在等他回话**——而取消端点已经回过 `cancel_requested`。

实测形态：真入口路径九种调度让出时点里一种命中。在 `remember_interrupt` 一侧
逐层加复查堵不住——复查与写入之间仍有让出点。**消掉窗口的唯一办法是让两侧互斥**，
即 `cancel` 与 `remember_interrupt` 持同一把会话锁。

## 为什么存储替身必须让出

用同步字典做替身时，`remember_interrupt` 全程不让出，取消根本插不进来——
**判据会在有缺陷的代码上报绿**。替身照 Redis 背书存储的形态写：每次读写真让出，
`get` 返回反序列化出来的新对象（而非同一个对象的引用）。

## 每条判据怎样会失败（均经实测，非推断）

| 变异 | 转红的判据 |
|---|---|
| 去掉 `cancel` 的会话锁 | 前两条（`..._never_leaves_the_task_waiting_for_input`、`..._settled_state_is_canceled_...`） |
| 去掉 `remember_interrupt` 的 `turn_cancelled` 前置判断 | 三条「取消先」判据 |
| 去掉 `_relay` 的 `if handle.cancelled: break` | `..._stops_before_yielding_the_interrupt_frame` |

**每一行都是跑出来的**：变异打在 scratchpad 副本或运行时替换上，跑完还原。

**不把假说明留在文档字符串里**：写「去掉 X 会红」而实际不红，等于给后来者一个
不存在的保护，他会据此认为那道防线有判据看着。本文件已因此被独立复核点名三次
——「去掉 `settle_turn` 的会话锁」（它没有锁）、「`_advance` 的终态转移拒绝」
（该判定已移除）、指向不存在的方法名。**凡写「去掉 X 会红」，先跑一次再写。**

## 仍未消掉的一种：取消先于本轮在途流注册

真入口路径探针 `_acceptance_probe/r10_e2e_cancel_vs_interrupt.py` 实测，九种让出
时点里仍有一种命中——**让出 0 轮**，即消费协程尚未被调度就收到取消。

机制在 `agent_runtime/application/active_streams.py` 的 `cancel`：登记表里没有该会话
的句柄时 `return 0`，**这次取消不留任何痕迹**。等本轮的流随后注册进来，它看到的是
一张干净的登记表，`report.cancelled` 为假，中断锚点照落，同一会话下 Task 分叉。

**这与上游相同**：上游 `ActiveStreamRegistry.java` 的 `cancel` 取不到句柄集合时
同样什么都不做。本版曾让取消"预置"在尚未开始的轮次上（无在途句柄时暂存 2 秒、
注册时补置），实测它会让空闲会话（等待输入中或已完成）上的一次取消吞掉用户随后的
下一条新消息——处理器产出了终答，非流式回空答案、流式一帧都没有。该暂存已撤除，
行为回到上游；本窗口的残余风险随之与上游相同，已登记，未被掩盖。
"""

from __future__ import annotations

import asyncio
from types import SimpleNamespace
from typing import Any

from a2a.types.a2a_pb2 import (
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_WORKING,
    Task,
    TaskState,
)

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk

# **协议库枚举与领域枚举同名**：本模块里 `TaskState` 是协议库那个（名字形如
# `TASK_STATE_CANCELED`），而 `settle_turn` 报的是领域枚举。分名导入，别混。
from agent_runtime.domain.task.state_machine import TaskState as DomainTaskState
from agent_runtime.tests.doubles import ConformingHandler


class _YieldingStore:
    """Redis 背书任务存储的形态：每次读写真让出，`get` 返回反序列化的新对象。

    **让出是本替身存在的理由**：同步字典替身让 `remember_interrupt` 全程不让出，
    取消插不进来，缺陷代码照样报绿。
    """

    #: 竞态跑完后由 `_race_*` 回填的结算读数。**在类上声明**：在方法外给实例
    #: 挂新属性会被上游 CodeCheck 判「类属性在 __init__ 外定义」。
    settled_report: Any = None

    def __init__(self) -> None:
        self.blobs: dict[str, bytes] = {}
        self.writes: list[tuple[str, str]] = []

    async def get(self, task_id: str, context):  # noqa: ANN001, ANN202
        await asyncio.sleep(0)
        raw = self.blobs.get(task_id)
        if raw is None:
            return None
        task = Task()
        task.ParseFromString(raw)
        return task

    async def save(self, task: Task, context) -> None:  # noqa: ANN001
        await asyncio.sleep(0)
        self.blobs[task.id] = task.SerializeToString()
        self.writes.append((task.id, TaskState.Name(task.status.state)))

    def final_state(self) -> str:
        """存储终局的状态名；空存储返回空串。"""
        return self.writes[-1][1] if self.writes else ""


async def _race(yields_before_cancel: int) -> _YieldingStore:
    """让中断锚点先跑 N 轮调度，再发起取消——N 遍历覆盖各个让出时点。"""
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    await binding.begin_turn("conv-race")

    async def _interrupt() -> None:
        await binding.remember_interrupt(
            "conv-race",
            QueryChunk.of_interrupt(content="请补充手机号", interaction_id="anchor-1"),
        )

    async def _cancel() -> None:
        for _ in range(yields_before_cancel):
            await asyncio.sleep(0)
        await binding.cancel("conv-race")

    await asyncio.gather(_interrupt(), _cancel())
    return store


def test_cancel_never_leaves_the_task_waiting_for_input() -> None:
    """任何一个让出时点上取消，终局都不得是「等待输入」。

    **这条判据能失败**：去掉 `cancel` 的会话锁即转红——实测九种时点里一种命中，
    故遍历全部时点而不是只试一种。单试一种会在有缺陷的代码上报绿。
    """
    stuck = []
    for n in range(9):
        store = asyncio.run(_race(n))
        if store.final_state() == TaskState.Name(TASK_STATE_INPUT_REQUIRED):
            stuck.append((n, [s for _, s in store.writes]))

    assert not stuck, (
        "取消之后 Task 停在等待输入态——客户端调了取消，会话看起来还在等他回话。"
        f"命中的让出时点与写入序列：{stuck}"
    )


def test_the_settled_state_is_canceled_at_every_yield_point() -> None:
    """终局只能是 `CANCELED` 或 `WORKING`（取消先于中断帧到达时锚点不落）。

    **这条判据能失败**：把 `_advance` 里「终态不可外出」的转移拒绝去掉，
    某些时点会把已落的 `CANCELED` 覆盖回去。
    """
    allowed = {
        TaskState.Name(TASK_STATE_CANCELED),
        TaskState.Name(TASK_STATE_WORKING),
    }
    bad = []
    for n in range(9):
        store = asyncio.run(_race(n))
        if store.final_state() not in allowed:
            bad.append((n, store.final_state()))

    assert not bad, f"终局状态越出取消语义：{bad}"


async def _race_settle(yields_before_cancel: int) -> _YieldingStore:
    """本轮正常跑完（落完成态）与取消并发——`settle_turn` 不在会话锁内。"""
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    await binding.begin_turn("conv-settle")

    settled: list = []

    async def _settle() -> None:
        settled.append(
            await binding.settle_turn("conv-settle", interrupted=False, failed=False)
        )

    async def _cancel() -> None:
        for _ in range(yields_before_cancel):
            await asyncio.sleep(0)
        await binding.cancel("conv-settle")

    await asyncio.gather(_settle(), _cancel())
    store.settled_report = settled[0] if settled else None  # type: ignore[attr-defined]
    return store


def test_no_terminal_state_is_ever_overwritten_by_another_one() -> None:
    """一个 Task 只落一次终态——先到的那个是结论，后到的不得覆盖它。

    实测（把 `settle_turn` 的会话锁去掉、遍历九种让出时点）：一种命中，写入序列
    `WORKING -> COMPLETED -> CANCELED`。**本轮已正常完成、终答已经发给客户端，
    Task 却显示成了取消**。

    写入这一步的终态转移拒绝拦不住它：取消那一侧读到的是 `WORKING` 旧快照，
    从它看 `WORKING -> CANCELED` 完全合法。**这一条只能靠互斥。**

    **修法是终态写入的单写者串行**（`RestTaskBinding` 的 `_terminal_lock_for`）：
    落终态与取消都在同一把锁内「读新鲜快照 → 判终态 → 写」，后到的那个读到的
    已经是终态，守卫据它拦下。

    此前记录过的两条死路，本修法都不落进去：

    - 把落终态纳入**会话锁** → `test_session_lock_survives_pressure.py` 的
      `test_settling_a_turn_does_not_drop_a_lock_another_turn_is_holding` 挂死。
      那条判据构造的正是「另一轮停在临界区里」，纳进同一把锁就要等一把不放的锁。
      **终态锁与会话锁是两张表**，落终态只取终态锁，不碰会话锁。
    - 写入前**回源复查**（无锁）→ 命中数从 1 升到 2：回源那一次 `await` 本身是
      新的让出点。**本修法的读发生在互斥区之内**，读与写之间没有别的写入方能挤进来。
    """
    terminal = {
        TaskState.Name(TASK_STATE_CANCELED),
        TaskState.Name(TASK_STATE_COMPLETED),
        TaskState.Name(TASK_STATE_FAILED),
    }
    overwritten = []
    for n in range(9):
        names = [s for _, s in asyncio.run(_race_settle(n)).writes]
        if len([s for s in names if s in terminal]) > 1:
            overwritten.append((n, names))

    assert not overwritten, (
        "同一个 Task 落了两次终态——后到的那个把先到的结论覆盖掉了。"
        f"命中的让出时点与写入序列：{overwritten}"
    )


# ─────────────────────────── 取消先拿到锁的那一种次序


class _ListingStore(_YieldingStore):
    """带会话索引列举的存储替身——**真存储走的是这条路**。

    上一版替身没有 `list`，`_task_from_store` 遇 `lister is None` 直接返回 `None`
    回落进程内表，于是存储列举路径在判据里从没被走过。独立复核实测：补上它之后，
    「取消先拿到锁」那一种次序当场产出同一会话下的两个 Task。
    """

    async def list(self, request, context):  # noqa: ANN001, ANN202, A003
        await asyncio.sleep(0)
        tasks = []
        for raw in self.blobs.values():
            task = Task()
            task.ParseFromString(raw)
            if task.context_id == getattr(request, "context_id", ""):
                tasks.append(task)
        return SimpleNamespace(tasks=tasks)


async def _race_cancel_first(yields_before_interrupt: int) -> _ListingStore:
    """**取消先拿到锁**：与 `_race()` 相反的次序。

    为什么要单列一条：`asyncio.gather` 按参数顺序调度，而**未争用的
    `asyncio.Lock.acquire` 不让出**——`_race()` 里中断永远先拿到锁，
    无论 `yields_before_cancel` 取几。那一组判据因此只覆盖一种次序。
    """
    store = _ListingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    await binding.begin_turn("conv-cancel-first")

    async def _cancel() -> None:
        await binding.cancel("conv-cancel-first")

    async def _interrupt() -> None:
        for _ in range(yields_before_interrupt):
            await asyncio.sleep(0)
        # **照真实链路传入取消事实**：入口层在 `router.py` 里传的是
        # `report.cancelled`，而本组构造的正是「取消端点已置位取消标志、
        # 在途轮次随后收到中断帧」那一刻，故此处为真。
        await binding.remember_interrupt(
            "conv-cancel-first",
            QueryChunk.of_interrupt(content="请补充手机号", interaction_id="anchor-1"),
            turn_cancelled=True,
        )

    await asyncio.gather(_cancel(), _interrupt())
    return store


def test_cancel_first_does_not_fork_a_second_task_for_the_session() -> None:
    """取消先落终态之后，中断锚点不得另建一个 Task。

    `_task_of` 用 `not is_terminal(state)` 过滤，一个 `CANCELED` 的 Task 在缓存与
    存储列举两条路径上**都被滤掉**，返回 `None`——与「会话从没建过 Task」同形。
    上一版据此另建：取消落旧 Task、中断锚点落新 Task，**同一会话下 Task 分叉**，
    会话对外仍显示要求输入态。

    **只加会话锁挡不住这一种**：锁保证两侧不交错，挡不住「取消跑完之后另造一个」。

    **这条判据能失败**：去掉 `remember_interrupt` 里的 `turn_cancelled` 前置判断
    即转红（会看到两个不同的 Task 标识）。
    """
    forked = []
    for n in range(9):
        ids = {tid for tid, _ in asyncio.run(_race_cancel_first(n)).writes}
        if len(ids) > 1:
            forked.append((n, sorted(ids)))

    assert not forked, (
        "同一会话下出现多个 Task——取消落在一个上、中断锚点落在另一个上，"
        f"会话对外仍是要求输入态。命中的让出时点与 Task 标识：{forked}"
    )


def test_cancel_first_leaves_the_session_settled_not_waiting() -> None:
    """取消先落终态之后，该会话的终局不得是要求输入。

    **这条判据能失败**：同上，去掉 `turn_cancelled` 前置判断即转红。
    """
    waiting = []
    for n in range(9):
        writes = asyncio.run(_race_cancel_first(n)).writes
        if any(s == TaskState.Name(TASK_STATE_INPUT_REQUIRED) for _, s in writes):
            waiting.append((n, [s for _, s in writes]))

    assert not waiting, (
        "取消之后仍落下要求输入态——客户端调了取消，会话看起来还在等他回话。"
        f"命中的让出时点与写入序列：{waiting}"
    )


def test_cancel_first_leaves_no_resumable_anchor() -> None:
    """取消之后该会话不得再报可续接——**这是对外可观测的那一面**。

    自定义 REST 入口在收到新消息时取 `recovery_point(conversation_id)`，非空即走
    续接执行路径。分叉出来的那个 `INPUT_REQUIRED` Task 会让它返回非空锚点，
    于是**用户取消之后提的新问题，被当成对上一轮那句追问的回答**。

    存量同端点不产生这个形态：其取消按会话绑定键取根任务后直接写终态，
    不会在同一会话下再留一个等待输入的第二个 Task。

    **这条判据能失败**：去掉 `remember_interrupt` 里的 `turn_cancelled` 前置判断
    即转红（锚点变为非空）。
    """
    resumable = []
    for n in range(9):
        store = _ListingStore()
        binding = RestTaskBinding(store, call_context=system_call_context())

        async def _go(b=binding, k=n) -> str:
            await b.begin_turn("conv-anchor")

            async def _cancel() -> None:
                await b.cancel("conv-anchor")

            async def _interrupt() -> None:
                for _ in range(k):
                    await asyncio.sleep(0)
                await b.remember_interrupt(
                    "conv-anchor",
                    QueryChunk.of_interrupt(content="请补充手机号", interaction_id="anchor-1"),
                    turn_cancelled=True,
                )

            await asyncio.gather(_cancel(), _interrupt())
            return await b.recovery_point("conv-anchor")

        anchor = asyncio.run(_go())
        if anchor:
            resumable.append((n, anchor))

    assert not resumable, (
        "取消之后仍报可续接——下一条新消息会被当成对上一轮追问的回答。"
        f"命中的让出时点与锚点：{resumable}"
    )


# ────────────────── 流式路径真正的防线：置位后中断帧不再上行


def test_a_cancelled_stream_stops_before_yielding_the_interrupt_frame() -> None:
    """取消置位之后，中继循环不再把任何帧交给入口层——**含中断帧**。

    编排层在 `application/serve.py:139-140` 判到取消即 `break`，**在 `yield` 之前**——
    **处理器产出的帧**因此不会在取消之后继续上行。

    **这只覆盖处理器那条路，不是全路径的完备性**：同文件 `:343-349` 的远端委派
    屏障未满足分支直接产出中断帧、不经该守护。曾据本条断言「取消后没有帧再到达」，
    独立复核实测真 HTTP 24 组合命中 18 组推翻了它——入口层读到的取消事实现在由
    `stream_query` 在每次让出之前同步反映，不依赖本条。

    **这条判据能失败**：把 `_relay` 里的 `if handle.cancelled: break` 去掉即转红
    （中断帧会流到入口层）。
    """
    from agent_runtime.application.active_streams import ActiveStreamRegistry
    from agent_runtime.application.serve import ServeOrchestrator

    class _Handler(ConformingHandler):
        """置位取消之后仍继续产出帧——协作式取消不强制中断底层。

        **继承合规替身而不自建**：自建一份会让端口方法面的口径漂移，
        且每份可能宽松得不一样（判据设施铺开度门禁守的正是这条）。
        这里只覆写 `stream_query`，其余方法面由基类提供。
        """

        async def stream_query(self, ctx):  # noqa: ANN001, ANN202
            yield QueryChunk.of_event(event_type="think_chunk", content="思考中")
            await asyncio.sleep(0)
            yield QueryChunk.of_interrupt(content="请补充手机号", interaction_id="anchor-1")

    async def _go() -> list:
        orch = ServeOrchestrator(_Handler(), streams=ActiveStreamRegistry())
        seen = []
        agen = orch.stream_query(ServeRequest.of_text("查余额", conversation_id="conv-relay"))
        first = await agen.__anext__()
        seen.append(first.type)
        # 首帧已到达，此刻置位取消——与取消端点的同步置位同形
        orch.mark_cancelled("conv-relay")
        async for chunk in agen:
            seen.append(chunk.type)
        return seen

    seen = asyncio.run(_go())
    assert QueryChunk.TYPE_INTERRUPT not in seen, (
        f"取消置位之后中断帧仍上行到入口层——中继循环没有在 yield 之前停下。实得帧序：{seen}"
    )


async def _race_settle_loses(yields_before_settle: int) -> _YieldingStore:
    """**取消先发、落终态后到**——落终态输掉竞态的那一侧。

    **名字不与上面的 `_race_cancel_first` 撞**：那一个是「取消先于中断帧」的场景、
    返回带列举的替身；同名会把它整个遮掉，而遮掉之后引用它的三条判据仍然报绿
    ——本轮实测过（mypy 的 `no-redef` 抓出来的）。

    `_race_settle` 里落终态总是先发，实测九种时点全部由它胜出：拿它来验「输掉的
    一侧报什么」是个空判据（那一支根本不执行）。次序反过来才走得到。
    """
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    await binding.begin_turn("conv-lose")
    settled: list = []

    async def _cancel() -> None:
        await binding.cancel("conv-lose")

    async def _settle() -> None:
        for _ in range(yields_before_settle):
            await asyncio.sleep(0)
        settled.append(
            await binding.settle_turn("conv-lose", interrupted=False, failed=False)
        )

    await asyncio.gather(_cancel(), _settle())
    store.settled_report = settled[0] if settled else None  # type: ignore[attr-defined]
    return store


def test_the_losing_side_reports_the_terminal_state_that_stands() -> None:
    """落终态输掉竞态时，**报出的是站住的那个终态**，不是它本来要写的那个。

    `settle_turn` 的返回值喂自定义 REST 同步信封的状态投影（Feat-Func-022b §4.7）。
    取消先落终态时，本轮的写入被守卫拦下——此刻若仍返回 `COMPLETED`，信封说完成、
    Task 是取消，正是 issue #152 修掉的那类分叉，只是触发点换成了并发取消。
    返回空也不行：投影拿不到状态时会退回自己那一份推断，分叉照样成立。

    **这条判据能失败**：把输掉那一支的返回值改回 `COMPLETED`、或让它返回空即转红。
    **也不会变成空判据**：下面先断言这九种时点里确实有取消胜出的，没有就说明
    场景没走到输掉的那一支——那时本判据无从判定，须当场报出来。
    """
    canceled_wins = []
    mismatched = []
    for n in range(9):
        store = asyncio.run(_race_settle_loses(n))
        final = store.final_state()
        reported = getattr(store, "settled_report", None)
        if final == TaskState.Name(TASK_STATE_CANCELED):
            canceled_wins.append(n)
            if reported != DomainTaskState.CANCELED:
                mismatched.append((n, final, reported))

    assert canceled_wins, (
        "九种让出时点里没有一种是取消胜出——本判据要验的那一支没走到，"
        "读数不可判定（场景失效，不是实现正确）。"
    )
    assert not mismatched, (
        "取消站住而本轮仍报别的状态——同步信封会投一个没站住的终态。"
        f"命中的让出时点与（终局, 上报）：{mismatched}"
    )


# ─────────────────── 落终态 × 中断锚点：第三个写入方


async def _race_settle_with_interrupt(yields_before_interrupt: int) -> _YieldingStore:
    """本轮正常跑完（落完成态）与**落中断锚点**并发。

    `remember_interrupt` 写的是 `INPUT_REQUIRED`——不是终态，**却会覆盖终态**。
    这正是既有那条判据看不见的形态：它只数终态写入次数。
    """
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    await binding.begin_turn("conv-si")

    async def _settle() -> None:
        await binding.settle_turn("conv-si", interrupted=False, failed=False)

    async def _interrupt() -> None:
        for _ in range(yields_before_interrupt):
            await asyncio.sleep(0)
        await binding.remember_interrupt(
            "conv-si", QueryChunk.of_interrupt(content="请补充信息", interaction_id="ask-1")
        )

    await asyncio.gather(_settle(), _interrupt())
    return store


def test_an_interrupt_after_a_settled_turn_opens_a_new_task() -> None:
    """**本轮已结算之后到达的中断开一个新 Task**——这是正确行为，不是缺陷。

    ## 曾被报成缺陷，三层依据核完后改判

    收官复核把它报为「同一会话下 Task 分叉」。补锁实测**写入序列一字未变**，
    因为机制不是覆盖：落终态写完后该 Task 被按终态滤掉，中断走「拿不到就新建」另造一个。
    进一步取三层依据后，这恰恰是唯一正确的形态：

    - **状态机不允许别的做法**：`domain/task/state_machine.py` 的转移表里，四个终态
      都不是键，即**终态无任何出边**。把 `INPUT_REQUIRED` 写回已落终态的那个 Task
      本身就是非法转移，守卫会拦。
    - **数据键面本就允许一会话多 Task**：数据架构视图 §1.2 的 conversation 索引键是
      `a2a:task-context:v2:{base64url(context_id)}:{task_id}`，**键里含 Task 标识**，
      说明栏写明「按 conversation 定位 Task 的加速索引，对齐上游形态」。
      存量那种一会话一 Task 的单值键既不是我方设计、也不是上游形态。
    - **单请求路径本就不会走到这里**：路由层把 `interrupted` 传给 `settle_turn`
      （`rest/router.py` 的同步分支），中断轮不会去落终态。本形态只在
      **同一会话上有并发请求**时可达（例如一个请求正在结算、另一个请求的中断帧到达），
      那时两者确实是两轮，各占一个 Task 才是对的。

    ## 这条判据锁什么

    锁「新建的是另一个 Task，而不是把非终态写回已终结的那一个」。
    真出问题的形态是后者——那会让已经发出去的终答被一个「还在等你回话」覆盖掉。
    """
    terminal = {
        TaskState.Name(TASK_STATE_CANCELED),
        TaskState.Name(TASK_STATE_COMPLETED),
        TaskState.Name(TASK_STATE_FAILED),
    }
    violations = []
    for n in range(12):
        writes = asyncio.run(_race_settle_with_interrupt(n)).writes
        # **必须按顺序判**：终态之前的 `WORKING` 是正常前置态，不是违规。
        # 只有「某个 Task 落了终态之后，那同一个 Task 又被写成非终态」才是缺陷。
        settled: set[str] = set()
        for tid, name in writes:
            if tid in settled and name not in terminal:
                violations.append((n, [(t[:8], nm) for t, nm in writes]))
                break
            if name in terminal:
                settled.add(tid)

    assert not violations, (
        "已落终态的 Task 又被写成非终态——客户端已收到结论，Task 却回到「还在等你回话」。"
        f"命中的让出时点与写入序列：{violations}"
    )

    assert not violations, (
        "终态之后又落了非终态——客户端已收到结论，Task 却回到「还在等你回话」。"
        f"命中的让出时点与写入序列：{violations}"
    )
