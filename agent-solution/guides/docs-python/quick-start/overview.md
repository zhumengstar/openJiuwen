---
title: Python Quick Start 总览
description: 按新建 Agent、已有 Agent 服务化和 SPI 二开三种目标完成从选型到可验证交付的最短路径
audience: both
---

# Python Quick Start 总览

Quick Start 解决第一次成功，也给出成功之后的统一完成标准。不要先通读全部架构和 API：先锁定兼容版本，复制一个可运行基线，再按任务补能力。

## 先选择路径

| 当前状态 | 进入路径 | 主线 | 完成判据 |
| --- | --- | --- | --- |
| 还没有 Agent | [开发新 Agent](build-first-agent.md) | 需求 → Agent 类型 → example → `agent/` → `service/` → runtime → wire | 语义测试、装配测试、Card 和真实请求通过 |
| 已有经过语义验证的 agent-core Agent | [已有 Agent 服务化](publish-agent-service.md) | 现有语义 → Handler/adapter → A2A 或 REST → lifecycle/state → deploy | 目标协议、恢复、重启和部署验收通过 |
| 默认 API 或配置确实不能满足 | [SPI 二次开发](extend-openjiuwen.md) | 确认缺口 → 选择扩展缝 → 契约实现 → 注入 → contract test → wire/upgrade | 契约矩阵和真实 wire 测试通过 |

把 AgentScope 或自研执行引擎接入 runtime 属于 SPI 路径中的“执行引擎”分支，继续看[异构框架接入专项实施指南](integrate-framework.md)。基于 `openjiuwen` agent-core 的 ReAct、Workflow 和 DeepAgent 直接使用通用 `AgentCoreHandler`。

## 五段 Golden Path

三条路径共享同一条开发者旅程：

1. **选对路径**：先看 [Agent 开发路径](../how-to/agent-development-path.md)，判断使用 ReAct、Workflow、DeepAgent、Versatile/异构引擎，还是只叠加一项能力。
2. **找到骨架**：从[独立最小工程](../examples/minimal-agent-service/)或[完整示例](../examples/overview.md)开始，只修改 README 标出的文件。
3. **遵守契约**：核对 [API](../api/overview.md)、[SPI](../spi/overview.md) 和[工程分层红线](../conventions/project-conventions.md)，只 import 公开支持的类型。
4. **跑通验证**：按 `unit/semantic → assembly → contract → wire → deploy → upgrade rerun` 逐层验证。没有自定义 SPI 时可以跳过 contract 层，但不能跳过 wire。
5. **留下证据**：记录依赖版本、测试命令与结果、wire 请求/响应要点、未验证环境边界和升级复测范围。

```text
compatibility
  → choose path
  → copy baseline
  → API/SPI boundary
  → unit/semantic
  → assembly
  → contract（有二开时）
  → wire
  → deploy
  → upgrade rerun
  → evidence
```

## 验证分层

每一层验证回答不同问题，不能用上一层的通过结果替代下一层：

| 阶段 | 证明什么 | 最低证据 |
| --- | --- | --- |
| Unit / Semantic | Tool、Rail、Agent 或 Workflow 语义是否正确 | 纯函数、构造和业务边界测试 |
| Assembly | import 闭包、资源登记、Handler、配置和组合根是否正确接线 | 示例 pytest、应用构造与 Card 断言 |
| Contract | 自定义 SPI 是否遵守输入输出、并发、取消、错误和资源释放契约 | 正常、异常、并发、超时、取消、重启、幂等测试 |
| Wire | 真实 A2A、REST 或 SSE 字节和状态序列是否符合预期 | 实际请求、响应、事件顺序和错误信封 |
| Deploy | 真进程、真 socket、就绪、排水、重启和多副本边界是否成立 | 部署检查、恢复记录和外部依赖结论 |
| Upgrade rerun | 升级后上述契约是否仍然成立 | 版本记录与重新执行的测试范围 |

统一顺序为 `unit/semantic → assembly → contract（有 SPI 时）→ wire → deploy → upgrade rerun`。没有自定义 SPI 时可以跳过 Contract Test，但不能用 Unit 或 Assembly 通过代替 Wire 通过。
## 完成证据

| 证据 | 最低要求 |
| --- | --- |
| 版本 | Python、agent-core、runtime commit、A2A SDK 和宿主锁文件 |
| 构建 | 环境创建、安装和最小工程测试结果 |
| 测试 | 语义单测、装配测试；有 SPI 时附契约矩阵 |
| Wire | 实际 REST/A2A 请求、HTTP/Task 状态、SSE/错误/恢复结果 |
| 部署 | 健康、就绪、排水、重启、多副本或明确的单副本边界 |
| 边界 | 外部依赖、凭据、未验证项、版本升级后的重跑范围 |

生产迁移检查见[生产就绪](../how-to/production-readiness.md)，可复制的证据结构见[验证指南](../how-to/verification.md)。

## 后续入口

- [按开发旅程查 How-to](../how-to/overview.md)
- [API 总览](../api/overview.md)
- [SPI 二开总览](../spi/overview.md)
- [完整示例与最小工程](../examples/overview.md)
