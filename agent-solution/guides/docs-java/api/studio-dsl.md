---
title: Studio DSL API
description: 按知识库、代码执行、工作流、工具、状态和多 Agent 能力使用 Studio DSL 公开接口
audience: both
---

# Studio DSL API

`agent-core-ext-studio-dsl` 把 Studio 导出的 DSL/IR 装配成 Java 侧的节点、工作流和多 Agent 运行对象。本页只列宿主会直接使用或实现的公开边界；模块内部的 Controller、Orchestrator、HTTP 客户端和测试桥不是稳定接入点。

## 能力域与公开入口

| 能力域 | 公开类型 | 用途 |
| --- | --- | --- |
| 知识库 | `KnowledgeBaseConfigProvider`、`KnowledgeStorageProvider`、`KBServiceAdapter` | 读取知识库连接配置、对象内容并执行检索 |
| 代码执行与密钥 | `PythonCodeExecutor`、`SecretDecryptor` | 执行 Python 节点，解密连接配置中的敏感参数 |
| 工作流 | `SubWorkflowResolver`、`ControllerWorkflowExecutor` | 解析子工作流引用，创建或恢复 Controller 工作流运行 |
| 工具 | `ToolRegistry` | 按 Studio `apiId` 查找 core `Tool` |
| 会话与组状态 | `ConversationValsStore`、`GroupStateStore` | 保存会话变量和可恢复的多 Agent Group 状态 |
| 多 Agent Group | `MemberFactory`、`InterventionHandler` | 创建成员 Agent，在消息派发前检查或改写消息 |

## 装配方式

这些接口不是一套统一的自动发现协议：

- `PythonCodeExecutor`、`SubWorkflowResolver` 和 `ToolRegistry` 可通过节点构建上下文或 IR 装配 Builder 传入。
- `ConversationValsStore` 可显式传给节点，也可在应用启动时通过 `ConversationValsStores.setDefault(...)` 设置进程级默认实现。
- `KnowledgeBaseConfigProvider`、`KnowledgeStorageProvider` 和 `SecretDecryptor` 通过 `KnowledgeBaseConfigProviders` 的公开设置入口装配。
- `KBServiceAdapter` 以 supplier 形式通过 `KBAdapterFactory.register(connectorType, supplier)` 注册。
- `MemberFactory` 通过成员实例管理器或 `StandaloneRunner.registerMember(...)` 注册；`InterventionHandler` 通过 `StandaloneRunner.addInterventionHandler(...)` 注册。
- `ControllerWorkflowExecutor` 和 `GroupStateStore` 由创建 Controller/恢复适配器的宿主显式传入。

注册默认实现应在处理业务流量前完成。进程级静态设置要由单一装配根负责，测试或停机时恢复，避免多个应用组件相互覆盖。

## Python 沙箱执行

`com.openjiuwen.studio.dsl.python.SandboxSettings` 描述沙箱地址、类型、隔离范围和超时；
`SandboxPythonCodeExecutors.install(settings)` 显式安装内置执行器，
`installFromEnvironment()` 从环境变量或系统属性读取配置。
配置 `SECURITY_SANDBOX_SERVER` 后，首次解析 `exec_env=sandbox` 节点也会自动安装；
`PythonCodeRunners.setSandboxExecutor(executor)` 设置的自定义实现优先于自动安装。
`disableAutoInstall()` 只关闭隐式安装，不阻止显式安装。

`SandboxPythonCodeExecutor(SandboxSettings)` 通过 Core 的 `SysOperation` 执行 Python 代码；
无参构造器不连接沙箱，执行时返回配置错误。环境变量优先于 `studio.dsl.sandbox.*` 系统属性。
默认保持严格模式，沙箱未配置时不回退本地执行。配置步骤见
[Studio DSL 运行指南](../how-to/studio-dsl-low-code-high-code-run.md)。

## 关键语义

- `ToolRegistry.find(apiId)` 返回 `Optional<Tool>`；找不到工具不能用 `null` 冒充成功。
- `ConversationValsStore.setMap(...)` 同时接收 TTL；生产实现应保证会话隔离和过期语义。
- `GroupStateStore.take(...)` 是读取并移除，供一次恢复消费；它不同于只读查询。
- `ControllerWorkflowExecutor` 分开定义新建和从 checkpoint 恢复，宿主应保持两条路径的会话身份一致。
- `InterventionHandler` 按注册顺序运行，返回值会交给下一个处理器；它适合轻量检查或改写，不适合在派发热路径做无界阻塞。

## 不属于公开扩展面的类型

仅因一个类是 `public`，不能推断它可供宿主替换。本指导不把 Controller/Orchestrator 内部协作者、测试 Bridge、仅为单元测试保留的注入 seam，以及没有明确注册入口的 fetch 对象存储实现列为二开契约。

## API 锚点

- `com.openjiuwen.studio.dsl.contract.KnowledgeBaseConfigProvider`
- `com.openjiuwen.studio.dsl.contract.KnowledgeStorageProvider`
- `com.openjiuwen.studio.dsl.kb.KBServiceAdapter`
- `com.openjiuwen.studio.dsl.kb.KBAdapterFactory`
- `com.openjiuwen.studio.dsl.contract.PythonCodeExecutor`
- `com.openjiuwen.studio.dsl.python.SandboxSettings`
- `com.openjiuwen.studio.dsl.python.SandboxPythonCodeExecutors`
- `com.openjiuwen.studio.dsl.python.PythonCodeRunners`
- `com.openjiuwen.studio.dsl.contract.SecretDecryptor`
- `com.openjiuwen.studio.dsl.contract.SubWorkflowResolver`
- `com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor`
- `com.openjiuwen.studio.dsl.contract.ToolRegistry`
- `com.openjiuwen.studio.dsl.store.ConversationValsStore`
- `com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore`
- `com.openjiuwen.studio.dsl.multiagent.instance.MemberFactory`
- `com.openjiuwen.studio.dsl.multiagent.runner.InterventionHandler`

## See also

- [Studio 低码开发、高码运行指南](../how-to/studio-dsl-low-code-high-code-run.md)
- [Studio DSL SPI](../spi/studio-dsl.md)
- [Java API 总览](overview.md)
- [基础设施与状态 SPI](../spi/infrastructure.md)
