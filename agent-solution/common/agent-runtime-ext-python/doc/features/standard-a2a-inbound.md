# 标准协议入口 特性

## 1. 定位

标准协议入口把 agent-runtime 暴露为一个符合 A2A 协议的服务端。它是**语言中立的对外面**——Java 侧的 runtime 与本 Python 实现在这一层上是同一套 wire 契约，因此跨语言的智能体互相委派时不需要任何适配。

装配入口：

```python
from agent_runtime.bootstrap.a2a_app import create_a2a_app

app = create_a2a_app(handler)
```

Task 的生命周期由 a2a-sdk 的 `DefaultRequestHandler` 与 `TaskStore` 承载，runtime 不另造一套。

## 2. 启用条件

- 宿主提供一个实现 `AgentHandler` 协议的执行件
- 装配时调 `create_a2a_app(handler)`；Agent Card 端点随之注册
- 不装配即不注册，不占用任何路由

## 3. 处理链路

```text
POST /a2a  (JSON-RPC: SendMessage / SendStreamingMessage / GetTask)
  → a2a-sdk DefaultRequestHandler
  → A2AAgentExecutor.execute(context, event_queue)
  → 协议适配：RequestContext → ServeRequest（去协议化）
  → ServeOrchestrator.stream_query
  → 结果块 → A2A 事件 → event_queue
  → JSON-RPC 响应 或 SSE（event: jsonrpc）
```

**A2A 类型不进领域层**：协议对象在执行器这一层就被转换成框架无关的执行上下文。

## 4. 对外端点

| 端点 | 用途 |
|---|---|
| `POST /a2a` | JSON-RPC：发消息、流式发消息、查 Task |
| Agent Card 端点 | 声明本服务的身份与能力 |

## 5. Task 续接

现存 Task 处于「等待输入」态且消息带同一 Task 标识时判为续接，否则常规执行。**判据是 Task 状态本身**——runtime 不持有独立的等待点存储。

「单等待点只推进一次」由状态机的转移守卫保证：第一条续接把 Task 推离等待态，第二条按当时状态处理。

## 6. 流式语义

SSE 事件名 `jsonrpc`。取消由协作式取消报告传播到执行链路，中继循环判到取消即停止转发。

## 7. 错误与安全边界

未处理异常对外返回固定文案，异常原文只进日志。本地框架适配件把框架执行抛出的异常翻译成失败状态时，文案照上游 Java 分流式与非流式：流式（`SendStreamingMessage`）给异常原文，消息为 null 时给类名（内建异常只写类名，其余为 `模块.类名`）；非流式（`SendMessage`）只对 `ValueError`、`RuntimeError`（不含其子类 `NotImplementedError`、`RecursionError`）给原文，消息为 null 时不给原文，其余给 `Agent execution failed`。「消息为 null」照上游 `getMessage()` 判：唯一参数是 `None`，或不带参数且 `str(exc)` 为空串，或取 `str(exc)` 本身出错（带不带参数都算）；消息写在覆写的 `__str__` 里的无参异常，流式给该消息，非流式只在属放行两类时给该消息。两条路上原文为空白（按 Java `isBlank`）时都给 `Agent execution failed`（见 `upgrade/UPGRADE-GUIDE.md`「等待点、失败文案与远端服务代理」一节）。

## 8. 限制

- Task 状态机的七态由 a2a-sdk 管理，runtime 不扩展状态集
- 跨实例的 Task 可见性依赖外置存储与部署实例亲和（宿主义务）

## 9. 相关文档

- 入口与契约总览见 `doc/entrypoints-and-contracts.md`
- 配置项见 `doc/configuration.md`
