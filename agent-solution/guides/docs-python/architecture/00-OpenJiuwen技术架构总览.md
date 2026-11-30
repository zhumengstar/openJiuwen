---
title: OpenJiuwen Python Agent 技术架构总览
description: agent-core、runtime、适配器与宿主的分层、职责边界和主调用链。
audience: both
---

# OpenJiuwen Python Agent 技术架构总览

本目录帮助开发者建立实现 Agent 和扩展 runtime 所需的心智模型，不维护源码仓库百科。具体签名查 [API](../api/overview.md)，外部实现契约查 [SPI](../spi/overview.md)，操作步骤查 [How-to](../how-to/overview.md)。

## 一、文档地图

| 文档 | 回答的问题 |
|---|---|
| 本页 | 系统由哪些层组成，一次请求怎样穿过这些层 |
| [agent-core 与 runtime 协作架构](01-agent-core-python技术架构.md) | Agent 语义、托管和宿主职责如何分开 |
| [runtime 生命周期、协议与扩展架构](02-agent-runtime-python技术架构.md) | 生命周期、状态、协议和扩展点如何协作 |

## 二、分层与职责

```text
业务 Agent / 应用装配
        |
        v
agent-core：Agent、Workflow、Tool、Rail、会话内执行
        |
        v
runtime：统一执行契约、Task、协议投影、状态与生命周期
        |
        v
宿主：进程、鉴权、公开路由、探针、配置装载与部署
```

适配器位于 runtime 边界：向内只交换 `ServeRequest`、`QueryChunk` 等领域对象，向外翻译 agent-core、AgentScope、远端协议、A2A、REST、Redis 或总线的私有类型。

## 三、一次请求的主调用链

1. 业务代码用 agent-core 构造并登记 Agent、Workflow 和 Tool。
2. runtime 用 `AgentCoreHandler` 或异构 `AgentHandler` 统一执行入口。
3. A2A 或 REST 入站适配器将请求转换为 `ServeRequest`。
4. 应用编排层选择 Handler，绑定会话与 Task，并登记在途流。
5. Handler 把框架原生输出转换为 `QueryChunk`。
6. 入站适配器把领域结果投影为 A2A Task/Event 或 REST JSON/SSE。
7. 状态观察者、共享存储和总线投影按同一终态规则推进。

每一层只转换自己的边界。Handler 不生成 HTTP 信封，协议入口不解析框架原生输出，宿主不重写 Task 状态机。

## 四、实现路径选择

| 场景 | 选择 |
|---|---|
| OpenJiuwen ReAct、Workflow、DeepAgent | 在 agent-core 开发，通过 `AgentCoreHandler` 托管 |
| AgentScope 或企业自研执行框架 | 在 adapter 中实现 `AgentHandler` SPI |
| 已有业务 HTTP/SSE 协议 | 实现 `RestChannel` SPI，只定制协议外观 |
| 远端 Agent 或工作流服务 | 使用 remote/Versatile 适配器 |
| runtime 协议和生命周期测试 | 使用确定性替身，并明确它不代表真实模型贯通 |

## 五、不可跨越的边界

- Agent 推理、Tool、Rail 和 Workflow 属于 agent-core；runtime 不重新实现推理循环。
- Task、协议投影、外置状态和排水属于 runtime；Agent 业务层不直接操作这些内部对象。
- 进程、鉴权、公开健康检查和部署策略属于宿主；runtime 只提供可组合的应用与就绪状态。
- 终答是内容事件，成功完成由异步流正常结束表达，不能制造 `COMPLETED` chunk。
- 进程内 registry 不是跨副本事实源；需要恢复、查询或去重的状态必须通过相应端口外置。

## See also

- [从哪里开始](../README.md)
- [项目约定](../conventions/project-conventions.md)
- [版本兼容与运行基线](../compatibility.md)
