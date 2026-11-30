---
title: Python SPI 二开总览
description: 按执行、协议、能力 Provider 和基础设施选择扩展缝，并用统一七步法交付。
audience: both
status: verified
---

# Python SPI 二开总览

SPI 导航按“我要替换什么能力”组织。源码中的细粒度 `Protocol` 可以继续存在，但业务二开先选择能力域，再进入具体接口。看到 `@runtime_checkable Protocol` 不能直接推断它是用户 SPI，还要确认外部实现职责、公开注册方式、生命周期和验收判据。

入口 README 只负责把用户引到这里；SPI 能力域、七步法和契约测试要求以本页及各专页为准。
## 固定七步法

所有 SPI 页面共享同一流程：

1. **确认缺口**：证明公开 API、配置或默认实现不能满足，而不是“还不会用”。
2. **选择扩展缝**：按下表选择最窄的能力域，不跨层替换。
3. **读完整契约**：输入输出、生命周期、异步并发、取消、续接、错误、幂等、租户与敏感信息。
4. **写 Adapter/Provider**：隔离第三方私有类型，不把协议 SDK 或数据库客户端泄漏到语义层。
5. **注册/注入**：使用公开组合根参数、factory 或扩展发现入口。
6. **Contract Test**：覆盖正常、异常、并发、超时、取消、重启、幂等和资源释放。
7. **Wire + Upgrade**：用真实 REST/A2A/后端验收，记录支持版本，升级后重跑。

完整操作步骤见 [SPI 二次开发 Quick Start](../quick-start/extend-openjiuwen.md)，共性测试矩阵见[契约测试](contract-testing.md)。

## 按替换能力选入口

| 能力域 | 典型缺口 | 公开扩展缝 | 专页 |
| --- | --- | --- | --- |
| 执行引擎 | AgentScope、自研引擎或其他非 agent-core 执行器 | `AgentHandler`，可选 `InterruptNotifiable` | [执行引擎](agent-handler.md) |
| 协议外观 | 兼容既有 URL、JSON、鉴权上下文、错误信封或 SSE | `RestChannel` | [协议外观](rest-channel.md) |
| 能力 Provider | 企业技能中心或自定义技能安装目标 | `SkillHubProvider`、`SkillMaterialInstaller`、`SkillTargetResolver` | [SkillHub](skill-hub.md) |
| 基础设施与状态 | Session、State、Cache、数据库、远端、回调、总线、准入或轨迹存储 | 对应高级端口与 wiring factory | [基础设施与状态](infrastructure.md) |
| 出站安全与审计 | 认证材料、凭据解密和工具决策落库 | `ExternalAuthenticator`、`CredentialDecryptor`、`GuardrailAuditSink` | [基础设施 SPI](infrastructure.md) |
| 任务与共享资源 | 每任务新建 Agent、多实例共享连接池 | `AgentFactory`、`TaskScopedHandler`、`SharedLifecycle` | [执行引擎](agent-handler.md) / [生命周期](../how-to/lifecycle.md) |
| 响应元数据 | 成功响应附带业务关联事实 | `ResponseMetadataProvider` 及可选准备/收尾钩子 | [基础设施 SPI](infrastructure.md) |

Runtime 已提供出站认证、凭据解密与护栏审计扩展。入站身份认证、授权、公开路由和部署策略仍由宿主负责。
扩展发现的 entry point 注册与配置名称见 [基础设施 SPI](infrastructure.md)，不能把 Python 模块路径直接写进 `impl`。

## Core 扩展入口

以下扩展由 Python Core 提供，适用版本见 [组件与依赖范围](../compatibility.md#组件与依赖范围)。

| 需要改变的能力 | 扩展接口 | 实现义务与操作指南 |
| --- | --- | --- |
| 推理行为和输入输出 | `AgentRail`、直接 Callback | [基础设施 SPI](infrastructure.md) / [Rails](../how-to/rails.md) |
| 模型、日志与结构化事件 | `BaseModelClient`、`LoggerProtocol`、事件注册 | [基础设施 SPI](infrastructure.md) / [可观测性](../how-to/observability.md) |
| 存储、检查点、上下文、检索与记忆 | Store、CheckpointerProvider、ContextProcessor、检索抽象、MemoryProvider | [基础设施 SPI](infrastructure.md) / [状态与记忆](../how-to/state-and-cache.md) |
| 系统操作与沙箱 | OperationRegistry、SandboxRegistry | [基础设施 SPI](infrastructure.md) / [Tools](../how-to/tools.md) |
| DeepAgent 构造与执行后端 | Tool/Rail/SubAgent Provider、HarnessProvider 与宿主服务协议 | [基础设施 SPI](infrastructure.md) / [DeepAgent](../how-to/deepagent.md) |
| 评分、优化与能力指纹 | Metric、BaseEvaluator、Updater、CapabilityProvider | [基础设施 SPI](infrastructure.md) / [验证与评估](../how-to/verification.md) |

## 稳定性层级

| 层级 | 判断 | 使用要求 |
| --- | --- | --- |
| 用户 SPI | 源码和设计明确提供外部实现职责、公开注入入口和验收判据 | 可以二开；升级时重跑契约测试 |
| 高级扩展端口 | runtime 为解耦提供，但注入面或部署语义依赖组合方式 | 锁定 runtime commit；补齐失败、租户和恢复测试 |
| 预览或未闭环能力 | 配置或端口存在，但实现、消费方或注入面不完整 | 不写入稳定生成路径；明确未实现分支 |
| 内部实现 | Orchestrator、translator、registry、内部 helper 或测试替身 | 不能由业务直接依赖或实现 |

例如远端寻址当前支持静态端点清单；配置选择 `dynamic` 会在装配期拒绝，而不是静默退回静态。不能将该配置项视为可用的动态发现服务。

## 共同红线

- `agent/` 语义层不依赖 runtime、Web 框架、协议 SDK 或数据库客户端；
- adapter 对上只暴露 agent-core 或 runtime 的明确契约；
- 不复制 runtime 的 Controller、协议编排或 Task 状态机；
- 不把测试替身通过写成真实框架、真实后端或真实 wire 已通过；
- 版本、契约矩阵、wire 结果和未验证边界必须留证。

## See also

- [SPI 二次开发](../quick-start/extend-openjiuwen.md)
- [Python API 总览](../api/overview.md)
- [工程分层红线](../conventions/project-conventions.md)
- [生产就绪](../how-to/production-readiness.md)
