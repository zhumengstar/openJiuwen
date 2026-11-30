# coding: utf-8

"""任务对象的会话槽位登记（Feat-DFX-002b 任务对象工厂篇 §4.1，应用层）。

## 它管什么

每个任务一个独立的 Agent 对象，任务结束销毁；管理器负责三件事：

1. **同会话互斥**：先同步占位，再调工厂 `create`。占位期间（创建中、初始化中）该会话
   的另一次 `acquire` 立即得 `ConversationBusyError`，不调用工厂、不做白费的创建与销毁。
2. **创建后、发布前的初始化接缝**：`set_agent_initializer` 绑定的回调在 `create` 返回
   之后、登记为活跃对象之前调用；回调失败则先销毁已创建的对象、再撤占位、最后重抛**原**
   异常（销毁的失败只作为附带原因挂在原异常上，不盖掉它）。
3. **销毁恰好一次**：`release` 只在「该会话当前登记的就是这个对象」时移出登记并调一次
   工厂 `destroy`；重复释放、陈旧释放、`None` 都是空操作，不扰动后继对象。

## 三条不给的能力，各有理由

- **不加锁，不串行创建**（详设 §4.1.2 第 3 条）：不同会话的创建与初始化并行。权威文档里
  「过渡期串行创建不得移除」的几条与 Java 实现不一致，按「有 Java 实现就照 Java」取实现，
  台账第 92 条登记。单写者假设：槽位表只在事件循环线程上读写，原子性靠「检查与写入之间
  没有挂起点」保证。
- **不碰存储、不碰框架类型**：任务对象在这里是不透明的 `object`；模块级与函数体内都不得
  导入 `openjiuwen`／`a2a`（判据 `test_agent_instances_import_boundary.py`）。
- **不设超时**（FEAT-056 §5.1.5）：创建、初始化与销毁的有界等待是工厂的责任。

## 两个容易写错的地方

**销毁要 `asyncio.shield`**：`destroy` 在 shield 下执行、任务引用留在在途集合里直到完成。
调用方被取消时销毁仍会完成且恰好一次——否则槽位已释放而对象还在，工厂的资源就漏了。

**槽位在销毁之前释放**，销毁进行期间该会话可直接获取新对象（直接路径下新旧两个对象短时
并存，详设 §4.1.2 竞态窗口 2）；经编排器的主路径上令牌条目挡着，新请求得忙冲突。
"""
from __future__ import annotations

import asyncio
import inspect
import logging
import time
from typing import Awaitable, Callable, Dict, Optional, Set, Union

from agent_runtime.ports.task_agent import AgentFactory

_logger = logging.getLogger(__name__)

#: 初始化回调：收一个刚创建的对象，返回 `None` 或可等待对象（对应上游 `Consumer<Object>`）。
AgentInitializer = Callable[[object], Union[None, Awaitable[None]]]


class ConversationBusyError(RuntimeError):
    """同一会话已有进行中（占位或活跃）的任务对象。

    文案逐字取自上游 `ConversationBusyException`；处理器把它转成 `TaskAgentRejected`
    时不再改文案，所以这里的一个字都会上线到 A2A 的 Task 状态消息里。
    """


#: `release` 里「该会话没有条目」的哨兵——不能复用 `_Placeholder`，否则 `agent` 恰好是
#: 占位符类型时判定失去意义（占位符本不该出现在调用方手里，这里只是把边界写死）。
_MISSING = object()


class _Placeholder:
    """会话槽位的占位符：表示「该会话的创建或初始化正在进行」。

    **它不会被交给任何调用方**——初始化回调只收到工厂返回的对象。它存在的唯一理由是让
    「检查是否忙」与「登记为活跃」之间不需要挂起点也能挡住第二个 `acquire`。
    """

    __slots__ = ()


async def _await_maybe(value: object) -> object:
    """工厂与回调的两个方法都可以是普通函数或协程函数：返回可等待对象就等待之。

    **普通函数在事件循环线程上同步执行**（不被放进线程池）——本仓不引入执行池，耗时的
    创建应写成协程。这条约束写在 `AgentFactory.create` 的契约里。
    """
    if inspect.isawaitable(value):
        return await value
    return value


class AgentInstanceManager:
    """会话槽位登记与对象生命周期（对齐上游 `AgentInstanceManager`）。

    一个处理器持有一个管理器，管理器持有一个工厂；管理器**不持有锁**。
    """

    def __init__(self, factory: AgentFactory) -> None:
        #: 会话标识 → 占位符或工厂返回的对象。
        self._slots: Dict[str, object] = {}
        #: 在途销毁任务的引用。事件循环对任务只持弱引用，没人引用的销毁任务可能在跑完前
        #: 被回收；任务完成即移出（沿 `application/serve.py` 的 `_schedule_detached`）。
        self._destroying: Set["asyncio.Future[Optional[BaseException]]"] = set()
        #: 创建后、发布前的初始化回调；未绑定为 `None`。
        self._initializer: Optional[AgentInitializer] = None
        #: 是否已有过一次 `acquire`（**无论结局，含忙冲突**）。绑定只允许在它之前。
        self._acquisition_started = False
        self._factory = factory

    # ── 初始化接缝 ──────────────────────────────────────────────

    def set_agent_initializer(self, initializer: AgentInitializer) -> None:
        """绑定创建后、发布前的初始化回调。**只能在第一次 `acquire` 之前绑定一次**。

        第一次 `acquire` 无论以何种结局结束（含忙冲突）都算「获取已开始」——否则绑定可以
        落在某个会话已经取到对象之后，那份对象就绕过了初始化。
        """
        if self._acquisition_started:
            raise RuntimeError(
                "AgentInstanceManager: initializer must be bound before the first acquire"
            )
        if self._initializer is not None:
            raise RuntimeError("AgentInstanceManager: initializer is already bound")
        self._initializer = initializer

    # ── 取与还 ──────────────────────────────────────────────────

    async def acquire(self, conversation_id: str) -> object:
        """为 `conversation_id` 取一个新建的任务对象，并登记为该会话的活跃对象。

        写序：同步占位 → `await create` →（若已绑定）`await` 初始化回调 → 登记对象。
        失败向「会话短暂显示忙」一侧偏移，而不是向「出现两个对象」一侧。
        """
        self._acquisition_started = True
        # 「检查是否忙」与「写占位」之间**没有挂起点**——这是同会话互斥的全部依据，
        # 实现不得在这两行之间插入 `await`。
        if conversation_id in self._slots:
            raise ConversationBusyError(
                f"Conversation already has an active or initializing agent: {conversation_id}"
            )
        placeholder = _Placeholder()
        self._slots[conversation_id] = placeholder

        agent: Optional[object] = None
        try:
            agent = await _await_maybe(self._factory.create())
            if agent is None:
                # 文案逐字取自上游（`IllegalStateException`）：工厂返回空是装配错误，
                # 不是「没有对象可用」的常态。
                raise RuntimeError(
                    f"AgentFactory.create() returned null for conversation: {conversation_id}"
                )
            if self._initializer is not None:
                try:
                    await _await_maybe(self._initializer(agent))
                except BaseException as primary:
                    await self._discard_after_failed_initialization(
                        conversation_id, agent, primary
                    )
                    raise
            # 登记发生在最后一个 `await` 之后；未绑定回调时，create 返回到这里没有挂起点。
            self._slots[conversation_id] = agent
            return agent
        except BaseException:
            # 创建抛错、返回空、被取消：撤销占位后重新抛出，会话保持可再获取。
            # 初始化失败的分支已经销毁过对象，这里只撤占位。
            if self._slots.get(conversation_id) is placeholder:
                del self._slots[conversation_id]
            raise

    async def release(self, conversation_id: str, agent: object) -> None:
        """释放该会话登记的这个对象；返回时销毁已完成（调用方被取消时除外，见下）。

        仅当登记的就是这个对象（同一性 `is`；上游是值相等 `equals`，两者只在工厂对象
        重写相等性时不同）才移出登记并调一次 `destroy`。移出登记是同步的、先于第一次挂起。
        """
        if self._slots.get(conversation_id, _MISSING) is not agent:
            return
        del self._slots[conversation_id]
        task = self._schedule_destroy(conversation_id, agent)
        # shield：调用方被取消时销毁仍会完成且恰好一次（任务引用留在在途集合里）。
        await asyncio.shield(task)

    @property
    def active_count(self) -> int:
        """槽位表里已登记为对象的条目数。

        **不含占位符**（创建中、初始化中）与已移出登记、正在销毁的对象；同步读，无副作用。
        供「取到对象」日志里的「当前活跃对象数」使用（Java 管理器没有对应物，本侧自定）。
        """
        return sum(1 for value in self._slots.values() if not isinstance(value, _Placeholder))

    # ── 销毁 ────────────────────────────────────────────────────

    def _schedule_destroy(
        self, conversation_id: str, agent: object
    ) -> "asyncio.Future[Optional[BaseException]]":
        task = asyncio.ensure_future(self._destroy(conversation_id, agent))
        self._destroying.add(task)
        task.add_done_callback(self._destroying.discard)
        return task

    async def _destroy(
        self, conversation_id: str, agent: object
    ) -> Optional[BaseException]:
        """销毁一个对象，失败**不抛出**：返回异常实例供调用方决定怎么记。

        `release` 把它吞掉（销毁失败不得改变请求结果，也不向调用方传播）；初始化失败的
        清理把它作为附带原因挂在原异常上。日志在这里统一打一次（`release` 与初始化失败
        两条路径都经此处），级别 WARNING、只记异常类型名——异常消息里可能有凭据或请求
        内容（详设 §9 的禁止入日志栏）。
        """
        started = time.monotonic()
        try:
            await _await_maybe(self._factory.destroy(agent))
        # 取消**不经此处**：`CancelledError` 在 3.8+ 继承 `BaseException`，下面的 `except Exception`
        # 本就不吞它，取消照常向外传播（被 shield 屏蔽的是调用方的等待，不是销毁本身）。
        # 别把它加回来——`except ...: raise` 既多余，也会被 CodeCheck G.ERR.13 判为原样重抛。
        except Exception as exc:
            _logger.warning(
                "AgentInstanceManager: agent destroy failed (conversation=%s): %s",
                conversation_id,
                type(exc).__name__,
            )
            return exc
        _logger.debug(
            "AgentInstanceManager: agent destroyed (conversation=%s) in %.1f ms",
            conversation_id,
            (time.monotonic() - started) * 1000.0,
        )
        return None

    async def _discard_after_failed_initialization(
        self, conversation_id: str, agent: object, primary: BaseException
    ) -> None:
        """初始化回调失败：先销毁已创建的对象，再（由调用方）撤占位，最后重抛原异常。

        销毁自己再失败时，把异常类型名作为附带原因挂在原异常上，**不盖掉它**——调用方
        看到的原因必须是初始化失败，而不是清理由此失败。
        """
        task = self._schedule_destroy(conversation_id, agent)
        try:
            failure = await asyncio.shield(task)
        except asyncio.CancelledError:
            # 调用方在等待销毁时被取消：销毁在 shield 下继续，必定完成一次；原异常（可能
            # 就是取消本身）照常抛出。
            return
        if failure is not None:
            primary.add_note(
                f"destroy failed during initializer cleanup: {type(failure).__name__}"
            )
