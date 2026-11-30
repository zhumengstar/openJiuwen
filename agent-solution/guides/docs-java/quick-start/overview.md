---
title: Java Quick Start 总览
description: 按新建 Agent、已有 Agent 服务化和 SPI 二开三种目标完成从选型到可验证交付的最短路径
audience: both
---

# Java Quick Start 总览

Quick Start 解决第一次成功，也给出成功之后的统一验证方法。不要先通读全部架构和 API：先确认构建依赖，复制一个可运行骨架，再按任务补能力。

## 先选择路径

| 当前状态 | 入口 | 主要步骤 | 你要验证的结果 |
| --- | --- | --- | --- |
| 还没有 Agent | [开发新 Agent](build-first-agent.md) | 需求 → Agent 类型 → 示例 → `agent/` → `service/` → runtime → wire | 语义测试、装配测试、`/health` 和 `/v1/query` 通过 |
| 已有经过语义验证的 core Agent | [已有 Agent 服务化](publish-agent-service.md) | 现有语义 → Handler/adapter → A2A 或 REST → 生命周期/状态 → 部署 | 目标协议、恢复、重启和部署验收通过 |
| 默认 API 或配置确实不能满足 | [SPI 二次开发](extend-openjiuwen.md) | 确认缺口 → 选择扩展接口 → 实现契约 → 注册 → 契约测试 → wire/升级复测 | 契约测试和真实 wire 测试通过 |

把 AgentScope 或自研引擎接入 runtime 属于 SPI 路径中的“执行引擎”分支，继续看
[异构框架接入](integrate-framework.md)。基于 `agent-core-java` 的 `ReActAgent`、`WorkflowAgent` 和
`DeepAgent` 直接使用 runtime 提供的 Handler，不要实现新的 `AgentHandler`。

## 五段 Golden Path

三条路径共享同一条开发流程：

1. **选对路径**：先看 [Agent 类型选型](../how-to/agent-development-path.md)，判断使用 ReAct、Workflow、DeepAgent、Versatile/异构引擎，还是只叠加一项能力。
2. **找到骨架**：从 [独立最小工程](../examples/minimal-agent-service/) 或 [完整示例](../examples/overview.md) 开始，只修改 README 标出的文件。
3. **遵守契约**：核对 [API](../api/overview.md)、[SPI](../spi/overview.md) 和 [工程分层红线](../conventions/project-conventions.md)，只 import 公开类型。
4. **跑通验证**：按 `unit → assembly → contract → wire → deploy` 逐层验证。没有自定义 SPI 时可以跳过 contract 层，但不能跳过 wire。
5. **留下证据**：记录依赖来源、测试命令与结果、wire 请求/响应要点、未验证环境边界和升级复测范围。

```text
compatibility
  → choose path
  → copy baseline
  → API/SPI boundary
  → unit
  → assembly
  → contract（有二开时）
  → wire
  → deploy
  → evidence
```

## 验证分层

每一层验证回答不同问题，不能用上一层的通过结果替代下一层：

| 阶段 | 主要回答的问题 | 典型证据 |
| --- | --- | --- |
| Unit | Agent 语义、Tool 和业务规则本身是否正确？ | Agent / Tool 单元测试 |
| Assembly | Spring Bean、Handler、Runner 和配置是否正确接线？ | Context 启动、装配测试 |
| Contract | 自定义 SPI 是否遵守输入输出、并发、取消、错误和资源释放契约？ | 正常、异常、并发、超时、取消、重启测试 |
| Wire | 真实 REST、A2A 或 SSE 协议是否按预期工作？ | 实际请求、响应、流式事件和错误结果 |
| Deploy | 部署后的健康、就绪、停止、重启和多副本边界是否成立？ | 部署环境检查和恢复记录 |
| Upgrade rerun | 升级依赖后上述契约是否仍然成立？ | 版本记录及重新执行的测试范围 |

统一顺序为 unit → assembly → contract（有 SPI 时）→ wire → deploy → upgrade rerun。没有自定义 SPI 时可以没有 Contract Test，但不能因为 Unit 或 Assembly 通过就宣称 Wire 已通过。

## 完成证据

交付记录至少包含：

| 证据 | 最低要求 |
| --- | --- |
| 依赖来源 | Java、Spring Boot 及 `agent-solution` 发布 POM |
| 构建 | `mvn test` 与 `mvn package` 的结果 |
| 测试 | 语义单测、Spring 装配测试；有 SPI 时附契约矩阵 |
| Wire | 实际 REST/A2A 请求、HTTP/Task 状态、流式/错误/恢复结果 |
| 部署 | 健康、就绪、停止、重启、多副本或明确的单副本边界 |
| 边界 | 外部依赖、凭据、未验证项、版本升级后的重跑范围 |

生产迁移检查见 [生产就绪](../how-to/production-readiness.md)。

## 后续入口

- [按开发旅程查 How-to](../how-to/overview.md)
- [API 总览](../api/overview.md)
- [SPI 二开总览](../spi/overview.md)
- [完整示例与最小工程](../examples/overview.md)
