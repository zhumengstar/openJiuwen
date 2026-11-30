# Scheduling Agent Builder 文档

本目录保存 `v0.1.0` 的架构、契约和产品背景文档。安装、最小请求和实际发布边界以
项目根目录的 [README](../README.md) 与 [0.1.0 Release Scope](./releases/0.1.0/README.md)
为准。

## 已发布 Builder 能力

| 主题 | 文档 |
| --- | --- |
| 总体边界 | [L0 架构](./architecture/L0-architecture.md) |
| 构建开发 | [Scheduling Agent Developer L1](./architecture/scheduling-agent-developer/L1-architecture.md) |
| 构建编排 | [Scheduling Agent Orchestrator L1](./architecture/scheduling-agent-orchestrator/L1-architecture.md) |
| Agent 协议 | [Orchestrator / Developer A2A Wire Contract](./architecture/scheduling-agent-orchestrator/orchestrator-developer-a2a-contract.md) |
| 评测接口 | [Evaluation L1](./architecture/evaluation/L1-architecture.md) |
| 本地 WebUI | [WebUI L1](./architecture/webui/L1-architecture.md) |

## 部署方受控依赖的参考设计

以下文档记录与公开 Builder 对接的设计背景和接口。它们**不表示**相应服务或组件随
`v0.1.0` 分发；Built-in Solution、JiuwenSwarm、Knowledge Service、Schedule IT System、
Collaboration Gateway、身份模拟服务和数据集仍由部署方在受控环境中管理。

| 类别 | 文档 |
| --- | --- |
| Built-in Solution | [Solution L1](./architecture/scheduling-agent-solution/L1-architecture.md) / [Solution L2](./architecture/scheduling-agent-solution/L2-architecture.md) |
| Solution 对接契约 | [Knowledge Interface](./architecture/scheduling-agent-solution/knowledge-interface-contract.md) / [Standard Schedule Tool](./architecture/scheduling-agent-solution/standard-schedule-tool-contract.md) / [Tool Identity Context](./architecture/scheduling-agent-solution/tool-identity-context-contract.md) |
| 可观测性 | [Evaluation Observability L2](./architecture/scheduling-agent-solution/observability-L2-design.md) |
| 协作设计 | [Collaboration Gateway](./architecture/agent-collaboration/agent-collaboration-gateway-design.md) / [JiuwenSwarm Refactoring](./architecture/agent-collaboration/jiuwenswarm-collaboration-refactoring.md) / [Discussion Room UI](./architecture/agent-collaboration/jiuwenswarm-discussion-room-ui-design.md) / [Discussion Room Improvement Plan](./architecture/agent-collaboration/scheduling-discussion-room-development-improvement-plan-v0.1.md) |

## 产品背景

产品概念和定义用于说明方向与术语，不替代 `v0.1.0` 的实际交付承诺。

- [产品体系构想](./product/product-concept-v0.1.md)
- [Scheduling Agent Builder 产品构想](./product/scheduling-agent-builder-product-concept-v0.1.md)
- [Scheduling Agent Builder 产品定义](./product/scheduling-agent-builder-product-definition-v0.1.md)
- [Scheduling Agent 产品构想](./product/scheduling-agent-product-concept-v0.1.md)
- [Scheduling Agent 产品定义](./product/scheduling-agent-product-definition-v0.1.md)
