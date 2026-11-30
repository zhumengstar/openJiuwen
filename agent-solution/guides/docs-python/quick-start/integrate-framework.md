---
title: 接入异构 Python Agent 框架：专项实施指南
description: 将 SPI 通用七步法应用到 AgentScope、企业自研框架或其他本地执行引擎的 AgentHandler 适配。
audience: both
---

# 接入异构 Python Agent 框架：专项实施指南

本页不是 SPI 通用流程的重复说明，而是把 [SPI 二次开发](extend-openjiuwen.md)七步法应用到“接入 AgentScope 或自研执行引擎”这一具体场景。只有执行引擎不是 `openjiuwen` agent-core 时才进入本页；ReAct、Workflow 和 DeepAgent 直接使用 `AgentCoreHandler`。

## 适用边界

| 需求 | 正确入口 |
| --- | --- |
| 接入 AgentScope、自研执行引擎或其他本地框架 | 实现 `AgentHandler`，继续本页 |
| 托管 agent-core Agent 或 Workflow | 使用 `AgentCoreHandler`，不要自行实现 SPI |
| 兼容已有 URL、JSON、错误信封或 SSE | 使用 `RestChannel`，见[自定义 REST](../how-to/custom-rest.md) |
| 替换 Redis、状态后端或技能中心 | 进入[基础设施](../spi/infrastructure.md)或 [SkillHub](../spi/skill-hub.md)扩展缝 |

框架私有事件、Session、Checkpoint、模型客户端和异常只能存在于 adapter 内，不得进入 runtime domain、协议层或 `agent/` 语义层。

## 执行引擎适配实施

### 1. 固定 Runtime 一侧契约

完整方法义务以 [AgentHandler SPI](../spi/agent-handler.md) 为准。专项实现至少要形成以下映射：

| Runtime 侧 | 异构引擎侧要解决的问题 |
| --- | --- |
| `ServeRequest` | 用户消息、会话、metadata、附件和续接输入怎样进入框架 |
| `QueryChunk` | 文本、thought、tool start/result、终答、中断和错误怎样转成中性事件 |
| `query` / `stream_query` | 同步聚合和异步流如何共用一套执行语义 |
| `start` / `is_healthy` / `stop` | 模型客户端、连接、线程或进程何时建立、就绪、排水和释放 |
| `clear_session` | runtime conversation id 与框架 session/checkpoint 怎样对应并清理 |

成功完成由异步流正常结束表达；终答在结束前输出。不要增加不存在的 completed chunk。消费方停止迭代表达取消；若返回 async generator，还应在 `aclose()` 路径释放上游资源。

### 2. 隔离原生事件和错误

建立单向 translator：

```text
ServeRequest → framework input
framework event → QueryChunk
framework exception → 脱敏 error chunk / exception boundary
```

未知事件必须选择记录、丢弃或失败之一，不能静默改变为另一种已知事件。Tool call id、conversation id、原生错误码和可恢复中断信息应在 runtime 契约允许的位置保留。

### 3. 在组合根注册和注入

推荐将实现放在 `service/framework/` 或 `service/adapter/`，通过公开 `create_a2a_app(handler, ...)` 或 `create_rest_app(handler, channel=...)` 注入。不要复制 orchestrator、Task 状态机、A2A executor 或 REST router。

扩展发现入口适用于独立 adapter 包；应用内只有一个明确实现时，直接在组合根构造并注入更容易审查。两种方式都要记录选择规则、生命周期所有者和配置来源。

## 专项验收

先直接测试 Handler，再测试同一个实例的协议投影：

1. 非流式单轮与流式单轮；
2. 多轮会话隔离和 `clear_session`；
3. Tool 事件、call id 和终答顺序；
4. 消费停止、超时和取消后的上游清理；
5. 中断与 `ServeRequest.for_resume` 续接；
6. 框架异常、错误码和敏感信息脱敏；
7. `start`、健康检查、排水、`stop` 和重复停止；
8. 将同一 Handler 注入 A2A 或 REST 后检查原始 wire。

通用覆盖项和证据格式见[契约测试](../spi/contract-testing.md)。`handler_fixture.py` 只能证明 runtime 接线；声明 AgentScope 或目标框架可用时，必须运行真实 adapter 的契约测试和至少一条真实 wire。

## 实施工件

| 工件 | 操作 | 目标位置 |
| --- | --- | --- |
| [`handler_fixture.py`](../snippets/handler_fixture.py) | 仅作为契约测试参考，不进入生产代码 | `tests/fixtures/handler.py` 或测试模块内 |
| [`framework_adapter_contract.py`](../snippets/framework_adapter_contract.py) | 新增并按目标框架补全 translator | `service/framework/translator.py` |
| 自定义 Handler | 新增 | `service/framework/handler.py` |
| A2A/REST 组合根 | 合并 Handler 注入，不复制执行链 | `service/application.py` |

## See also

- [SPI 二次开发](extend-openjiuwen.md)
- [AgentHandler SPI](../spi/agent-handler.md)
- [异构框架详细 How-to](../how-to/framework-adapter.md)
- [A2A](../how-to/a2a.md) / [自定义 REST](../how-to/custom-rest.md)
