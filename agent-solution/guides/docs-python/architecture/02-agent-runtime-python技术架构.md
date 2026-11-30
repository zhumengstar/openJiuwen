---
title: runtime 生命周期、协议与扩展架构
description: Python runtime 的内部依赖、生命周期、状态、协议投影和外部扩展模型。
audience: both
---

# runtime 生命周期、协议与扩展架构

## 一、内部依赖方向

```text
domain <- ports <- application <- adapters <- bootstrap / deploy
```

| 层 | 职责 |
|---|---|
| `domain` | 请求、结果、Task 状态和续接等领域事实 |
| `ports` | Handler、状态、缓存、远端、总线和 SkillHub 边界 |
| `application` | 执行编排、在途流、远端批次和事件消费 |
| `adapters` | A2A/REST 入站，以及框架、远端和基础设施出站转换 |
| `bootstrap` | 配置加载、扩展发现、契约检查、生命周期和应用工厂 |

依赖只能向左。框架、协议和基础设施私有类型不得进入 domain 或 application。

## 二、生命周期与运行状态

runtime 使用六个阶段组织宿主协作：

```text
configure -> initialize -> ready -> serve -> drain -> close
```

初始化完成且 Handler 健康后才能 ready；关闭时先停止接收新请求，再等待在途流，最后停止 Handler 和基础设施资源。客户端断连与服务器排水是不同事件，必须分别处理。

状态按可见性分层：

| 状态 | 位置 | 跨副本要求 |
|---|---|---|
| Handler 健康、在途流、连接和取消句柄 | 进程内 | 重启后重建，不直接外置 |
| 等待输入窗口 | 进程内有界 registry | 跨副本续接需要共享关联事实 |
| A2A Task、会话快照、去重和投影状态 | Store/Cache/Bus 端口 | 多副本或恢复场景必须外置 |

Task 终态只能单向推进。用户交互进入 `input-required`，续接请求必须回到同一会话和恢复点。

## 三、协议投影

| 协议面 | 入口 | 责任 |
|---|---|---|
| A2A | `bootstrap/a2a_app.py`、`adapters/inbound/a2a/` | Agent Card、JSON-RPC、Task、状态事件和 Artifact |
| 自定义 REST | `bootstrap/rest_app.py`、`adapters/inbound/rest/` | 业务 URL、请求字段、JSON/SSE 和错误信封 |
| 南向远端 | `adapters/outbound/remote/`、`versatile/` | 远端请求、流、回调、取消和失败映射 |

Handler 只产生领域结果。终答必须先作为内容 chunk 出现，异步迭代器正常结束才表示成功；显式异常映射为 error，无终态断流按对应入口的中断规则处理。

A2A 的当前 JSON-RPC 方法面是 `SendMessage`、`SendStreamingMessage`、`GetTask`、`ListTasks`、`SubscribeToTask` 和 `CancelTask`。具体请求与响应形态见 [runtime API](../api/agent-runtime-python.md) 和 [A2A 指南](../how-to/a2a.md)。

## 四、扩展模型

| 扩展目标 | 对外边界 | 说明 |
|---|---|---|
| 异构执行框架 | `AgentHandler` | 把原生输入、输出、会话和取消转换为 runtime 契约 |
| 业务 REST/SSE | `RestChannel` | 只改变协议外观，不接管执行、Task 或生命周期 |
| 技能中心与安装目标 | `SkillHubProvider`、`SkillMaterialInstaller`、`SkillTargetResolver` | 分离材料来源、安装动作和可选目标解析 |
| 状态、缓存、远端、回调和总线 | 对应 `ports` 协议 | 属于高级基础设施扩展，需要明确多副本和故障语义 |

公开实现义务、装配方式和契约测试统一维护在 [SPI 二开总览](../spi/overview.md)，本页不复制方法签名。

## 五、跨模块不变量

- 契约检查在启动期拒绝不完整实现；`runtime_checkable` 本身不检查方法签名。
- 事件队列、等待 registry 和排水窗口必须有容量与清理时机，避免无界增长。
- adapter 可以先投影 error chunk，再传播异常推动 Task 失败；不能吞掉异常并把流伪装成成功结束。
- 函数、应用往返、原始 SSE、真 socket/容器和差分验证是不同层级，不能相互替代。
- 类或 Protocol 存在不等于已经装配；能力声明必须同时给出实现、组合根和验证证据。

## See also

- [技术架构总览](00-OpenJiuwen技术架构总览.md)
- [agent-core 与 runtime 协作架构](01-agent-core-python技术架构.md)
- [SPI 二开总览](../spi/overview.md)
- [验证指南](../how-to/verification.md)
