---
title: JVM Agent Client SPI：扩展工具、治理、状态与传输
description: 实现 JVM Agent Client 的 LocalTool、治理、状态存储、凭据、Transport 和原始响应观测扩展点
audience: ai-coding
status: experimental
---

# JVM Agent Client SPI：扩展工具、治理、状态与传输

JVM Client 的 SPI 分为本地工具、治理、状态和传输四组。优先使用内置 A2A transport；只有接入新协议或
测试替身时才实现 `TransportProvider`。

依赖版本和模块关系以 `agent-solution` 发布时的根 POM 为准。只有需要替换本地工具、治理、状态、凭据或传输行为时，才实现这里的 SPI；普通调用不需要实现它们。

## 本地工具 SPI

`LocalTool.execute(invocation, context)` 异步返回单一 `ToolExecutionRecord`。实现应返回 `ok`、`error`、
`rejected` 或 `timeout` 记录，不把业务异常直接泄露到 SDK 线程。`LocalToolRegistry` 以 toolId 唯一注册，
注册句柄关闭时反注册。

工具描述符中的 `OBSERVATION` 默认无需审批，`ACTION` 默认需要审批；应用仍应显式配置企业策略。
注册只表示可用，不表示向服务端暴露。

## 治理 SPI

`Governance.PolicyGuard.check(...)` 是同步硬门禁，返回 allow/deny；需要审批时再调用
`Governance.ApprovalProvider.requestApproval(...)`。两者都在工具执行之前。策略实现不得仅依据远端传入的
展示文字，应按 tenant、toolId、sideEffect、参数和本地身份重新判定。

## 状态存储 SPI

`ClientStateStore` 保存 toolCallId 对应的执行记录与提交 ACK：

- `saveRecordIfAbsent` 必须是原子的，并返回新记录或既有记录；
- `markSubmitted` / `isSubmitted` 区分“已经执行”与“结果已经续传”；
- 实现必须线程安全；生产持久化应保证崩溃后仍可重投结果而不重跑 Action。

这只提供客户端侧最多执行一次编排，不能替代目标业务系统按 idempotencyKey 实现的效果幂等。

## 凭据与 Transport SPI

`CredentialProvider.tokenFor(conversationId)` 为每次 Gateway 请求提供 token，返回值可带或不带 `Bearer `；
请求级 `credentialToken` 优先。Runtime 直连不发送该凭据。

`TransportProvider` 负责 create/stream、GetTask、resume、重试和本地观察资源关闭。实现不得拥有服务端 Task
状态，也不得把 `closeObservation` 映射成 CancelTask。`ResumeCommand.mode` 必须继承首轮调用模式。
当前 Client 关闭时会关闭外部注入的 Transport 和工具 executor；共享实现必须由应用统一生命周期，
或避免跨不同生命周期的 Client 复用同一实例。

`RawResponseObserver` 是异步、按队列顺序的 best-effort 观测；队列满时允许丢记录。观测回调不得阻塞
HTTP/SSE 主链路，敏感 header/body 的脱敏与落盘合规由实现负责。

## 调用树与最终输出

自定义 `TransportProvider` 可同时实现以下可选接口，仍通过同一个 Transport 注册入口传入：

| 接口 | 方法与契约 |
| --- | --- |
| `CallTreeTransportProvider` | `callTree(invocationRef)` 返回 `Flow.Publisher<CallTreeSnapshot>`；`currentCallTree(invocationRef)` 返回当前快照的 `Optional` |
| `InvocationOutputTransportProvider` | `currentOutputText(invocationRef)` 返回权威文本；`Optional.empty()` 表示没有输出 Artifact，`Optional.of("")` 表示存在但文本为空 |

接口均位于 `com.openjiuwen.client.transport.spi`。Client 按实现的接口识别能力，不需要第二套发现或注册。
实现应隔离不同 invocation 的快照，并在关闭观察时释放本地订阅；不支持调用树时不要伪造执行节点。

## API 锚点

- `com.openjiuwen.client.tool.spi.LocalTool`
- `com.openjiuwen.client.tool.spi.LocalToolDescriptor`
- `com.openjiuwen.client.tool.spi.LocalToolRegistry`
- `com.openjiuwen.client.tool.spi.ToolExposurePolicy`
- `com.openjiuwen.client.tool.spi.ToolExecutionContext`
- `com.openjiuwen.client.tool.spi.ToolExecutionRecord`
- `com.openjiuwen.client.tool.spi.ToolInvocation`
- `com.openjiuwen.client.spi.Governance`
- `com.openjiuwen.client.state.spi.ClientStateStore`
- `com.openjiuwen.client.transport.spi.CredentialProvider`
- `com.openjiuwen.client.transport.spi.TransportProvider`
- `com.openjiuwen.client.transport.spi.RawResponseObserver`
- `com.openjiuwen.client.transport.spi.RawResponseEvent`

## See also

- [JVM Agent Client API](../api/agent-client.md)
- [使用 JVM Agent Client](../how-to/agent-client.md)
- [安全 SPI](security.md)
