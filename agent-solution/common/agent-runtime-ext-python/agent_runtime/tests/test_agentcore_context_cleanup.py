# coding: utf-8

"""会话上下文清理的判据（Feat-Func-001b 的 `clear_session` 一侧）。

## 它守什么

`clear_session` 要做两件事：释放框架会话、清理会话上下文。第二件事经
「资源管理器 → 智能体 → 上下文引擎」这条路径拿到引擎再调它的清理方法。

**该路径的第一环是协程**：实际安装的框架包里
`ResourceManager.get_agent` 是 `async def`（`core/runner/resources_manager/
resource_manager.py:277`）。不 await 就取属性，拿到的是协程对象，
`getattr(coroutine, "context_engine", None)` **恒为 None**——于是清理静默不发生，
每次还多泄漏一个未等待的协程。

**这类缺陷不会报错**：清理不发生时没有异常、没有告警，只是重置会话后
用户仍看得见上一轮对话。同一条路径上的 `resolve_skill_target` 已经踩过
并处理了这个坑（那里显式 `inspect.isawaitable` 后 await），本组把同一保证
落到上下文清理这一侧。

**期望值来源是独立事实源**：`get_agent` 的协程形态取自实际安装的框架包
的方法声明，不是从我方代码推出来的。

**这组判据必须能红**，三个解析点逐个变异实测过：

| 变异 | 实测转红的判据 |
|---|---|
| 删掉 `_context_engine` 里的 await | 「协程解析器仍清理」与「只解析一次」两条 |
| 把该处的可等待判定改成恒假 | 同上两条 |
| 删掉另两个解析点（`resolve_skill_target` 一侧）的 await | **不红**——它们各自由别的判据守，不由本组守 |

第三行是刻意记下来的：本组的锚点**精确落在上下文清理这一条路径上**，
不越界替别的路径背书。第一次跑变异时改错了位置（删的是最后一处而非
本方法里那处），读数是「零条转红」——那不是判据弱，是变异点没打中。
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler


class _ContextEngine:
    def __init__(self) -> None:
        self.cleared: list[str] = []

    async def clear_context(self, session_id: str) -> None:
        self.cleared.append(session_id)


class _Agent:
    def __init__(self, engine) -> None:
        self.context_engine = engine


class _AsyncResourceMgr:
    """资源管理器替身：`get_agent` **是协程**，与实际安装的框架包一致。"""

    def __init__(self, agent) -> None:
        self._agent = agent
        self.calls = 0

    async def get_agent(self, agent_id: str):
        self.calls += 1
        return self._agent


class _SyncResourceMgr:
    """`get_agent` 是同步的形态——旧版框架或自定义执行后端可能如此。"""

    def __init__(self, agent) -> None:
        self._agent = agent

    def get_agent(self, agent_id: str):
        return self._agent


class _Runner:
    def __init__(self, resource_mgr) -> None:
        self.resource_mgr = resource_mgr

    @staticmethod
    async def clear_session(*args, **kwargs) -> None:
        return None


def _handler(resource_mgr) -> AgentCoreHandler:
    return AgentCoreHandler(runner=_Runner(resource_mgr), agent_id="agent-1")


async def test_context_engine_is_cleared_when_the_resolver_is_a_coroutine():
    """`get_agent` 是协程时，上下文清理仍要真的发生。

    这是真实框架的形态。失败条件（实测）：解析处不 await，本条转红——
    因为拿到的协程对象上取不到 `context_engine`，清理被静默跳过。
    """
    engine = _ContextEngine()
    handler = _handler(_AsyncResourceMgr(_Agent(engine)))

    await handler.clear_session("conv-1")

    assert engine.cleared == ["conv-1"]


async def test_context_engine_is_cleared_when_the_resolver_is_synchronous():
    """`get_agent` 是同步的时候同样要清理——两种形态都认。

    固定的是**契约**（拿得到实例）而非它同步还是异步。
    """
    engine = _ContextEngine()
    handler = _handler(_SyncResourceMgr(_Agent(engine)))

    await handler.clear_session("conv-1")

    assert engine.cleared == ["conv-1"]


async def test_missing_context_engine_is_not_an_error():
    """智能体没有上下文引擎时静默跳过——**不是每种智能体都配引擎**。"""
    handler = _handler(_AsyncResourceMgr(_Agent(None)))

    await handler.clear_session("conv-1")  # 不得抛出


async def test_resolver_failure_does_not_fail_the_reset():
    """解析失败不让整个重置失败——清理是尽力而为的收尾动作。"""

    class _Boom:
        @staticmethod
        async def get_agent(agent_id: str):
            raise RuntimeError("资源管理器内部错误")

    handler = _handler(_Boom())

    await handler.clear_session("conv-1")  # 不得抛出


async def test_the_resolver_is_awaited_exactly_once_per_reset():
    """一次重置只解析一次实例——**不留未等待的协程**。

    未等待的协程在解释器层面会告警、在生产日志里成噪音，且说明有一条
    路径拿到的是协程而不是它以为的对象。
    """
    mgr = _AsyncResourceMgr(_Agent(_ContextEngine()))
    handler = _handler(mgr)

    await handler.clear_session("conv-1")

    assert mgr.calls == 1
