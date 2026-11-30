---
title: OpenJiuwen Python Agent 项目规范
description: 分层、装配、配置、协议、测试和示例必须遵守的工程规则。
audience: both
status: verified
---

# OpenJiuwen Python Agent 项目规范

本页只记录强制、稳定、可检查的规则。实现步骤查 [How-to](../how-to/overview.md)，接口签名查 [API](../api/overview.md) 和 [SPI](../spi/overview.md)。

## 分层

新业务 Agent 必须先在 agent-core 实现语义，再由 runtime 托管。只有异构框架、远端协议或 runtime 验收替身才直接实现 `AgentHandler`。

```text
业务 Agent -> agent-core -> runtime adapter -> REST / A2A

runtime 内部：domain <- ports <- application <- adapters <- bootstrap / deploy
```

- `agent/` 可以依赖 agent-core 和业务纯 Python 类型，不得依赖 FastAPI、A2A SDK、Redis 或 runtime 内部模块。
- `service/` 可以依赖 `agent/` 和 runtime 公开边界，依赖方向不得反转。
- 框架、协议和基础设施私有类型必须在 adapter 内转换，不得进入 domain 或 application。
- `bootstrap` 和 `deploy` 只做配置、依赖注入、生命周期和进程启动，不承载业务 Prompt 或推理逻辑。

常见代码应按以下位置落盘；二级目录可按业务内聚性调整，不必机械复制表中的目录名。

| 内容 | 放置层 | 边界 |
|---|---|---|
| Agent 定义、Prompt、Workflow DAG | `agent/` 语义层 | 只依赖 agent-core 与业务纯 Python 类型；不依赖 runtime 或 Web 框架 |
| Tool 的 Card、参数 schema 与业务执行语义 | `agent/` 语义层 | Tool 元数据和执行函数属于语义层；运行资源登记属于 `service/` |
| Rail | `agent/` 语义层 | 用于校验、重规划、收尾或人工介入，不在协议入口实现 |
| DeepAgent 与 SubAgent 的业务编排 | `agent/` 语义层 | 当前 runtime 只托管统一执行边界，不提供 SubAgent 的独立托管配置或统一接线 |
| `AgentHandler`、REST/A2A adapter、资源登记和组合根 | `service/` 服务层 | 负责将语义层产物托管和投影为协议，不重写 Agent 推理逻辑 |

## 装配

- Handler 必须满足 `AgentHandler` 完整契约；自定义 REST 通道必须满足 `RestChannel`。
- 同一进程中的 A2A 与 REST 入口必须共享执行编排、Task/Session Store 和生命周期对象。
- `start -> ready -> drain -> stop` 必须由同一个 lifespan 管理；readiness 不得使用与运行实例脱节的新对象。
- 接入自定义 Handler 时使用公开组合根注入，不复制一套 orchestrator、Task 状态机或协议入口。

## 配置与敏感信息

- 配置优先级是显式参数、宿主已加载配置、安全默认值；runtime 不擅自扫描当前目录或覆盖宿主环境变量。
- 每个配置项必须说明完整路径、类型、默认值、敏感性、适用入口和缺失行为。
- API key、真实网关地址、内部模型名和公网测试地址不得进入源码、Markdown、日志、夹具或提交历史。
- 公共文档、示例和提交历史不得写入本机绝对路径或当前机器的 secret。路径用仓库相对路径或 `<runtime-root>` 一类占位符；凭据使用环境变量名或 secret provider 名称。
- 凭据只能通过宿主配置或环境变量注入，错误和日志必须脱敏。

## 状态与协议

- Task、Session、Cache、事件投影和进程内运行句柄是不同语义，不得用一个通用字典或 Store 抹平。
- 不得用 `Any` 或 `dict` 绕过已存在的领域类型、端口或 SPI 契约。边界数据确实动态时，只能在 adapter 内使用，并记录原因、预期 shape 与转换为明确类型或端口对象的位置。
- 外置状态必须定义主键、租户隔离、TTL、幂等、并发覆盖和重启行为。
- `QueryChunk` 不承载 A2A Event 或 SSE framing；协议对象只存在于入站/出站 adapter。
- 终答是内容事件，成功完成是异步流正常结束；不得新增虚构的 completed chunk。
- 公开 wire 变更必须同步更新 parser、formatter、错误投影、原始 wire 测试和兼容性说明。

## 示例与验证

- `examples/minimal-agent-service/` 是完整可复制工程；其他 Example 是类型或协议骨架，`snippets/` 只保存可叠加片段。
- 示例必须包含完整 import、配置、启动方式、验证方式和限制，不得用省略代码冒充可运行实现。
- 语义示例必须锁定 `compatibility.md` 的稳定 agent-core 基线；runtime 示例必须与当前 runtime 源码契约一致。
- 替身测试只能证明 runtime 接线，不能证明真实模型、框架、远端或基础设施可用。
- 能力声明至少需要源码入口、组合根和对应层级测试；单元测试不能替代真实 socket、协议或部署验证。

## 契约变更

修改公开签名、wire 字段、Task 状态、错误码、事件顺序或生命周期时，必须同时：

1. 说明兼容策略和迁移影响。
2. 更新所有实现、adapter 和组合根。
3. 添加正例、反例和失败路径测试。
4. 重跑相关单测、wire 与部署验证。
5. 更新 API、SPI、How-to 和 `compatibility.md` 中的唯一事实。

禁止只改文档把未实现能力写成已交付，也禁止只改实现而保留过时契约。

## See also

- [技术架构总览](../architecture/00-OpenJiuwen技术架构总览.md)
- [工程目录结构](project-structure.md)
- [任务导向指南](../how-to/overview.md)
- [版本兼容与运行基线](../compatibility.md)
