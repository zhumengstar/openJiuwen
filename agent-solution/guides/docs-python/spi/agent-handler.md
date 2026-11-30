---
title: AgentHandler SPI 二开指导
description: 接入 AgentScope、自研框架或其他执行引擎时必须实现的统一执行契约。
audience: both
status: verified
snippets: ../snippets/handler_fixture.py、../snippets/framework_adapter_contract.py
---

# AgentHandler SPI 二开指导

`AgentHandler` 是异构 Agent 执行引擎接入 runtime 的统一契约面。每个框架提供一个 adapter，上层编排、A2A 和 REST 不感知框架私有类型。

基于 `openjiuwen` agent-core 的 ReAct Agent、Workflow 和 DeepAgent 不需要实现本 SPI，直接使用 `AgentCoreHandler(agent_id, Runner)`。

先按 [SPI 二次开发](../quick-start/extend-openjiuwen.md)确认确有缺口，再实现本页契约；本页不是独立于通用七步法的第四条路径。

## 当前 Runtime 契约

以下按返回类型简写契约；实际实现通常用带 `yield` 的 `async def stream_query`。

```python
from collections.abc import AsyncIterator
from typing import Protocol
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse

class AgentHandler(Protocol):
    agent_id: str
    priority: int

    def is_healthy(self) -> bool: ...
    async def query(self, request: ServeRequest) -> QueryResponse: ...
    def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]: ...
    async def start(self) -> None: ...
    async def stop(self) -> None: ...
    async def clear_session(self, conversation_id: str) -> None: ...
```

显式继承 Protocol 可以获得静态类型检查。运行时 `isinstance` 只检查成员是否存在，不验证签名；装配时使用 runtime 提供的契约检查器，并保留静态检查。

## 方法义务

| 成员 | 必须保证 |
|---|---|
| `agent_id` | 在宿主内稳定且唯一，可用于运行资源和协议 Card 标识 |
| `priority` | 提供契约要求的优先级成员；具体发现排序以装配入口实现为准 |
| `is_healthy` | 提供契约要求的健康状态成员；具体 readiness 判定以宿主生命周期为准 |
| `stream_query` | 返回可异步迭代的结果流；当前实现采用异步生成器；流正常结束表示成功完成 |
| `query` | 返回聚合结果；编排层的非流式路径会聚合 `stream_query`，不要维护另一套执行语义 |
| `start` | 初始化连接、线程、进程或框架资源，并完成 readiness 所需检查 |
| `stop` | 排水后释放资源；可安全处理部分初始化状态 |
| `clear_session` | 只清理指定会话的框架侧状态，不影响其他会话 |

## 输入、输出与续接

`ServeRequest` 是唯一执行输入。adapter 从中读取消息、会话、metadata 和续接标记，再转换成框架原生输入；不要把整个 request 存进框架 checkpoint 或 TaskStore。

| 原生结果 | runtime 领域结果 |
|---|---|
| 文本、thought、tool start/result、终答内容 | `QueryChunk` 内容或事件块 |
| 需要用户输入 | interrupt 块 |
| 不可恢复失败 | error 块，包含可诊断且已脱敏的 code、kind、message |
| 成功完成 | 流正常结束，不额外制造 completed 块 |

续接不增加新的 SPI 方法。runtime 用 `ServeRequest.for_resume` 构造续接请求，再次进入 `stream_query`；adapter 将 `ResumeInput` 转成框架原生恢复输入。

## 取消与资源清理

取消由消费侧停止迭代表达，SPI 不提供独立 `cancel()`。实现必须在异步生成器的 `finally` 中关闭上游流、HTTP 响应、任务或会话资源。

`stream_query` 的结果必须是可异步迭代对象。Protocol 和内置实现使用异步生成器；如果返回自定义 `AsyncIterator`，应使用不带 `async` 的 `def stream_query(...) -> AsyncIterator[QueryChunk]`。不要写成 `async def` 再 `return` 迭代器，这会返回 coroutine，运行期的 `async for` 会失败。清理不能依赖可选的 `aclose()`；实现方必须自行保证迭代停止时释放资源。

### 可选契约：中断通知

需要尽力通知底层框架或远端调用时，可实现 `agent_runtime.ports.interrupt.InterruptNotifiable` 的 `on_interrupt(conversation_id, reason)`。runtime 通过结构化契约探测，不要求继承 `AgentHandler` 之外的基类；未实现时仍会停止 runtime 对结果流的继续消费，但不会收到通知。实现必须快速返回且不抛异常，原因由 `InterruptReason` 区分用户主动取消、生命周期关停、生命周期中断和其他原因。

## 可选能力：每个任务使用独立 Agent

使用 Core 时，宿主可实现 `agent_runtime.ports.task_agent.AgentFactory`，通过
`AgentCoreHandler(agent_id, Runner, agent_factory=factory)` 注入：

| 方法 | 实现义务 |
| --- | --- |
| `create()` | 同步或异步返回配置完整的新 Agent；不能返回 `None` 或复用旧对象；`agent.card.id` 与 Handler 的 `agent_id` 相同 |
| `destroy(agent)` | 同步或异步释放本工厂创建的对象；保留会话 checkpoint；使用独立所有者的有状态工具时调用 `ability_manager.teardown_tools()` 回收登记 |

工厂模式只承载 Agent，不承载 Workflow 资源。创建过程若修改共享 MCP/团队注册表，工厂应自行串行化该步骤。
同一会话并发申请任务对象会被拒绝，不能以复用正在执行的实例来绕过冲突。

自定义 Handler 如需参与任务资源管理，可另实现 `TaskScopedHandler`：
`prepare_task(request)` 返回不透明令牌，`complete_task(token)` 只释放该令牌对应的资源。
`None`、外来或已经释放的令牌应为空操作。不要把这两个方法强加给所有 `AgentHandler` 实现。

验收时覆盖：不同任务对象互异、相同会话冲突、创建失败、取消/中断/异常后的销毁、重复释放，
以及销毁后换一个 Agent 对象仍能通过 checkpoint 继续原会话。

## 装配方式

adapter 完成后作为 Handler 注入公开组合根：

```python
from agent_runtime.bootstrap.a2a_app import create_a2a_app

# FrameworkHandler 是应用按本页契约实现的适配器；engine 与 translator 由应用提供。

handler = FrameworkHandler(engine=engine, translator=translator)
app = create_a2a_app(handler, name=handler.agent_id, config=runtime_config)
```

需要业务 REST 时，同一个实例注入 `create_rest_app`。两个入口共存要共享 orchestrator、TaskStore 与生命周期对象。

[`handler_fixture.py`](../snippets/handler_fixture.py) **仅用于契约测试，不进入生产代码**；[`framework_adapter_contract.py`](../snippets/framework_adapter_contract.py) **新增为 translator 起点并按目标框架补全**。AgentScope 等框架的事件 API 可能随版本变化，版本特定逻辑必须封装在 adapter 和 translator 内。

## 契约测试

至少覆盖：

1. `query` 与 `stream_query` 对同一输入给出一致终答。
2. 终答块先出现，随后流正常结束。
3. 中断、错误与未知原生事件有确定映射。
4. 多轮会话隔离、续接和 `clear_session`。
5. 消费停止后上游执行与连接被释放。
6. `start`、健康检查、部分初始化失败和 `stop`。
7. A2A/REST 下的真实事件顺序、状态和错误信封。

确定性替身只用于验证 runtime 接线。声明 AgentScope 或目标框架已支持时，必须执行该框架真实 adapter 的契约测试。

## API 锚点

- `agent_runtime.ports.handler.AgentHandler`
- `agent_runtime.domain.context.ServeRequest`
- `agent_runtime.domain.result.QueryChunk` / `QueryResponse`
- `agent_runtime.ports.contract.satisfies`
- `agent_runtime.bootstrap.contract_check.require`
- `agent_runtime.adapters.outbound.agentcore.handler.AgentCoreHandler`

## See also

- [接入异构 Agent 框架 Quick Start](../quick-start/integrate-framework.md)
- [SPI 二次开发七步法](../quick-start/extend-openjiuwen.md)
- [通用契约测试矩阵](contract-testing.md)
- [异构框架接入指南](../how-to/framework-adapter.md)
- [agent-runtime API](../api/agent-runtime-python.md)
- [取消、中断与续接](../how-to/interrupt-and-resume.md)
