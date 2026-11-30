---
title: agent-core 与 runtime 协作架构
description: Core 的 Agent、上下文、记忆、工具与协作能力，以及通过适配器接入 Runtime 的版本和职责边界
audience: both
---

# agent-core 与 runtime 协作架构

## 一、版本与定位

本页说明 Python Core 的执行能力与 Runtime 的托管边界。组件适用版本及依赖范围见[兼容性说明](../compatibility.md)。

agent-core 负责 Agent 语义和会话内执行；runtime 负责托管、协议和运行控制；宿主负责把二者装成可部署服务。

| 层 | 负责 | 不负责 |
|---|---|---|
| agent-core | ReAct、Workflow、DeepAgent、Tool、Rail、模型调用、会话内状态 | HTTP/A2A、Task 状态机、服务排水 |
| runtime | Handler、Task、A2A/REST 投影、续接、状态端口、生命周期 | Agent 推理逻辑、业务 Prompt、部署策略 |
| 宿主 | 配置装载、资源登记、鉴权、路由、探针、进程和部署 | 改写框架输出语义或维护第二套 Task 状态 |

## 二、三类 Agent 的共同接入方式

| 形态 | agent-core 中的职责 | runtime 接入 |
|---|---|---|
| ReAct | 模型与 Tool 循环，直到终答或达到迭代限制 | 登记 Agent 和 Tool 后由 `AgentCoreHandler` 执行 |
| Workflow | DAG 节点、分支、循环和节点状态 | 登记 Workflow 后由同一 Handler 适配 |
| DeepAgent | 目标导向任务循环、Rail 和工作区 | 构造并登记后由同一 Handler 托管 |

选择、构造和运行步骤分别见 [Agent 开发路径](../how-to/agent-development-path.md)、[ReAct](../how-to/react-agent.md)、[Workflow](../how-to/workflow-agent.md) 和 [DeepAgent](../how-to/deepagent.md)。

## 三、常用适配链路与实例托管

```text
运行资源登记：Runner.resource_mgr
执行入口：Runner 的 Agent / Workflow 流式执行
输出转换：agent-core 原生 OutputSchema -> runtime QueryChunk
```

`AgentCoreHandler` 位于这三个接触面上：它按登记形态解析执行资源、调用 agent-core、转换原生帧，并把会话、终答、错误和中断收敛为 runtime 领域契约。

需要按任务创建 Agent 时，使用 `AgentFactory` 与 `TaskScopedHandler` 管理实例；需要请求准备与收尾时，使用适配器的公开元数据钩子。它们扩展托管方式，不改变 Core 的推理语义，见 [AgentHandler SPI](../spi/agent-handler.md)。

工具元数据与执行体是两件事。Agent 需要知道工具能力，Runner 也需要登记可执行实例；具体调用方式见 [agent-core API](../api/agent-core-python.md) 和 [Tool 指南](../how-to/tools.md)。

## 四、Rail、会话与流的边界

Rail 是 agent-core 推理循环中的钩子链。`ForceFinishRequest` 由 Rail 提出、框架执行，不是 Rail 直接返回终答。`openjiuwen.harness.rails` 导出 `AskUserRail`、`BaseInterruptRail` 和 `ConfirmInterruptRail`；工作流也可以使用 `QuestionerComponent`。适用边界和装配方式见 [Rail 指南](../how-to/rails.md)。

agent-core 原生 `OutputSchema` 帧只在 adapter 内使用，不能直接暴露给 A2A 或 REST 客户端。对外稳定语义是 runtime 的 `QueryChunk` 及其协议投影。

## 五、不由 runtime 承载的能力

Core 提供以下能力，可在语义层或独立作业中装配：

| 能力 | 作用 | 开发入口 |
| --- | --- | --- |
| ContextEngine、知识库与长期记忆 | 管理模型窗口、检索资料和跨会话记忆 | [状态与记忆](../how-to/state-and-cache.md) |
| SysOperation 与沙箱 | 统一文件、Shell、代码执行及环境生命周期 | [Tools](../how-to/tools.md) |
| 声明式 Harness 与 Agent Teams | 构造 DeepAgent、装载插件、选择执行后端和编排团队 | [DeepAgent](../how-to/deepagent.md) |
| 评估、优化与开发工具 | 评价答案、优化参数、辅助生成 Prompt 或 Agent | [验证与评估](../how-to/verification.md) / [Core API](../api/agent-core-python.md) |

SubAgent、跨会话记忆和 agent-core 存储抽象可以存在于语义层或宿主层，但当前 runtime 没有对应的统一托管配置。runtime 已提供 OTel 与 `trajectory.link` 装配，范围是请求、Agent/LLM/Tool、远端传播、执行树和审计；不要把它与 agent-core 自身可能提供的其他观测能力混为一层，见[可观测性](../how-to/observability.md)。

## See also

- [技术架构总览](00-OpenJiuwen技术架构总览.md)
- [runtime 生命周期、协议与扩展架构](02-agent-runtime-python技术架构.md)
- [agent-core Python API](../api/agent-core-python.md)
- [版本兼容与运行基线](../compatibility.md)
