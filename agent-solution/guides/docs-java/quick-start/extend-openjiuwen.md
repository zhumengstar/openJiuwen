---
title: 完成一次 Java SPI 二次开发
description: 用固定七步法确认缺口、选择扩展点、实现和注入 Adapter，并完成契约、wire 与升级验证
audience: both
status: verified
---

# 完成一次 Java SPI 二次开发

本页是所有 Java SPI 二开的统一入口。只有默认公开 API、配置或现成 Provider 无法满足需求时才进入此路径；接口“看起来可实现”不等于它是面向用户的稳定 SPI。

其中的 [异构框架接入](integrate-framework.md) 是“选择执行引擎 SPI、实现 Adapter、注册并验证”的一个完整示例。其他 SPI 扩展也按同样的思路执行：先确认缺口，再选择接口、实现、注册，最后完成契约和真实请求验证。

## 1. 确认缺口

先写一条可验证的缺口陈述，例如“现有 `RuntimeRedisClient` 不能接入企业 Redis 凭据轮转”，并依次排除：

- 只是还没有找到已有 How-to 或配置项；
- 内置 adapter/Provider 已经支持；
- 可以通过组合公开 API 完成；
- 需求实际属于业务逻辑，不应进入框架扩展层。

不能说明默认能力为什么不足时，先停止二开。

## 2. 选择扩展点

| 要替换什么 | 首选扩展点 | 专页 |
| --- | --- | --- |
| AgentScope、自研引擎等执行引擎 | `AgentHandler` | [执行引擎](../spi/agent-handler.md) |
| 既有 URL、JSON、错误信封或 SSE | `CustomRestProtocolAdapter` | [协议外观](../spi/protocol.md) |
| Redis、KV/对象/向量、Session、Checkpointer、Workspace、Memory | 对应 Client/Provider/Factory | [基础设施与状态](../spi/infrastructure.md) |
| IAM、RBAC、OAuth、HMAC、TLS 材料 | `FineGrainedAuthorizer` / `ExternalAuthenticator` | [安全与治理](../spi/security.md) |
| 技能中心、Rail、Callback 与执行策略 | `SkillHubCatalogProvider` / `AgentRail` / `AgentCallback` / 对应策略接口 | [能力与执行扩展](../spi/capabilities.md) |
| 日志、结构化事件、Trace 与 Rail 事件 | `LoggerProtocol` / Trace handlers / `RailEventListener` | [日志、Trace 与轨迹](../spi/observability.md) |
| 意图目录、匹配和结果动作 | Intent Suite 四类策略接口 | [Intent Suite](../spi/intent-suite.md) |
| Studio DSL 知识库、执行器、状态和成员能力 | Studio DSL contract 接口 | [Studio DSL](../spi/studio-dsl.md) |
| Gateway、Event Bus、RDC | 对应 Agent Bus port | [平台与传输](../spi/agent-bus.md) |
| JVM 端侧工具、状态、治理或新传输 | 对应 Client port | [平台与传输](../spi/agent-client.md) |

Java 的 REST 协议扩展契约是
`com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter`；只在需要改变 URL、JSON 或 SSE 外观时使用它。

## 3. 读完整契约

在编码前写出契约表，至少覆盖输入/输出、生命周期、线程安全、并发、超时、取消、错误映射、幂等、租户隔离、敏感信息和资源释放。公开签名从 [API 总览](../api/overview.md) 定位，外部实现义务从对应 SPI 页面读取。

## 4. 编写 Adapter 或 Provider

把第三方 SDK、数据库 client 和私有 DTO 限制在 adapter 内。对上只暴露 OpenJiuwen 的公开 DTO、接口和值类型；不要让协议 SDK 或基础设施类型泄漏到 `agent/` 语义层。正常结果、业务拒绝、超时、取消和系统错误必须分别映射。

## 5. 注册或注入

Spring 扩展通常通过显式 Bean 或受支持的 auto configuration 注入；core Provider 按具体契约通过对应 Factory 的 `register(...)` 显式注册或由 `ServiceLoader` 发现，策略类也可能经构造器/Builder 注入。注册必须发生在首个请求和 `Runner.start()` 之前，并且只注册一次。不要扫描实现包或复制 runtime 的 Controller/Orchestrator 来“接线”。

## 6. Contract Test

按 [契约测试](../spi/contract-testing.md) 建立最小矩阵：正常、空值/非法输入、下游异常、并发、超时、取消、重启、幂等与资源释放。测试替身只能验证本地契约，不能替代真实后端测试。

## 7. Wire + Upgrade

通过真实 REST/A2A 原始协议验收，并记录依赖来源、测试命令和结果。升级 OpenJiuwen 或第三方 SDK 后，重新运行契约测试和 wire E2E；不要只凭编译成功判断兼容。

## 提交前确认

- 缺口陈述和扩展点选择可复核；
- adapter 没有越过 API/SPI 或 `agent/`/`service/` 分层；
- 注册入口、生命周期和失败语义明确；
- 契约矩阵全绿；
- 真实 wire 以及升级重跑证据已归档。

## See also

- [SPI 二开总览](../spi/overview.md)
- [契约测试](../spi/contract-testing.md)
- [异构框架接入](integrate-framework.md)
- [生产就绪](../how-to/production-readiness.md)
