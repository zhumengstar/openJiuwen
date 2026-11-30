---
title: runtime-ext 接口文档（agent-runtime-ext-java）
description: agent-solution 中面向服务开发者的 versatile、AgentScope、agentcore-ext、SkillHub、Custom REST、Agent Bus Consumer 与轨迹扩展
audience: ai-coding
---

# runtime-ext 接口文档

runtime-ext 是 agent-solution 仓内对 agent-runtime-java 的扩展模块集合：在不修改 runtime
内核的前提下，增加外部协议 adapter、增强版 handler、SkillHub、Custom REST、AgentScope 和轨迹身份接入。
本页补充 Runtime Bus Consumer 的模块边界；Gateway、Event Bus 与 RDC 的完整契约见独立的 Agent Bus API。

## 扩展与 artifact 对照

| 能力 | Artifact | 关键公开类 | 一句话说明 |
| --- | --- | --- | --- |
| versatile adapter | `agent-service-adapters-versatile` | `com.openjiuwen.service.adapters.versatile.agentfw.VersatileAgentHandler` | 把 versatile（HTTP+SSE）工作流端点包成标准 AgentHandler |
| agentcore-ext handler | `agent-service-adapters-agentcore-ext` | `com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler` | 基础 handler + 远端 A2A 工具注入 + SkillHub 注入点 |
| SkillHub SPI | `agent-service-spec-ext` | `com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider` | 自定义技能源与 SkillHub 配置契约 |
| AgentScope adapter | `agent-service-adapters-agentscope` | `com.openjiuwen.service.adapters.agentscope.agentfw.AgentScopeAgentHandler` | 把 AgentScope ReAct/Harness Agent 接入 runtime Handler |
| Custom REST | `agent-service-app-custom-rest` | `com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter` | 宿主 REST/SSE 协议与 runtime A2A 契约双向桥接 |
| trajectory identity | `agent-service-spec-ext` / runtime ext | `com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge` | 为轨迹/审计扩展提供身份关联契约 |
| Agent Bus Consumer | `agent-service-bus-consumer` | `com.openjiuwen.service.bus.consumer.autoconfigure.BusConsumerProperties` | 把 Bus 请求桥接到 Runtime A2A/Task，并发布状态投影 |

依赖版本和模块关系以 [版本兼容与依赖坐标](../compatibility.md) 中说明的 solution 发布 POM 为准。

## versatile adapter 速览

接入方式与本地 handler 一致：提供一个 `AgentHandler` Bean。

```java
import com.openjiuwen.service.adapters.versatile.agentfw.VersatileAgentHandler;
import com.openjiuwen.service.adapters.versatile.autoconfigure.VersatileProperties;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(VersatileProperties.class)
public class VersatileAgentRuntimeConfiguration {

    @Bean
    AgentHandler versatileAgentHandler(VersatileProperties properties) {
        return new VersatileAgentHandler(properties);
    }
}
```

配置前缀 `openjiuwen.service.versatile.*`，用户可设置项：

- **url-template**：会话端点模板，`{conversation_id}` 占位逐调用填充。必填。
- **result-node-name**：SSE 流中承载最终结果的节点名。
- **timeout**：默认 600s。**insecure-skip-verify**：默认 false。
- **headers-template / forward-header-whitelist**：出站静态 header / 入站透传白名单。
- **result-extractions[]**：结果后抽取规则（`get` → `match`）。**log-mask-sensitive**：日志脱敏，默认 true。

> 其余属性（意图路由、中断映射、歧义自愈等）为框架内部配置，不属于用户可设置边界。
> 完整装配示例与编排模式见 [Versatile 对接指南](../how-to/versatile-agent.md)。

## 远端 A2A 工具注入速览

`JiuwenCoreAgentExtHandler` 必须接收已构造的 Agent 实例并由应用手动声明 Bean；
`handler` 配置不会自动构造 ext handler。

```java
AgentHandler handler = new JiuwenCoreAgentExtHandler(agent);
```

```yaml
openjiuwen:
  service:
    a2a:
      remote-agents:
        - name: <远端 spring.application.name>
          url: ${REMOTE_CARD_URL:}
```

> ⚠️ `remote-agents → tool` 的自动注入**不是对所有 Agent 类型通用**。
> 当前实现只会解析 `BaseAgent`（包括 ReActAgent）或 `DeepAgent` 内部的 BaseAgent；
> `WorkflowAgent` 不能作为主控通过这段配置自动获得远端工具。WorkflowAgent 仍可作为
> A2A 被调用方；若它要主动调用远端 Agent，应在 workflow 内显式建模相应 Tool/组件。

注入发生在每次执行前；支持类型上的远端 skill 会变成本地工具，中断
（`INPUT_REQUIRED`）沿工具调用链透传。完整边界见
[A2A 跨智能体调用机制](../how-to/a2a.md)。

## SkillHub API

- `SkillHubCatalogProvider`：目录同步 SPI，负责完整目录、版本解析、暂存下载与校验；通过 Spring Bean 接入，见[实现契约](../spi/capabilities.md#skillhub-目录与按需访问)。
- `SkillHubRuntimeProvider`：`search(String keyword)` 返回 `List<SkillHubSearchResult>`；`download(String skillId)` 返回本地 `Path`，随后通过 `verify(Path)` 校验。
- `com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubRuntimeAccess`：实现按需访问接口，可由 `runtime-access.enabled` 自动装配。同步模式读取已发布缓存；独立模式连接 OpenJiuwen Hub。自行构造时可传入 `(SkillHubProvider, SkillHubConfig, String decryptedToken)`，由调用方启动并关闭组件。
- `SkillHubRuntimeAccess.source(skillId, null)`：返回可关闭的 `SourceLease`，其 `path()` 在租约关闭前保持可读。复制或注册技能时，在 try-with-resources 范围内完成路径读取；`download()` 返回的裸路径不持有租约，不应跨目录同步长期保存。
- `SkillInvocationReadiness.requireSkillsReady()`：由宿主在执行前检查技能就绪状态；不可用时返回可重试的执行错误。

目录与运行时 Provider 位于 `com.openjiuwen.service.spec.ext.skillhub.spi`；就绪接口位于
`com.openjiuwen.service.spec.ext.skill`。仅实现批量下载接口
`SkillHubProvider` 不等于接入目录同步。配置、管理 HTTP API 和失败语义见[SkillHub 指南](../how-to/skillhub.md)。

## AgentScope adapter 速览

`AgentScopeAgentHandler` 是非 `agent-core-java` 执行引擎的适配器，提供 `forReActAgent(ReActAgent)` 和 `forHarnessAgent(HarnessAgent)` 工厂入口，并实现 runtime 的查询、流式、恢复和中断契约。它需要 AgentScope 依赖和自己的会话状态，不应与 `JiuwenCoreAgentHandler` 混用来托管同一个 Agent 实例。

依赖版本和模块关系以 `agent-solution` 发布时的根 POM 为准；使用该适配器时，应按同一发布中的
AgentScope 依赖和配置进行编译与 wire 验证。

```java
AgentHandler handler = AgentScopeAgentHandler.forReActAgent(agentScopeAgent);
```

该适配器的查询/流式超时、取消和并发语义应通过真实 wire 测试确认；应用只声明生成的 `AgentHandler` Bean，不复制其内部 invoker 或事件映射器。

## 轨迹与扩展边界

`TrajectoryIdentityBridge` 只定义身份关联扩展点。装配侧通过 `register(IngressIdentityConsumer)` 安装一个进程级 consumer，Bus 等入口通过 `bind(IngressIdentity)` 上报 context、trace、tenant 和 channel；未注册时为 no-op，停止或测试时可 `clear()`。完整轨迹存储、运行树和审计能力属于 solution runtime 扩展，需按对应 artifact 和配置启用。它们不改变 `AgentHandler`、`QueryResponse` 或 `QueryChunk` 的基础契约。实现义务见[日志、Trace 与轨迹扩展](../spi/observability.md)。

## Agent Bus Consumer 速览

设置 `openjiuwen.service.bus.consumer.enabled=true` 后，模块复用 Runtime 的 A2A `RequestHandler` 与
`TaskStore` 处理总线请求。必须配置稳定的 `openjiuwen.service.service-id`，并让 SDK 的 runtime/caller
role 同时引用该公共开关；Runtime 侧保持 `agent-bus.reliability.enabled=false`。完整接线、状态投影和
流式边界见 [Runtime Bus Consumer 指南](../how-to/runtime-bus-consumer.md)。

## API 锚点（jar 内类，按依赖可查）

- versatile：`com.openjiuwen.service.adapters.versatile.agentfw.VersatileAgentHandler`、`...versatile.autoconfigure.VersatileProperties`
- AgentScope：`com.openjiuwen.service.adapters.agentscope.agentfw.AgentScopeAgentHandler`
- ext handler：`com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler`
- SkillHub SPI：`com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider`、`...spec.ext.skillhub.SkillHubConfig`
- Custom REST SPI：`com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter`
- trajectory：`com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge`
- tool guardrail audit：`com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailAuditIdentity` / `GuardrailAuditSink`
- Agent Bus Consumer：`com.openjiuwen.service.bus.consumer.autoconfigure.BusConsumerProperties`

## See also

- [agent-runtime-java 接口文档](agent-runtime-java.md)
- [A2A 跨智能体调用机制](../how-to/a2a.md)
- [Workflow ↔ Versatile 对接指南](../how-to/versatile-agent.md)
- [SkillHub 技能注入](../how-to/skillhub.md)
- [自定义 REST 入口](../how-to/custom-rest.md)
- [配置驱动 Agent](../how-to/config-driven-agent.md)
- [Runtime Bus Consumer](../how-to/runtime-bus-consumer.md)
- [Agent Bus API](agent-bus.md)
- [日志、Trace 与轨迹扩展](../spi/observability.md)
- [安全与外部调用 SPI](../spi/security.md)
