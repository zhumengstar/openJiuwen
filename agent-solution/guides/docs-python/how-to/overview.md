---
title: Python 任务导向指南
description: 按 Build、Add capabilities、Integrate/Operate 三段开发旅程查找 Python How-to、完整骨架和增量片段。
audience: ai-coding
---

# Python 任务导向指南

首次使用先完成一条 [Quick Start](../quick-start/overview.md)，不要从本索引逐页阅读。How-to 负责适用边界、实施步骤、配置、排错和验证；完整多文件骨架在 [`examples/`](../examples/overview.md)，单文件增量在 [`snippets/`](../snippets/overview.md)。使用 Snippet 时以具体页面标注的“新增 / 替换 / 合并 / 仅验收”动作为准。

README 只保留入口分流；完整能力索引以本页为准。需要增加能力时，先在本页定位任务，再进入具体页面查看适用边界、实施步骤、配置、排错和验证。
> 组件依赖范围见[兼容性说明](../compatibility.md)。接入模型、Redis、技能中心、总线或远端 Agent 时，还需在目标环境验证连通性、权限和失败处理。

## Build

| 任务 | How-to | 配套骨架 / 片段 |
| --- | --- | --- |
| 选择 ReAct、Workflow、DeepAgent、Versatile 或异构引擎 | [Agent 开发路径](agent-development-path.md) | [最小工程](../examples/minimal-agent-service/) / [完整示例索引](../examples/overview.md) |
| 开发 ReAct Agent | [ReAct Agent](react-agent.md) | [ReAct 完整骨架](../examples/react/README.md) |
| 编排 Workflow | [Workflow](workflow-agent.md) | [Workflow 完整骨架](../examples/workflow/README.md) |
| 开发 DeepAgent | [DeepAgent](deepagent.md) | [DeepAgent 完整骨架](../examples/deepagent/README.md) |
| 对接远端 Versatile 工作流 | [Versatile](versatile-agent.md) | [Versatile 完整骨架](../examples/versatile/README.md) + `remote_versatile_config.py`（新增或合并配置代码） |
| 增加 Tool | [Tools](tools.md) | `client_tool_outcome.py`（新增服务层回传模块） |
| 增加 Rail | [Rails](rails.md) | 按正文在 `agent/` 新增 Rail；不在协议层实现 |

## Add capabilities

| 任务 | How-to | 配套骨架 / 片段 |
| --- | --- | --- |
| 配置驱动装配 | [Config-driven](config-driven-agent.md) | `config-env.sh`（合并到部署启动脚本） |
| 暴露标准 A2A | [A2A](a2a.md) | [A2A 协议骨架](../examples/a2a/README.md) + YAML（合并）+ JSON（仅验收） |
| 兼容自定义 REST/SSE | [Custom REST](custom-rest.md) | [REST 协议骨架](../examples/rest/README.md) + Channel（替换/新增）+ JSON（仅验收） |
| 取消、中断与续接 | [Interrupt/Resume](interrupt-and-resume.md) | [Interactive 骨架](../examples/interactive/README.md) + 测试片段（新增） |
| Task、Session、Cache、上下文与长期记忆 | [State/Cache](state-and-cache.md) / [Middleware](middleware.md) | `state_task_store_memory.py`（新增测试档；生产需替换真实后端） |
| SkillHub | [SkillHub](skillhub.md) | 按 Provider/Installer 契约新增实现；配置合并到 `application.yml` |
| Bus | [Bus events](bus-events.md) | `bus_consumer.py`（新增 consumer） |
| 异构执行引擎 | [Framework adapter](framework-adapter.md) | translator（新增）+ fixture（仅测试） |
| 日志后端、OTel 与全链路审计 | [Observability](observability.md) | 合并 `otel` / `trajectory.link` 配置，按需注入共享装配件 |
| 多 Agent 托管 | [A2A](a2a.md) / [Lifecycle](lifecycle.md) | 声明实例、默认入口与共享资源；核对当前不支持的组合 |
| 出站认证与 TLS | [A2A](a2a.md) | 创建安全组件，注入远端 wiring，随生命周期关闭 |
| 工具权限与人工确认 | [Rails](rails.md) | 合并 `guardrail` 配置；需要审计落库时实现 Sink |

Core 能力按以下任务查阅，组件适用版本见 [兼容性说明](../compatibility.md)：

| 任务 | How-to | API 与扩展契约 |
| --- | --- | --- |
| 配置模型上下文、知识库与长期记忆 | [状态与记忆](state-and-cache.md) | [Core API](../api/agent-core-python.md) / [基础设施 SPI](../spi/infrastructure.md) |
| 接入文件、Shell、代码沙箱或 MCP | [Tools](tools.md) | [Core API](../api/agent-core-python.md) / [基础设施 SPI](../spi/infrastructure.md) |
| 声明式 DeepAgent、插件、团队与 Harness 后端 | [DeepAgent](deepagent.md) | [Core API](../api/agent-core-python.md) / [基础设施 SPI](../spi/infrastructure.md) |
| 评估答案、优化 Agent 与辅助开发 | [验证与评估](verification.md) | [Core API](../api/agent-core-python.md) / [基础设施 SPI](../spi/infrastructure.md) |

## Integrate and operate

| 任务 | How-to | 交付物 |
| --- | --- | --- |
| 从空环境安装并启动 | [Build environment](build-environment.md) / [Setup and run](setup-and-run.md) | 虚拟环境、宿主锁文件和启动记录 |
| 生命周期与资源释放 | [Lifecycle](lifecycle.md) | `lifecycle_hook.py`（新增钩子）+ 排水测试 |
| 部署与宿主接入 | [Deployment](deployment.md) | `deployment-checklist.yml`（作为部署记录，不进代码） |
| 分层验证和证据 | [Verification](verification.md) | `verification-evidence.yml`（作为验收记录） |
| 生产迁移 | [Production readiness](production-readiness.md) | 状态、并发、安全、观测、部署和升级结论 |

## How-to 与 SPI 的分工

How-to 讲“怎样完成任务”；SPI 页面讲“实现者必须承担什么”。涉及二开时先读 [SPI 二开 Quick Start](../quick-start/extend-openjiuwen.md)，再进入对应专项页面。`integrate-framework.md` 是执行引擎场景的专项实施指南，不是第四条通用路径。

## runtime 不承载的能力

| 能力 | 当前边界 |
| --- | --- |
| 沙箱 | Runtime 无统一沙箱配置；Core 的 SysOperation、沙箱配置与扩展入口见 [Tools](tools.md) |
| 认知 Rail | 通过 agent-core `AgentRail` 实现，不属于 runtime SPI |
| SubAgent 与跨会话记忆 | Core 的构造与使用见 [DeepAgent](deepagent.md) / [状态与记忆](state-and-cache.md)，Runtime 没有统一的独立托管接线 |
| 入站认证与公开路由 | 由宿主 Web/部署层承担；出站认证、TLS 与工具审计已有 Runtime 扩展 |
| 远端动态发现 | 配置枚举已保留，但当前实现会在选择 `dynamic` 时装配失败；稳定路径仍是静态端点清单 |

## See also

- [文档首页](../README.md)
- [Quick Start](../quick-start/overview.md)
- [API 总览](../api/overview.md)
- [SPI 二开总览](../spi/overview.md)
