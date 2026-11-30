---
title: 配置 Java Agent 的会话状态与长期记忆
description: 区分 Session、Checkpointer 和长期 Memory，并为中断恢复与跨会话记忆选择正确的存储边界
audience: both
status: verified
---

# 配置 Java Agent 的会话状态与长期记忆

`AgentSessionApi` 描述 Agent 会话接口，`AgentSession` 是具体实现，`Checkpointer` 保存可恢复的会话状态，长期 `Memory` 保存跨会话可检索的信息；三者不是同一个存储接口。

## 适用场景 / 不适用场景

| 需求 | 使用 | 不要使用 |
| --- | --- | --- |
| 当前会话的消息、标识和执行上下文 | `AgentSessionApi` | 长期 Memory 保存完整 checkpoint |
| 中断后恢复、跨请求继续执行 | `Checkpointer` | 只依赖 JVM 内存运行多副本生产服务 |
| 用户偏好、事实和跨 session 信息 | `LongTermMemory` / `MemoryProvider` | 在 Rail 中绕过 Memory SPI 直接调用向量库 |

## 最小装配契约

中间件配置和 runtime 适配见 [中间件配置](middleware.md)。core 侧公开类型包括：

```java
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;

AgentSessionApi session = SessionContextHolder.getCurrentSession(AgentSessionApi.class);
if (session != null) {
    Object requestContext = session.getEnvs().get("requestContext");
}
```

具体构造方式必须与所选发布件和 runtime adapter 匹配，不要根据 `Object` 或 `Map` 字段臆造一个固定持久化结构。

## 能力点逐个展开

### Session 与 Checkpointer

`com.openjiuwen.core.session.AgentSessionApi` 是会话接口。
手动创建单 Agent 会话使用 `new AgentSession(sessionId, envs, card)`；
`AgentSession.createAgentSession(sessionId, envs, card)` 也可使用。自定义流时，构造器还接收
`StreamWriterManager`、`closeStreamOnPostRun` 和来源元数据。通常由 Runner/runtime 管理会话生命周期。

回调已有 `context.getSession()` 时直接使用它。在线程上下文读取时，带类型的
`getCurrentSession(AgentSessionApi.class)` 在未绑定时返回 `null`，类型不匹配时抛出
`ClassCastException`；无参重载返回 `Object`。DeepAgent 回调可能收到
`com.openjiuwen.harness.deep_agent.DeepAgentSession`，不能统一强转成 `AgentSession`。

接口读取环境使用 `session.getEnvs().get(key)`。内建会话的 `getEnvs()` 返回顶层浅拷贝，
顶层 `put/remove` 不回写真实环境，嵌套对象仍可能共享。初始化环境优先经构造参数传入；
确需修改时由掌握具体会话实现的宿主使用其配置入口，例如 `DeepAgentSession.setEnvs(...)`。
根据对象的共享和修改需求决定是否复制嵌套数据。`AgentSession` 的 `getAgentId/getAgentName/getAgentDescription`
返回 `Object`，使用字符串前处理空值和类型。

使用 `com.openjiuwen.core.session.checkpointer.Checkpointer` 及其 `InMemoryCheckpointer`、`PersistenceCheckpointer` 实现保存恢复状态。开发测试可用内存后端；跨重启或多实例部署使用 runtime 已配置的持久化/Redis 适配。挂起状态的持久化与恢复见 [中间件配置](middleware.md)。

### Memory

`com.openjiuwen.memory.LongTermMemory` 是长期记忆能力入口，来自独立构件
`com.openjiuwen:agent-core-memory-java`；与 Core 使用同一次 solution 发布指定的配套版本。
需要接入外部记忆服务时实现或装配 `com.openjiuwen.core.memory.external.MemoryProvider`。
Provider 的工具 schema、工具调用和生命周期由框架协调，不要把某个后端的返回 JSON 当作 OpenJiuwen 公共契约。

### 模型上下文与压缩

长对话需要控制发送给模型的窗口时使用 `com.openjiuwen.core.context.ContextEngine`。
`createContext(contextId, session, processors, historyMessages, tokenCounter)` 创建或复用会话上下文；
处理器由 `ContextEngine.ProcessorSpec` 声明。`saveContexts(session)` 保存可恢复状态，
`compressContext` 是显式压缩入口，`clearContext` 用于清理对应上下文。

先按需求选择内置的 `ToolResultBudgetProcessor`、`DialogueCompressor`、`FullCompactProcessor`
或 `MessageOffloader`，分别处理工具结果预算、摘要压缩或消息卸载；更换策略时按
[基础设施 SPI](../spi/infrastructure.md) 注册自定义处理器。
验证压缩前后的工具调用与结果仍配对，当前请求保留，卸载消息可取回，checkpoint 恢复后处理器状态一致。
上下文压缩只改变模型输入组织方式，不等同于删除长期记忆或协议任务。

### 生命周期和租户边界

会话清理与长期记忆清理是两个动作。多租户场景要把 tenant/user/space 范围作为明确的请求或配置边界，不能仅用一个 conversation ID 推断隔离。

## 配置项参考

- **`openjiuwen.service.middleware.checkpointer`**：runtime 的会话 checkpoint 适配配置；开发期可使用内存，生产按部署方式选择持久化后端。
- **`openjiuwen.service.middleware.redis`**：命名 Redis 端点和连接配置；凭据通过环境变量或 secret provider 注入。
- **长期记忆配置**：使用 runtime 文档声明的 MemoryStore/Provider 配置；业务自有记忆属性使用独立前缀。
- **TTL**：只对明确支持 TTL 的 checkpoint 或存储项设置，不能把 checkpoint TTL 当作长期 Memory 保留策略。

## 坑位与排错

> ⚠️ `InMemoryCheckpointer` 进程重启即丢失，且不提供跨副本共享；它适合开发和单元测试，不是生产恢复方案。

正确：Checkpointer 管当前会话恢复，Memory 管跨会话信息。

错误：把所有对话历史写入 Memory，或在业务 Rail 中直接操作 Redis/向量库并绕过公开 SPI。

## 端到端校验

1. 第一次请求写入 checkpoint，模拟中断。
2. 使用相同 conversation ID 恢复，确认执行从正确边界继续。
3. 重启服务或切换实例，再验证持久化后端恢复。
4. 写入一条长期记忆，使用另一个 session 验证可检索，同时验证 tenant/user 隔离。
5. 检查失败和过期时的清理日志，确认不会误删其他会话资源。
6. 在普通 Agent 与 DeepAgent 回调中读取接口会话，验证环境和租户传递，以及浅拷贝不会被误当成可回写环境。

## API 锚点

- `com.openjiuwen.core.session.AgentSessionApi`
- `com.openjiuwen.core.session.AgentSession`
- `com.openjiuwen.core.session.SessionContextHolder`
- `com.openjiuwen.harness.deep_agent.DeepAgentSession`
- `com.openjiuwen.core.session.checkpointer.Checkpointer`
- `com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer`
- `com.openjiuwen.core.session.checkpointer.PersistenceCheckpointer`
- `com.openjiuwen.memory.LongTermMemory`
- `com.openjiuwen.core.memory.external.MemoryProvider`
- `com.openjiuwen.service.spec.spi.RuntimeRedisClient`

## See also

- [中间件配置](middleware.md)
- [Agent 生命周期](lifecycle.md)
- [基础设施 SPI](../spi/infrastructure.md)
- [agent-core-java API](../api/agent-core-java.md)
