---
title: Studio DSL SPI
description: 为 Studio DSL 替换知识库、执行器、工作流解析、工具、状态和多 Agent 宿主能力
audience: both
---

# Studio DSL SPI

Studio DSL 的扩展点用于把导出的 DSL/IR 接到宿主已有的知识库、执行沙箱、工具目录、状态后端和 Agent 工厂。它们主要采用构造器、Builder、显式注册表或进程级设置入口注入，不使用 `ServiceLoader`；在 Spring 应用中可以由 `@Bean` 创建实现，但仍需通过对应装配入口交给 Studio DSL。

## 扩展点分类

| 能力域 | 接口 | 实现义务 |
| --- | --- | --- |
| 知识库配置 | `KnowledgeBaseConfigProvider` | 从节点配置解析连接、知识库和检索参数，不泄漏密钥 |
| 知识库存储 | `KnowledgeStorageProvider` | 按受控 object key 读取 UTF-8 配置内容，限制路径和大小 |
| 知识库检索 | `KBServiceAdapter` | 根据连接与检索参数返回 `KBSearchResult`，设置超时和结果上限 |
| Python 执行 | `PythonCodeExecutor` | 执行 `PythonExecRequest` 并返回 `PythonExecResult`，隔离进程、资源和文件访问 |
| 密钥 | `SecretDecryptor` | 把密文转换为只供连接使用的明文，不记录或缓存到业务状态 |
| 工作流 | `SubWorkflowResolver`、`ControllerWorkflowExecutor` | 解析受信任子图，创建或恢复与会话匹配的运行实例 |
| 工具 | `ToolRegistry` | 按 `apiId` 返回符合 core Tool 契约的实现 |
| 状态 | `ConversationValsStore`、`GroupStateStore` | 保持会话隔离、TTL、恢复消费和并发更新语义 |
| 多 Agent | `MemberFactory`、`InterventionHandler` | 创建声明对应的成员，并在派发前安全检查或改写消息 |

## 注册与生命周期

使用接口前先确认消费方的装配方式：Builder/构造器参数应直接传入；`KnowledgeBaseConfigProviders`、`ConversationValsStores` 等进程级入口只在启动装配阶段设置；`KBServiceAdapter` 通过 `KBAdapterFactory.register(...)` 注册 supplier；成员工厂和消息干预器通过对应运行对象注册。把实现声明为 Spring Bean 本身不会触发上述注册。

状态和客户端实现需要线程安全。由实现创建的连接池、进程或线程必须跟随宿主生命周期关闭；进程级静态注册在同 JVM 多应用或测试并行时尤其需要隔离。

## 沙箱执行器与连接器

需要替换 Python 代码的整个执行过程时实现 `PythonCodeExecutor`，在启动阶段通过
`PythonCodeRunners.setSandboxExecutor(...)` 注册。仅需接入不同沙箱服务时，优先实现
`agent-core-ext-sandbox` 的 `SandboxConnectorFactory` / `SandboxConnector`，
并沿用 `SandboxPythonCodeExecutors` 的执行、超时与结果映射。连接器的注册和资源所有权见
[沙箱扩展契约](infrastructure.md#外部沙箱连接器-spi)。

## 安全与失败语义

- 对象 key、子工作流引用、工具 `apiId` 和成员类型都要做允许列表校验，不能把 DSL 字段直接当类名或本地路径加载。
- Python 执行必须限制超时、CPU、内存、工作目录、网络和输出大小；普通子进程不等于安全沙箱。
- `SecretDecryptor` 的异常应说明解密失败但不得包含密文或明文。
- `InterventionHandler` 失败会被记录并跳过，不应把它作为唯一的强制授权边界；强制拒绝应由能够阻断执行的安全机制完成。
- `GroupStateStore.take(...)` 要保证一次恢复只消费一次状态，并处理并发恢复竞争。

## 契约测试

按所实现能力覆盖正常输入、缺失配置、未知 ID、超时、超大响应、并发、跨会话隔离、TTL、重启恢复和资源关闭。状态后端还要验证同一会话的竞争更新；执行器要验证取消与越界访问；知识库适配器要验证敏感字段不会进入日志。

## API 锚点

- `com.openjiuwen.studio.dsl.contract.KnowledgeBaseConfigProvider`
- `com.openjiuwen.studio.dsl.contract.KnowledgeStorageProvider`
- `com.openjiuwen.studio.dsl.kb.KBServiceAdapter`
- `com.openjiuwen.studio.dsl.contract.PythonCodeExecutor`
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
- [Studio DSL API](../api/studio-dsl.md)
- [基础设施与状态 SPI](infrastructure.md)
- [安全与外部调用 SPI](security.md)
- [通用契约测试](contract-testing.md)
