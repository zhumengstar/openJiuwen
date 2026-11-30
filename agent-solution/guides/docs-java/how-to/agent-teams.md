---
title: 使用 Java Agent Teams 多智能体能力
description: 了解 agent-core-java 的 Agent Teams 能力、团队运行时边界和当前适用范围
audience: both
status: experimental
---

# 使用 Java Agent Teams 多智能体能力

`com.openjiuwen.agentteams` 是 core 中独立于普通 `ReActAgent`、`WorkflowAgent` 和 `DeepAgent` 的团队运行时，负责成员、消息、任务板、协调、恢复和观测。它是高级能力，不应被写成普通 Agent 的默认替代方案。

## 适用场景 / 不适用场景

适合需要多个长期运行成员协作、任务分派、广播消息和团队恢复的场景。单个 Agent、固定 DAG 或普通 DeepAgent 子任务应优先使用对应的基础能力；不要因为存在多个 Tool 就引入 Team。

## 最小装配契约

当前 Team API 依赖 `TeamAgentSpec` 和持久化后端，构造入口是当前发布件的 `TeamFactory`。建议先在隔离环境建立一个成员、一个任务和一个会话的最小闭环，再接入 runtime 服务。

```java
import com.openjiuwen.agentteams.agent.TeamAgent;
import com.openjiuwen.agentteams.factory.TeamFactory;

// spec 是宿主已配置好成员、模型与存储的 TeamAgentSpec。
TeamAgent team = TeamFactory.createAgentTeam(spec);
try {
    team.dispatchTask("完成一个可验证的子任务");
} finally {
    team.close();
}
```

上面的片段表达资源生命周期，需由宿主提供可执行的成员定义；不是独立可运行工程。
已有团队开启新会话使用 `TeamFactory.resumePersistentTeam(team, sessionId)`，
从快照恢复使用 `TeamFactory.recoverAgentTeam(snapshot)`；快照需包含对应类型的 spec 与 context。

## 能力点逐个展开

### 团队模型

使用 `TeamAgentSpec`、`TeamMemberSpec`、`TeamRole` 和 `TeamModelConfig` 描述成员和模型分配；`TeamRuntimeContext` 提供会话、后端和运行时资源边界。

### 协作和恢复

`TeamAgent` 支持任务分发、消息交互、输入续接、取消、快照和恢复；`TeamRuntimeManager` 负责团队运行时管理。持久化和恢复必须与会话 ID、租户边界及关闭流程一起验证。

### 观测

Team 观测使用 `com.openjiuwen.agentteams.observability` 下的公开配置和设置入口；它与 core 的通用 tracer 扩展是不同的能力路径，不要在同一服务中无意间创建多个全局 OpenTelemetry provider。

## 配置项参考

- **团队成员规格**：为每个成员设置明确的角色、工具、工作区和模型引用。
- **会话和后端**：提供可恢复的会话存储；开发期内存实现不能作为多副本生产方案。
- **并发与取消**：限制成员并发和恢复重试，确保服务停止时关闭协调循环。
- **敏感数据**：团队消息、快照和观测 payload 按租户和脱敏策略处理。

## 坑位与排错

> ⚠️ Agent Teams 不是 runtime 的 `AgentHandler` 实现。要对外服务，先确认团队生命周期与请求级并发边界，再编写专用 Handler 或宿主适配；不要把 `TeamAgent` 强行当成普通 core Agent 传给不兼容的 Handler 构造器。

正确：把 Team 当作独立高级运行时，明确会话、持久化、成员和关闭语义。

错误：只调用 `dispatchTask()` 而不处理恢复、取消、消息积压和资源关闭。

## 端到端校验

1. 单成员任务成功和失败。
2. 多成员消息投递、任务板更新和最终完成。
3. 中途取消、进程重启后的会话恢复。
4. 成员异常恢复和服务停止时协调线程退出。
5. 观测数据脱敏并按 session/tenant 关联。

## API 锚点

- `com.openjiuwen.agentteams.agent.TeamAgent`
- `com.openjiuwen.agentteams.factory.TeamFactory`
- `com.openjiuwen.agentteams.runtime.TeamRuntimeManager`
- `com.openjiuwen.agentteams.schema.blueprint.TeamAgentSpec`
- `com.openjiuwen.agentteams.schema.team.TeamMemberSpec`
- `com.openjiuwen.agentteams.schema.team.TeamRuntimeContext`
- `com.openjiuwen.agentteams.observability.ObservabilityConfig`
- `com.openjiuwen.agentteams.observability.ObservabilitySetup`

## See also

- [Agent 开发路径](agent-development-path.md)
- [Memory 与会话状态](memory.md)
- [可观测性](observability.md)
