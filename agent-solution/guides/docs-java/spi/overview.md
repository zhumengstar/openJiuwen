---
title: Java SPI 二开总览
description: 按执行、协议、基础设施、安全、能力 Provider、Bus 与 Client 选择扩展点，并用统一七步法交付
audience: both
---

# Java SPI 二开总览

SPI 导航按“我要替换什么能力”组织。细粒度 port 可以继续存在，但业务二开先选择能力域，再进入具体接口。看到 `public interface` 不能直接推断它是用户 SPI，还要确认实现职责、注册方式、生命周期和验收要求。

入口 README 只负责把用户引到这里；SPI 能力域、七步法和契约测试要求以本页及各专页为准。

## 固定七步法

所有 SPI 页面共享同一流程：

1. **确认缺口**：证明公开 API、配置或默认实现不能满足，而不是还没有找到用法。
2. **选择扩展点**：按下表选择最窄的能力域，不跨层替换。
3. **读完整契约**：输入输出、生命周期、并发、取消、错误、幂等、租户与敏感信息。
4. **写 Adapter/Provider**：隔离第三方私有类型，不把协议 SDK 或 DB client 泄漏到语义层。
5. **注册/注入**：使用公开 Bean、auto configuration 或 Factory 注册入口。
6. **Contract Test**：覆盖正常、异常、并发、超时、取消、重启、幂等和资源释放。
7. **Wire + Upgrade**：用真实 REST/A2A/后端验收，记录依赖来源，升级后重跑。

完整操作步骤见 [SPI 二次开发 Quick Start](../quick-start/extend-openjiuwen.md)，共性测试矩阵见
[契约测试](contract-testing.md)。

## 按替换能力选入口

| 能力域 | 典型缺口 | 公开扩展点 | 专页 |
| --- | --- | --- | --- |
| 执行引擎 | AgentScope、自研引擎或其他非 core 执行器 | `AgentHandler`，生命周期 hooks | [执行引擎](agent-handler.md) / [生命周期](lifecycle.md) |
| 协议外观 | 兼容既有 URL、JSON、鉴权上下文、错误信封或 SSE | `CustomRestProtocolAdapter` | [协议外观](protocol.md) |
| 基础设施与状态 | Redis、存储、会话、恢复、模型错误分类、上下文、沙箱或记忆后端 | Runtime client、Core Provider/Factory、ContextProcessor、SandboxConnector | [基础设施与状态](infrastructure.md) |
| 安全与治理 | IAM、RBAC/ABAC、OAuth/HMAC、出站凭据与工具护栏审计 | `FineGrainedAuthorizer`、`ExternalAuthenticator`、Guardrail 扩展 | [安全与治理](security.md) |
| 能力与执行扩展 | 企业技能中心、声明式资源、Agent Rail、回调或执行策略 | `SkillHubCatalogProvider`、Harness Provider、`AgentRail`、`AgentCallback` | [能力与执行扩展](capabilities.md) |
| 日志与观测 | 自定义日志、Trace handler、Rail 事件或入口身份关联 | `LoggerProtocol`、Trace handlers、`RailEventListener` | [日志、Trace 与轨迹](observability.md) |
| 意图解析 | 自定义目录初始化、匹配、结果动作或任务数量识别 | Intent Suite 四类策略接口 | [Intent Suite](intent-suite.md) |
| Studio DSL 宿主能力 | 知识库、Python、子工作流、工具、状态和成员工厂 | Studio DSL contract 接口 | [Studio DSL](studio-dsl.md) |
| 平台与传输 | Gateway、Event Bus、RDC 部署源、端侧工具/状态/传输 | Agent Bus ports、DeploymentDiscoveryProvider、JVM Client ports | [Agent Bus](agent-bus.md) / [JVM Client](agent-client.md) |

`contract-testing.md` 是所有 SPI 共用的契约测试说明，不属于某一个能力层；完成任一层扩展后都应回到[通用契约测试](contract-testing.md)执行对应测试。

`CustomRestProtocolAdapter` 只改变协议外观；`AgentHandler` 只适配执行引擎；基础设施 Provider 只替换持久化或客户端。一个需求可能组合多个扩展点，但每个 adapter 必须保持单一职责。

扩展点也不都采用同一种发现方式：core Provider 可能由 Factory 显式注册或 `ServiceLoader` 发现；runtime 常通过 Spring Bean 注入；Intent Suite 和部分 rails 使用构造器/Builder 注入；日志、Trace 与 Studio DSL 还包含进程级显式注册入口。具体以专页的注册说明为准。

## 稳定性层级

| 层级 | 判断 | 使用要求 |
| --- | --- | --- |
| 用户 SPI | 随发布构件提供接口、公开注册入口和明确实现义务 | 可以二开；升级时重跑契约测试 |
| 高级扩展端口 | 随发布构件提供，但部署语义依赖组合方式 | 按本次发布锁定依赖；补齐并发、失败、租户和恢复测试 |
| 预览能力 | 尚未随当前发布提供 | 不写入稳定生成路径，以提供该能力的正式发布为准 |
| 内部实现 | Controller、Orchestrator、内部 client、自动配置协作者或示例私有类 | 不能由业务直接依赖或实现 |

## 共同红线

- `agent/` 语义层不依赖 runtime、Spring、协议 SDK 或数据库 client；
- adapter 对上只暴露 OpenJiuwen 公开契约；
- 不复制 runtime 的 Controller、协议编排或 Task 状态机；
- 不把测试替身通过当成真实后端或真实 wire 已通过；
- 依赖来源、契约测试、wire 结果和未验证边界必须留证。

## See also

- [SPI 二次开发](../quick-start/extend-openjiuwen.md)
- [Java API 总览](../api/overview.md)
- [工程分层红线](../conventions/project-conventions.md)
- [生产就绪](../how-to/production-readiness.md)
