# IntentAgent Builder 文档

第一次使用本工具时，请先阅读项目根目录的 [README](../README.md)。本目录按架构、
使用、部署、验收和发布五类内容组织文档。

![IntentAgent Builder 架构概览](./assets/intentagent-builder-architecture.png)

## 架构设计

| 层级 | 模块 | 文档 |
| --- | --- | --- |
| L0 | IntentAgent Builder | [总体架构](./architecture/L0-architecture.md) |
| L1 | Intent Ingestion Agent | [L1 架构](./architecture/intent-ingestion/L1-architecture.md) |
| L2 | Intent Ingestion Agent | [L2 架构](./architecture/intent-ingestion/L2-architecture.md) |
| L1 | Data Factory Agent | [L1 架构](./architecture/data-factory-agent/L1-architecture.md) |
| L2 | Data Factory Agent | [L2 架构](./architecture/data-factory-agent/L2-architecture.md) |
| L1 | Intent Agent Developer | [L1 架构](./architecture/intent-agent-developer/L1-architecture.md) |
| L2 | Intent Agent Developer | [L2 架构](./architecture/intent-agent-developer/L2-architecture.md) |
| 专项 | Vector Similarity Router | [Router 架构](./architecture/intent-agent-developer/vector-similarity-router.md) |
| L1 | Intent Agent Orchestrator | [L1 架构](./architecture/intent-agent-orchestrator/L1-architecture.md) |
| L1 | Evaluation Agent | [L1 架构](./architecture/evaluation-agent/L1-architecture.md) |
| L1 | WebUI | [L1 架构](./architecture/webui/L1-architecture.md) |
| L2 | WebUI | [L2 架构](./architecture/webui/L2-architecture.md) |

## 使用指南

| 模块 | 指南 | 状态 |
| --- | --- | --- |
| Intent Ingestion Agent | [使用指南](./guides/intent-ingestion-usage.md) | 已完成 |
| Data Factory Agent | [使用指南](./guides/data-factory-usage.md) | 已完成 |
| Intent Agent Developer | [使用指南](./guides/intent-agent-developer-usage.md) | 已完成 |
| Orchestrator、Evaluation 与 WebUI | [0.1.1 部署与模块入口](./deployment/README.md) | 已完成 |

## 部署与运行

[部署说明](./deployment/README.md)记录 `0.1.1` 的六模块安装、进程入口、持久化边界和
已知限制，并区分源码调用、独立进程、openJiuwen Runtime、A2A 与 WebUI 能力。

## 测试与验收

| 模块 | 报告 | 状态 |
| --- | --- | --- |
| Intent Ingestion Agent | [0.1.0 测试验收报告](./releases/0.1.0/reports/intent-ingestion-acceptance.md) | 已完成 |
| Data Factory Agent | [0.1.0 测试验收报告](./releases/0.1.0/reports/data-factory-acceptance.md) | 已完成 |
| Intent Agent Developer | [使用指南：验证结果](./guides/intent-agent-developer-usage.md#9-验证结果) | 已完成 |
| 六模块发布边界与质量门禁 | [0.1.1 发布检查清单](./releases/0.1.1/checklist.md) | CI/CD 已通过，待打标签 |
| `0.1.1` 发布验证 | [发布验证报告](./releases/0.1.1/reports/release-validation.md) | CI/CD 已通过，待打标签 |

## 版本与发布

- [0.1.0 Release Archive](./releases/0.1.0/README.md)：记录实际交付内容、验证状态、
  已知限制、发布事实和架构快照；
- [0.1.0 发布自检清单](./releases/0.1.0/checklist.md)：逐项记录范围、制品、
  测试、文档、安全、部署和发布决策；
- [0.1.1 Release Notes](./releases/0.1.1/README.md)：记录本次六模块交付、能力边界、
  发布验收摘要和已知限制；
- [0.1.1 发布检查清单](./releases/0.1.1/checklist.md)：记录 CI/CD 通过后待标签的发布事实；
- [0.1.1 发布报告](./releases/0.1.1/reports/README.md)：汇总公开验证结论和标签前待办；
- [Finance Builder Release Notes](../../RELEASE_NOTES.md)：记录对外发布版本、能力边界、
  风险例外和正式标签前提。
