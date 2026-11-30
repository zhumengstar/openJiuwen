# coding: utf-8

"""任务级 Agent 对象工厂与任务作用域生命周期的端口（Feat-DFX-002b 任务对象工厂篇）。

## 三个名字，各有各的消费方

- `AgentFactory`：**宿主或业务 Agent 库实现**的创建与销毁 SPI。运行时只经处理器构造形参
  `agent_factory` 收到它，自己从不构造它。两个方法都可以是普通函数或协程函数，管理器对
  返回的可等待对象等待之（沿本仓对框架资源查询入口的既有容纳法）。
- `TaskScopedHandler`：处理器的**可选能力协议**，声明「我能按任务取一个对象、结束时还它」。
  它**不并入** `AgentHandler` 端口：`runtime_checkable` 协议的成员即使写了缺省实现，仍是
  结构符合性的必要成员，并进去会让不显式继承端口的既有实现与替身不再符合（先例见
  `SkillTargetResolver`）——端口是稳态面，为多数实现用不上的能力扩张它，等于让全部实现
  为一个特性买单。
- `TaskAgentRejected`：取不到任务对象时的结构化描述，由处理器抛出、编排器据它产出一个
  错误帧。它承载的是「这一帧该怎么上线」的信息（码、数字码、可重试位），不是内部异常。

## 零框架依赖

本模块不得导入 `application/`、`adapters/` 或任何框架类型。任务对象在端口面是一个不透明的
`object`——框架的 `BaseAgent`／`DeepAgent` 只出现在适配层与工厂实现里。这一条由
`test_agent_instances_import_boundary.py` 的两道判据钉住（模块级导入与函数体内延迟导入）。
"""
from __future__ import annotations

from typing import Awaitable, Optional, Protocol, Union, runtime_checkable

from agent_runtime.domain.context import ServeRequest


class AgentFactory(Protocol):
    """任务对象工厂（对齐上游 `AgentFactory`：只有 `create` 与 `destroy` 两个方法，`create` 无参）。

    **不加 `@runtime_checkable`**（详设 §2.3.1）：处理器构造期用
    `callable(getattr(…))` 判两个方法是否可调用，而不是 `isinstance`——工厂既可以是实现了
    这两个方法的对象，也可以是宿主传进来的普通函数容器；`isinstance` 对协议的判定只查成员
    存在、不查签名，在这里给不出额外保证。
    """

    def create(self) -> Union[object, Awaitable[object]]:
        """创建一个**全新的**任务对象。

        - 每次返回新对象，不复用、不返回 `None`；返回时对象已配置完毕。
        - 对象须有可读的 `card.id`，且等于所配处理器的 `agent_id`（否则同会话换对象后
          读不到上一轮对话——框架检查点以智能体标识为状态库第二级键）。
        - 若在创建中注册 MCP 服务器或 agent_team，**须自行串行化那一步**：运行时不对创建
          加锁，框架的 MCP 服务器写入口在函数体内有 `await`，并发创建时协程可在其内部交错。
        """
        ...

    def destroy(self, agent: object) -> Union[None, Awaitable[None]]:
        """释放该工厂先前经 `create` 返回的对象。

        - **不得**清除会话检查点（销毁不清持久化 checkpoint）；跨对象续接依赖它保留。
        - 使用各异所有者标识的有状态工具时，**必须**调
          `对象.ability_manager.teardown_tools()` 回收工具登记。
        - 回调登记不由工厂清除——处理器在 `destroy` 之后统一清；工厂自己清也无害。
        """
        ...


class TaskAgentRejected(Exception):
    """取不到任务对象的结构化描述，由处理器抛出、编排器据它产出错误帧。

    字段面照上游 `A2AAgentExecutor` 的失败帧：忙冲突带专属码 `CONVERSATION_BUSY` 与
    `retryable=True`；创建失败一律空码（线上落兜底码 `AGENT_EXECUTION_FAILED`）、
    无数字码、不可重试（FEAT-056 §5.1.4：不新增专属错误码）。
    """

    def __init__(
        self,
        message: str,
        *,
        code: str = "",
        numeric_code: Optional[int] = None,
        retryable: bool = False,
    ) -> None:
        super().__init__(message)
        self.message = message
        self.code = code
        self.numeric_code = numeric_code
        self.retryable = retryable


@runtime_checkable
class TaskScopedHandler(Protocol):
    """可选能力协议：处理器声明自己能按任务取一个对象、请求结束时还它。

    编排器**只探测本协议**、不导入处理器的具体类（依赖只由外向内）。不实现它的处理器
    （各类替身、被技能中心代理包装的处理器）不会被调用任何任务钩子。
    """

    async def prepare_task(self, request: ServeRequest) -> Optional[object]:
        """为一个即将处理的请求取任务对象；返回不透明令牌，取不到时抛 `TaskAgentRejected`。"""
        ...

    async def complete_task(self, token: Optional[object]) -> None:
        """还给令牌对应的任务对象；`None`、外来令牌、已释放的令牌都是空操作。"""
        ...


__all__ = ["AgentFactory", "TaskAgentRejected", "TaskScopedHandler"]
