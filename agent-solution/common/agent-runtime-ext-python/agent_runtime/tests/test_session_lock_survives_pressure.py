# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""会话串行化锁在压力下不丢互斥的判据（状态外置 · 对外兼容）。

## 它锁的是什么

`agent_runtime/adapters/inbound/rest/task_binding.py` 的会话锁护的是「查不到就新建」
那段读—改—写。护不住时，同一会话的两条并发消息各自查空、各自建 Task，
同一会话下挂两个 `WORKING`；落败的那个悬到存储过期，后续寻址取列举顺序里第一个
非终态任务——**中断落在 A 上而续接读到 B**。

修前锁表是按容量逐出最旧者的有界映射，而逐出**按写入顺序、读取不刷新位置**，
于是被逐出的恰恰可能是正被持有的那一把。独立复核实测：N=200（未超容量）
重复 Task 0/200；N=400（超容量）重复 Task **400/400**；对照组（不逐出）互斥成立
——差异只由逐出引起。

## 为什么这一组判据必须把容器放回使用现场

修前已有 `agent_runtime/tests/test_waiting_registry_bounded.py` 六条，
但它们只对着容器本身验容量与逐出顺序，**没有一条把容器放回它的使用现场**。
同一个容器件被两处复用，而两处对「丢一条」的容忍度相反：

| 使用现场 | 丢一条的代价 |
|---|---|
| 等待点表 `_task_ids` | 退化为一次新查询——最坏重新起一个 Task |
| 锁表 `_locks` | **互斥当场消失** |

代价分析当时只做了前者，后者直接套用了「同上有界」。故这一组一律经
`RestTaskBinding` 的真实入口（`begin_turn`）施压，不碰容器内部。

## 让出点是必需的，不是为了「制造」竞态

`asyncio` 只在 `await` 真正挂起时切换协程。存储替身若在 `list()` 里一次都不挂起，
两条协程会各自跑完整段临界区才轮到对方，**任何互斥缺陷都测不出来**——
判据会在有缺陷的代码上照样绿。本模块的存储替身因此在查询处让出一次，
它模拟的是真实存储必然存在的 IO 等待，不是人为构造。

## 每条判据怎样会失败

- 锁表回到「按容量逐出」→ 高并发那条红（超容量的会话拿到不同的锁）
- 使用者计数改在取锁之后再加 → 涌入那条红（等待者被当成无人使用而删表）
- 删除条目时不看计数 → 涌入那条与并发那条都红
- `_forget` 重新去 `pop` 锁表 → 收尾那条红
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

from a2a.types.a2a_pb2 import TASK_STATE_INPUT_REQUIRED, ListTasksRequest, ListTasksResponse, Task

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.rest.task_binding import (
    ConversationTaskConflict,
    RestTaskBinding,
)

#: 施压规模。**必须大于修前锁表的容量**（`waiting_registry.WAITING_CAPACITY` = 256），
#: 否则走不到逐出分支，缺陷不暴露——独立复核实测 N=200 时重复 Task 0/200、
#: N=400 时 400/400，差别只在有没有越过容量线。
_PRESSURE = 400


class _YieldingStore:
    """会在查询处让出一次的最小任务存储。

    让出点放在 `list()`：那正是临界区里「查不到就新建」的查询步，
    真实存储在这一步必然有 IO 等待。不让出则两条协程各自跑完才轮到对方，
    互斥缺陷在判据里不可见。
    """

    def __init__(self) -> None:
        self.tasks: dict[str, Task] = {}

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        return self.tasks.get(task_id)

    async def save(self, task: Task, context: Any) -> None:
        self.tasks[task.id] = task

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        # **先取快照，再让出**——顺序反了这一组判据会整体失去判别力。
        #
        # 真实存储的查询结果在网络往返期间就已固定：响应里装的是查询那一刻的数据，
        # 之后别人写进去的东西不会回填进这个已发出的响应。
        #
        # 若在取快照**之前**让出，后到的协程恢复时会看见先到者刚写入的 Task，
        # 于是「两条都查空、两条都新建」这个竞态根本构造不出来——本模块实测过：
        # 那种写法下把整个锁去掉，四条判据照样全绿。
        wanted = params.context_id
        snapshot = [
            t for t in self.tasks.values() if not wanted or t.context_id == wanted
        ]
        await asyncio.sleep(0)
        return ListTasksResponse(tasks=snapshot)


def _tasks_of(store: _YieldingStore, conversation_id: str) -> list[Task]:
    return [t for t in store.tasks.values() if t.context_id == conversation_id]


def test_concurrent_turns_on_one_conversation_produce_one_task() -> None:
    """同一会话上并发开多轮，只产生一个 Task；其余七轮见它正在工作，回会话忙（上游 `resolveTaskId`）。

    这是互斥本身的判据：两条协程各自查空、各自新建即得两个 Task，
    而那正是锁要挡的东西。
    """
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _go() -> list:
        return await asyncio.gather(*(binding.begin_turn("conv-hot") for _ in range(8)), return_exceptions=True)

    results = asyncio.run(_go())
    busy = [r for r in results if isinstance(r, ConversationTaskConflict) and r.code == "conversation_busy"]
    assert len(busy) == 7, f"八轮里只有一轮起得来，其余七轮应回会话忙：{results!r}"

    tasks = _tasks_of(store, "conv-hot")
    assert len(tasks) == 1, (
        f"同一会话下产生了 {len(tasks)} 个 Task——串行化锁没护住「查不到就新建」。"
        f"后续寻址取列举顺序里第一个非终态任务，中断会落在一个上而续接读到另一个"
    )


def test_other_conversations_flooding_in_do_not_evict_a_lock_in_use() -> None:
    """临界区还开着时，大量别的会话涌入，不会挤掉本会话正在用的那把锁。

    ## 这是修前那个缺陷的精确形态

    修前锁表按写入顺序逐出最旧者且读取不刷新位置——`conv-hot` 的锁在它的临界区
    还开着的时候就成了「最旧」的那一条，涌入超过容量的会话即把它逐出。
    下一条 `conv-hot` 消息于是拿到另一把锁，两条协程同时在临界区内。

    施压规模 `_PRESSURE` 大于修前容量；小于容量时走不到逐出分支，此判据不具判别力。
    """
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _go() -> list:
        # `conv-hot` 的两条消息并发发出，中间夹着 `_PRESSURE` 个别的会话。
        # 三者一起跑，故涌入确实发生在 `conv-hot` 的临界区窗口之内。
        # 锁护住时第二条读到第一条已推的工作中，回会话忙（上游 `resolveTaskId`）；锁被挤掉时两条都查空、各建一个。
        return await asyncio.gather(
            binding.begin_turn("conv-hot"),
            *(binding.begin_turn(f"conv-{i}") for i in range(_PRESSURE)),
            binding.begin_turn("conv-hot"),
            return_exceptions=True,
        )

    results = asyncio.run(_go())
    unexpected = [r for r in results if isinstance(r, BaseException) and not isinstance(r, ConversationTaskConflict)]
    assert not unexpected, f"除会话忙之外不应有别的异常：{unexpected[:3]}"

    hot = _tasks_of(store, "conv-hot")
    assert len(hot) == 1, (
        f"{_PRESSURE} 个别的会话涌入后，`conv-hot` 下产生了 {len(hot)} 个 Task——"
        f"它正在用的那把锁被挤掉了。这条路径上没有任何错误信号：两个 Task 都写成功，"
        f"落败的那个悬到存储过期为止"
    )


def test_every_conversation_under_pressure_keeps_its_own_mutual_exclusion() -> None:
    """稳态高并发下，每个会话各自的互斥都成立。

    独立复核的持久形态：N 个会话第一轮各发一条（临界区都开着），随后第二轮各发一条。
    修前 N 超过容量时**每一个会话都重复**（400/400）。
    """
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _go() -> list:
        ids = [f"conv-{i}" for i in range(_PRESSURE)]
        await asyncio.gather(*(binding.begin_turn(c) for c in ids))
        # 第二轮各会话读到第一轮推的工作中，回会话忙；锁失效时则会查空新建、出现重复 Task。
        return await asyncio.gather(*(binding.begin_turn(c) for c in ids), return_exceptions=True)

    second = asyncio.run(_go())
    assert all(isinstance(r, ConversationTaskConflict) and r.code == "conversation_busy" for r in second), (
        f"第二轮应全部回会话忙：{[r for r in second if not isinstance(r, ConversationTaskConflict)][:3]}"
    )

    conversations = [f"conv-{i}" for i in range(_PRESSURE)]
    duplicated = [c for c in conversations if len(_tasks_of(store, c)) != 1]
    assert not duplicated, (
        f"{len(duplicated)}/{_PRESSURE} 个会话下出现了重复 Task（例如 {duplicated[:3]}）——"
        f"稳态并发超过锁表容量后互斥整体失效"
    )


def test_the_lock_table_converges_after_the_pressure_passes() -> None:
    """压力过去后锁表收敛回空——用完即删，不靠任何清理点被走到。

    ## 为什么这条与上面三条必须并存

    只有上面三条时，把锁表改成永不删除的普通字典同样全绿——而那是原先要用「有界」
    解决的那个问题：中断后被放弃的会话走不到 `_forget`，每个来过的会话都留一把锁。
    只有本条时，按容量逐出同样全绿。**两侧一起钉住，才排除掉「以丢互斥换收敛」
    和「以泄漏换互斥」这两个方向。**
    """
    store = _YieldingStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _go() -> None:
        await asyncio.gather(
            *(binding.begin_turn(f"conv-{i}") for i in range(_PRESSURE))
        )

    asyncio.run(_go())

    remaining = len(binding._locks)  # noqa: SLF001  收敛性只能从表本身读
    assert remaining == 0, (
        f"{_PRESSURE} 个会话跑完后锁表仍有 {remaining} 条——条目没有在最后一个使用者"
        f"退出时删除，进程活多久涨多久"
    )


class _GatedStore(_YieldingStore):
    """写入处可被逐个放行的存储替身，用来把协程停在临界区**内部**。

    ## 为什么闸设在写入而不是查询

    查询有两条路：会话索引命中时走 `get`、未命中才走 `list`。闸设在 `list`，
    第二条以后的请求会从捷径绕过去，测试就会永远等一个到不了的信号。
    每条路径都必然经过写入，闸设在这里才对每一次调用都成立。
    """

    def __init__(self) -> None:
        super().__init__()
        self.arrived = asyncio.Semaphore(0)   # 每有一条进到写入处就 +1
        self.gates: list[asyncio.Event] = []  # 逐条对应的放行闸

    async def save(self, task: Task, context: Any) -> None:
        gate = asyncio.Event()
        self.gates.append(gate)
        self.arrived.release()
        await gate.wait()
        self.tasks[task.id] = task


def test_the_entry_stays_while_another_coroutine_is_waiting_for_it() -> None:
    """持有者退出临界区时，若还有协程在等这把锁，条目必须留在表里。

    ## 为什么锁住的是这个不变量，而不是某个错误结果

    互斥失效时错误结果是否出现，取决于两处临界区读写的交错次序，只有碰巧的交错才观测得到；
    「两条都在任何人写入之前查空」的形态已由上面三条判据锁住。

    所以这一条不去构造一个碰巧观测得到的错误，而直接钉住修法承重的那个不变量：
    **判定「能不能删」的依据是使用者计数，而使用者包含等在锁上的协程。**
    它一破，等待者与后来者就会各拿一把锁，两处临界区的写入不再互斥，结果随交错次序而变，
    是一个不可复现的偶发缺陷。

    观测点是锁表本身：不复刻计数的实现，只断言「这一条还在不在」。
    """
    store = _GatedStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    seen: dict[str, bool] = {}

    async def _go() -> None:
        holder = asyncio.ensure_future(binding.begin_turn("conv-hot"))
        await store.arrived.acquire()      # 甲已在临界区内，停在写入处

        #: 乙用同一把会话锁的另一个使用者 `cancel`：它要写回取消终态、必经写入处。同会话的第二次起轮
        #: 读到甲已推的工作中会回会话忙、走不到写入处，观测不到「乙在临界区内」这一刻。
        waiter = asyncio.ensure_future(binding.cancel("conv-hot"))
        await asyncio.sleep(0)             # 乙已排在锁上等待

        store.gates[0].set()               # 放行甲：它写完即退出临界区
        await holder

        await store.arrived.acquire()      # 乙已被唤醒并进到临界区内
        seen["present"] = "conv-hot" in binding._locks  # noqa: SLF001

        for gate in store.gates:
            gate.set()
        await waiter

    asyncio.run(_go())

    assert seen["present"], (
        "持有者退出时锁表那一条被删掉了，而当时还有协程等在这把锁上——"
        "该协程手里握着旧条目的引用，照常拿到锁、照常跑完，全程无错误信号；"
        "此后到达的请求查不到条目，会新建另一把锁，两条协程于是各持一把同进临界区"
    )


def test_settling_a_turn_does_not_drop_a_lock_another_turn_is_holding() -> None:
    """一轮落终态时解除寻址索引，**不能顺手删掉别人正在用的锁**。

    落终态走的是 `settle_turn`，它解除索引的那一步在临界区**之外**；此刻同会话的
    下一轮完全可能已经进来并持有着锁。把锁表那一条也删掉，等价于上一条判据里的
    那个窗口，只是触发点从「持有者退出」换成了「另一轮落终态」。
    """
    store = _GatedStore()
    binding = RestTaskBinding(store, call_context=system_call_context())
    seen: dict[str, bool] = {}

    async def _go() -> None:
        opening = asyncio.ensure_future(binding.begin_turn("conv-hot"))
        await store.arrived.acquire()
        store.gates[-1].set()
        await opening
        # 上一轮以中断收尾（要求输入），下一轮才接得上它：起轮读到工作中会回会话忙、走不到写入处
        # （上游 `resolveTaskId`）。中断那一步落状态的路径不经本判据的写入闸，这里直接在替身存储里置好前提。
        store.tasks[opening.result()].status.state = TASK_STATE_INPUT_REQUIRED

        # 下一轮已进入临界区并持有锁（停在写入处）。
        nxt = asyncio.ensure_future(binding.begin_turn("conv-hot"))
        await store.arrived.acquire()
        holder_gate = store.gates[-1]

        # 此时另一路把上一轮落终态。**落终态不走临界区**，它与持有锁的那一轮并行。
        settling = asyncio.ensure_future(
            binding.settle_turn("conv-hot", interrupted=False, failed=False)
        )
        await store.arrived.acquire()
        # 只放行落终态那一条，让它**跑完**——解除索引发生在写入之后，
        # 不等它跑完就去看表，看到的是它还没走到那一步的状态（此判据早先即如此，
        # 于是「落终态顺手删锁」这个变异抓不到）。
        store.gates[-1].set()
        await settling

        seen["present"] = "conv-hot" in binding._locks  # noqa: SLF001

        holder_gate.set()
        for gate in store.gates:
            gate.set()
        await nxt

    asyncio.run(_go())

    assert seen["present"], (
        "落终态解除寻址索引时，把同会话另一轮正持有的锁一并删掉了——"
        "锁表的生命周期只能由持有与等待它的协程决定，不能由别处的清理顺手处置"
    )
