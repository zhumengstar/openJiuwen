---
title: agent-runtime-java 接口文档
description: AgentHandler SPI、DTO 契约、agent 托管与 A2A 配置的自包含参考
audience: ai-coding
---

# agent-runtime-java 接口文档

agent-runtime-java 是 OpenJiuwen 的 **agent 托管层**：一个 Spring Boot 服务骨架，
把任意 agent（本地 core agent 或外部协议 agent）统一暴露为 REST `/v1/query` 与 A2A 端点。
应用接入执行引擎的稳定边界是 `AgentHandler` Bean；`ServeOrchestrator` 是 runtime 对 Controller
提供的服务编排接口，由框架自动配置拥有，业务通常不替换。

## 模块划分

| 模块 | 职责 |
| --- | --- |
| `agent-service-spec` | SPI 与 DTO 契约（不含实现，可单独依赖） |
| `agent-service-app` | Spring Boot 托管：controller（query / reset / probe / a2a）、orchestrator、自动配置 |
| `agent-service-adapters-agentcore` | core agent 的托管 handler（`JiuwenCoreAgentHandler`） |
| `agent-service-adapters-common` | 外部服务调用、中间件（redis 会话等）适配 |

## AgentHandler SPI（执行引擎接入点）

```java
package com.openjiuwen.service.spec.spi;

import java.util.Optional;

public interface AgentHandler {
    /** 非流式查询：返回聚合后的完整响应。 */
    QueryResponse query(ServeRequest request);

    /** 流式查询：通过 observer 逐帧回吐 QueryChunk。 */
    void streamQuery(ServeRequest request, QueryStreamObserver observer);

    /** 服务启动后回调一次（如启动 core Runner）。默认空实现。 */
    default void start() {}

    /** 服务关闭时回调。默认空实现。 */
    default void stop() {}

    /** 清除某会话的持久化状态（对应 /v1/reset_conversation）。默认空实现。 */
    default void clearSession(String conversationId) {}

    /** 请求开始前获取本次请求专属资源；返回 opaque token。 */
    default Optional<Object> prepareTask(ServeRequest request) {
        return Optional.empty();
    }

    /** 请求结束后只释放 prepareTask 返回 token 对应的资源。 */
    default void completeTask(Optional<Object> taskToken) {}
}
```

绝大多数场景**不需要自己实现这个接口**：本地 core agent 用库存 handler 包装即可（见下）。

## 关键 DTO 与错误契约

- **QueryRequest**：`/v1/query` 的外部请求 DTO，支持 `messages`，并保留兼容字段 `message`；
  `normalizeMessages()` 会把兼容字段归一到消息列表。它不包含用于多 Agent 托管选路的 `agentId`。
- **ServeRequest**：Handler 接收的内部服务请求，通过 `fromQueryRequest(...)` 转换；字段包括
  `messages`、`conversationId`、`userId`、`spaceId`、`tenantId`、`stream` 和 `metadata`。
- **QueryResponse**：非流式聚合响应，`Object result` + `conversationId`。
  DTO 声明类型是 `Object`（库存 core handler 的典型结果是 Map 结构），自定义
  handler 或客户端不要把它当作固定 `Map<String, Object>` 契约。
- **QueryChunk**：流式帧，`type` + `data`。type 取值：

| type | 含义 | 典型场景 |
| --- | --- | --- |
| `chunk` | 中间流式帧 | LLM token 增量、过程输出 |
| `interrupt` | 中断帧（需要人工输入） | HITL 审批、远端 INPUT_REQUIRED 透传 |
| `remote_agent_output` | 远端 agent 业务输出（带来源） | A2A 委派结果回传 |
| `error` | 错误帧 | 远端/本地执行失败 |

- **ResetConversationRequest / ResetConversationResponse**：reset 端点的公开 DTO；请求只携带
  `conversationId` 和 `userId`，成功结果可由 `ResetConversationResponse.ok(...)` 创建。
- **AgentFailureDescriptor / AgentExecutionException**：自定义 Handler 报告结构化执行失败时使用。
  descriptor 由字符串错误码、可选数值码和 `retryable` 组成；不要把内部异常堆栈直接放进公开消息。

### 中断对象与对外响应的映射

直接序列化 Core `InterruptRequest` 时，扩展字段展开在顶层，基础字段包含
`payload_schema`、`auto_confirm_key` 等下划线名称。库存 `JiuwenCoreAgentHandler` 会将它投影成
`QueryChunk(type="interrupt", data=...)`：提示写入 `data.message`，非空 `extraFields`
仍写入 `data.context`，工具调用中断还可带 `toolCallId`、`toolName`。
因此 Core 的 `context` 访问器变化不等于 REST/A2A 外层字段同时取消。

消费者按实际入口的 DTO/帧契约解码，并保留对应任务和中断定位信息；原始 Core JSON 不应直接当成
Runtime 帧格式。A2A 的 `contextId/taskId` 与 Core 两层中断 ID 的关系见 [A2A 指南](../how-to/a2a.md)。

## ServeOrchestrator 边界

`com.openjiuwen.service.spec.spi.ServeOrchestrator` 在当前发布构件中是公开接口，方法为
`query(...)`、`streamQuery(...)`、`cancelActive(conversationId)` 和
`resetConversation(conversationId)`。它承接 Controller 到 Handler 之间的请求编排、活动流取消与会话重置，
不是新的业务执行引擎 SPI。正常应用只提供 `AgentHandler`；只有构建 runtime 宿主本身并能完整保持授权、
就绪、资源释放、取消和协议错误语义时，才考虑替换 orchestrator。

## 托管本地 core agent：JiuwenCoreAgentHandler

`JiuwenCoreAgentHandler`（`com.openjiuwen.service.adapters.agentcore.agentfw`）是
agent-core-java 的默认 handler，内部委托 core 的 `Runner` 执行，负责把 core 侧的
交互输出（含工具调用中断）翻译为 `QueryChunk` 帧：

```java
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class MyAgentConfiguration {

    @Bean
    AgentHandler myAgentHandler() {
        // agent 为 core 层的 ReActAgent / WorkflowAgent / DeepAgent 实例
        return new JiuwenCoreAgentHandler(agent);
    }
}
```

> 规则：**直接包装，不子类化**。需要远端 A2A 工具注入时改用 ext 版
> `JiuwenCoreAgentExtHandler`（见 [runtime-ext 文档](runtime-ext.md)）。

## 服务配置速查

| 配置 key | 作用 |
| --- | --- |
| `spring.application.name` | 本服务 A2A 卡片的 `name` 来源；调用方若通过 `remote-agents` 自动注入本 Agent，其 `name` 必须与该值相等 |
| `openjiuwen.service.agent-id` | agent 路由标识，与代码中的 AGENT_ID 常量保持一致 |
| `openjiuwen.service.handler` | handler 类型，默认 `agentcore`；仅该值触发基础 handler 自动装配，其他值不产生 handler |
| `openjiuwen.service.query.webflux.enabled` | 启用 WebFlux 流式应答 |
| `openjiuwen.service.llm.timeout` | LLM 调用超时（秒） |
| `openjiuwen.service.middleware.*` | 中间件家族：checkpointer / redis 端点 / 长期记忆，详见 [中间件配置](../how-to/middleware.md) |
| `openjiuwen.service.a2a.streaming` | 被调方卡片能力声明「支持流式」，默认 true，通常保持开启 |
| `openjiuwen.service.a2a.remote-agents[].streaming` | 主控方调用该远端 agent 时是否消费中间流式输出，默认 false（同步）；需透传过程输出给客户端时设 true |
| `openjiuwen.service.a2a.skills[]` | 暴露给远端的 skill（`id` / `name` / `description` / `tags`） |
| `openjiuwen.service.a2a.remote-agents[]` | 声明消费的远端 agent（`name` / `url`）；自动工具注入需 ext handler |
| `openjiuwen.service.a2a.remote-agents[].url` | Card 基础地址，框架追加 `/.well-known/agent-card.json` 获取 Card；静态调用保留配置的协议、主机和端口，并按同源 Card 补全路径，见[地址规则](../how-to/a2a.md#静态发现的-card-基础地址与调用地址) |
| `openjiuwen.service.a2a.remote-agents[].timeout-seconds` | Runtime 远端客户端单次传输尝试与首事件等待超时，默认 300 秒；整体预算与切换边界见[超时与候选切换](../how-to/a2a.md#runtime-远端调用的超时与候选切换) |

> ⚠️ **远端工具注入边界**：配置项存在不代表所有 Agent 类型都能自动获得远端工具。
> 当前安装器只覆盖 BaseAgent/ReActAgent 与 DeepAgent 内部 BaseAgent；WorkflowAgent 主控需在 DAG 中显式建模 Tool/组件。详见 [A2A 指南](../how-to/a2a.md)。

> ⚠️ **配置驱动边界**：上述配置只完成 Service/Handler 装配、已注册 agent 的选择
> （`agent-id`）与运行时资源/远端工具注入——**不会仅凭 YAML 构造 Agent 实例**。
> Agent 必须先由 Java Builder / Spring Bean 等程序化入口构造注册；
> `JiuwenCoreAgentExtHandler` 同样要求传入实例，不支持只传 ID 字符串。

## 请求、路径与协议边界

`ServeRequest` 的公开字段包括 `conversationId`、`messages`、`userId`、`spaceId`、`tenantId`、`stream` 和 `metadata`；`QueryResponse.result`、`QueryChunk.data` 保持 `Object` 是协议 payload 的开放边界，客户端应按实际 handler/协议解码，不要擅自固定成一个 Map schema。

路径常量由 `AgentServicePaths` 和 `A2AServicePaths` 提供。当前服务面包括 `/health`、`/v1/query`、兼容的 `/query`、`/v1/query/reactive`、`/v1/reset_conversation`、`/v1/current_active_tasks`、A2A Card well-known 路径和 `/a2a/`。业务代码应使用公开常量或配置，不要复制服务实现的路由。

当前发布构件没有公开 `A2aPartLimits` / `A2aPartRules`；因此应用不能 import 这两个类型。应用仍需在网关、Web 容器和业务文件处理层明确请求体、part 数量、文本/数据大小、base64 和 URL scheme 限制。

## 生命周期、安全与基础设施 SPI

runtime spec 还公开以下可实现契约：

- 生命周期：`AgentInitHook`、`AgentShutdownHook`、`AgentInterruptHandler`、`AgentReadiness`、`AgentServiceIdentity`。
- 托管共享资源：`HostedSharedLifecycle`，由 runtime 在多 hosted handler 装配前 prepare、启动前 start、统一停止后 stop。
- 出站/入站安全：`ExternalAuthenticator`、`FineGrainedAuthorizer` 及其请求、结果和认证材料类型；TLS 使用 `TlsMaterial`。
- 基础设施：`RuntimeRedisClient`、`MiddlewareAdapterRegistrar`、`MemoryStoreProvider` 和外部 client decorator/registrar。实现时必须保持线程安全、TTL、关闭和错误语义，不在 Handler 里直接依赖某个 Redis client。
- 并发：`TaskAdmissionGate`、`TaskAdmissionListener`、`ActiveTaskQuery`、`ActiveTaskInfo` 和 `ConcurrencyLoadSnapshot`。这些类型描述准入、占用释放和活动任务快照；默认实现位于扩展 artifact，应用应优先配置现成实现，而不是自行复制计数器。

上述 runtime 扩展通常由 Spring `ObjectProvider` 或自动配置收集应用 Bean。`ActiveTaskInfo` 和 `ConcurrencyLoadSnapshot` 只是数据契约；`TaskAdmissionGate.shutdown()` / `reset()` 当前为 drain 集成预留方法，不能当作已接线的优雅下线开关。完整实现义务见[生命周期 SPI](../spi/lifecycle.md)、[基础设施 SPI](../spi/infrastructure.md)和[安全 SPI](../spi/security.md)。

详细方法和边界见 [SPI 总览](../spi/overview.md)。

## 远端目录与入口准入

`com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource.load()` 提供远端目录快照；
Spring 替换契约见[基础设施 SPI](../spi/infrastructure.md#远端-agent-目录)。

自定义协议桥接可调用 `com.openjiuwen.service.spec.concurrency.TaskAdmissionService`，在创建任务前执行
`checkEventSafety()`、`tryAcquire()`，失败时通过 `classifyPoolExhaustion()` 区分并发耗尽与事件队列压力。
成功获取许可后，通过 `HANDOVER_MARKER_KEY` 在 `ServerCallContext` 状态中移交给执行器，不能再次申请。
若移交前同步失败，入口必须原子移除标记并调用 `release()` 补偿；正常释放由 Runtime 管理，两方只能释放一次。
这是协议入口调用的扩展 API，不是只声明同名 Bean 就能替换并发治理的 SPI；普通 AgentHandler 不需要调用。

## LLM 配置的两种接线方式

模型接入的**最终生效点只有一个**：core 侧的
`ReActAgentConfig...configureModelClient(provider, apiKey, apiBase, modelName, sslVerify)`。
区别只在配置**来源**，两种方式不冲突、可按工程习惯选择：

| | 方式一：手动接线 | 方式二：runtime LLM 配置体系 |
| --- | --- | --- |
| 配置来源 | 自定义配置键（本工程示例用 `llm.*` + `@Value`） | `openjiuwen.service.llm.*`（`LlmProperties`） |
| 解析 | 代码自行读取后直接传给 `configureModelClient` | 注入 `LlmConfigResolver` Bean → `resolve()` 得 `ResolvedLlmConfig`（provider / apiKey / apiBase / modelName / systemPrompt / temperature / timeout / maxIterations 等），再映射进 `configureModelClient` |
| 凭证 | 自行管理 | `api-key` 经运行时 `CredentialDecryptor` 解密（可接 KMS） |
| 附加能力 | 无 | `auto-discover: true` 时可从约定路径的 api 配置文件加载（`config-file` 显式指定优先）；多 agent 共享同一份模型配置 |
| 适用 | 单 agent 小工程、希望显式直观 | 配置统一归入 `openjiuwen.service.*` 家族、密钥托管、多 agent 共享 |

> ⚠️ `LlmConfigResolver` 的解析结果**有缓存**（凭证解密可能走外部 KMS，启动期
> 一次性解析）——运行期改 `LlmProperties` 不生效；要调整 systemPrompt 等值，
> 必须在首次 `resolve()` 之前完成。

## 生命周期

handler Bean 注册后由框架驱动：init hooks → `start()` → 服务流量 → `stop()`；
`/v1/reset_conversation` 请求触发 `clearSession(conversationId)`。探针（probe）端点由
`agent-service-app` 自带，无需业务代码。

## API 锚点（jar 内类，按依赖可查）

- 执行 SPI：`com.openjiuwen.service.spec.spi.AgentHandler` / `QueryStreamObserver`
- runtime 编排边界：`com.openjiuwen.service.spec.spi.ServeOrchestrator`（通常由框架拥有）
- DTO：`com.openjiuwen.service.spec.dto.*`（QueryRequest、ServeRequest、QueryResponse、QueryChunk、
  ResetConversationRequest、ResetConversationResponse、HealthResponse、AgentFailureDescriptor）
- 结构化失败：`com.openjiuwen.service.spec.exception.AgentExecutionException`
- 路径常量：`com.openjiuwen.service.spec.paths.AgentServicePaths` / `A2AServicePaths`
- 生命周期：`com.openjiuwen.service.spec.lifecycle.*`
- 托管共享资源：`com.openjiuwen.service.spec.hosting.HostedSharedLifecycle`
- 安全：`com.openjiuwen.service.spec.security.*`
- 基础设施：`com.openjiuwen.service.spec.spi.RuntimeRedisClient` / `MiddlewareAdapterRegistrar`
- 并发：`com.openjiuwen.service.spec.concurrency.TaskAdmissionGate` / `TaskAdmissionListener` / `ActiveTaskQuery` / `ActiveTaskInfo` / `ConcurrencyLoadSnapshot`
- 凭据：`com.openjiuwen.service.adapters.common.credential.CredentialDecryptor`
- Memory Store：`com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreProvider`
- 外部 client 装配：`com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar` / `AgentCoreMcpClientDecoratorFactory` / `AgentCoreRemoteClientDecoratorFactory` / `AgentCoreRemoteClientFactory`
- 托管实现：`com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler`
- LLM 配置：`com.openjiuwen.service.app.config.llm.LlmProperties` / `LlmConfigResolver` / `ResolvedLlmConfig`

## See also

- [配置驱动 Agent](../how-to/config-driven-agent.md)：YAML 装配与代码构造的边界（handler 自动装配三条件）
- [中间件配置](../how-to/middleware.md)：checkpointer / Redis / 长期记忆的 `middleware.*` 配置
- [A2A 跨智能体调用机制](../how-to/a2a.md)：a2a.* 配置的完整机制
- [WorkflowAgent 编排指南](../how-to/workflow-agent.md)：WorkflowAgent 经本 handler 托管的完整示例
- [runtime-ext 接口文档](runtime-ext.md)：外部协议 handler（versatile 等）
- [日志、Trace 与轨迹扩展](../spi/observability.md)：可替换日志、Trace handler 与轨迹身份桥
