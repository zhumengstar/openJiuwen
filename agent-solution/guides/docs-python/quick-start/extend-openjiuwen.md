---
title: Python SPI 二次开发
description: 用固定七步法确认缺口、选择扩展缝、实现并注入 Adapter，再通过契约、wire 和升级复测交付。
audience: both
---

# Python SPI 二次开发

只有公开 API、配置和默认实现确实不能满足需求时才进入本路径。“还不知道怎么配置”或“没有找到示例”不是新增 SPI 的理由。普通 ReAct、Workflow 和 DeepAgent 使用 `AgentCoreHandler`，不需要自行实现执行 SPI。

## 固定七步法

### 1. 确认缺口

先查 [How-to](../how-to/overview.md)、[API](../api/overview.md) 和 [compatibility](../compatibility.md)，记录默认能力为什么不能满足。若配置、组合根参数或现有 Provider 已能完成任务，停止二开。

### 2. 选择扩展缝

| 要替换的能力 | 首选扩展缝 | 专项入口 |
| --- | --- | --- |
| AgentScope、自研引擎或其他本地执行器 | `AgentHandler` | [异构框架接入](integrate-framework.md) |
| 既有 URL、JSON、错误信封或 SSE 外观 | `RestChannel` | [自定义 REST](../how-to/custom-rest.md) |
| 企业技能中心或技能安装目标 | SkillHub Provider / Installer / Resolver | [SkillHub](../how-to/skillhub.md) |
| Session、State、Cache、Remote、Callback、Bus 或 Trajectory 后端 | 对应高级端口 | [基础设施扩展点](../spi/infrastructure.md) |

选择最窄的扩展缝。安全认证、公开路由、进程和部署策略属于宿主，不要因为 Java 存在同名 SPI 就在 Python 侧虚构契约。

### 3. 读完整契约

不仅看方法名，还要确认输入输出、生命周期、异步与并发模型、取消、续接、错误、幂等、租户隔离、敏感信息和资源释放。Python 的 `@runtime_checkable Protocol` 只检查成员存在，签名符合性仍需静态检查和契约测试。

### 4. 写 Adapter 或 Provider

第三方框架、协议 SDK、数据库和消息客户端类型只能存在于 adapter 内。对上返回 runtime 领域对象，不把私有事件、连接对象或裸字典泄漏到 `agent/`、domain 或 application。

### 5. 注册和注入

使用公开组合根参数、factory 或扩展发现入口注入。不要复制 `ServeOrchestrator`、Task 状态机、A2A executor 或 REST router。若当前公开 factory 没有注入参数，应把它判为“高级扩展或缺口”，而不是依赖内部 wiring。

### 6. Contract Test

按[契约测试矩阵](../spi/contract-testing.md)至少覆盖正常、异常、并发、超时、取消、续接、重启、幂等、敏感信息和资源释放。测试替身用于固定输入，不得被写成真实框架或真实后端已通过。

### 7. Wire + Upgrade

把实现注入真实 A2A 或 REST 组合根，检查原始 HTTP、JSON-RPC、Task、SSE 和错误信封。记录支持的 agent-core、runtime commit、协议 SDK 和后端版本；任一版本升级后重新执行契约与 wire 测试。

## 完成判据

- 缺口和扩展缝选择有记录，没有跨层替换；
- 第三方类型没有越过 adapter 边界；
- 注册入口是当前源码存在的公开组合根、factory 或扩展发现入口；
- 契约矩阵通过，失败项和未验证环境明确；
- 至少一条真实 A2A 或 REST wire 路径通过；
- 支持版本和升级重跑范围已记录。

## See also

- [SPI 二开总览](../spi/overview.md)
- [契约测试](../spi/contract-testing.md)
- [工程分层红线](../conventions/project-conventions.md)
- [验证指南](../how-to/verification.md)
