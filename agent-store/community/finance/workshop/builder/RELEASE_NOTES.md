# Finance Builder Release Notes

本文件是 `community/finance/workshop/builder/` 对外发布的唯一汇总入口；架构、使用方式和测试细节仍
分别保留在各 Builder 的 `README.md`、`docs/` 与测试代码中。

## 2026-10-28 — 银行外呼概念机候选

- `openjiuwen-finance-dialogue-management-builder` 0.1.0：审核话术治理、对话决策、中断、时延降级、仿真工作台和回放评测；详见 [资产说明](./dialogue-management-builder/README.md)。
- `openjiuwen-finance-builder-base` 0.1.1：修复 EvaluationEngine 评测方法调用参数，兼容原有调用方式；外呼依赖该修复版本。
- 外呼只使用合成数据；以最终 CI/CD 门禁和正式标签为准，当前不是正式发布。外呼使用 openJiuwen 0.1.19.post3，与 Intent 和 Scheduling 的 0.1.16 应分环境使用。

## 2026-09-01 — 联合发布待打标签

> 状态：内部 CI/CD 仓库（链接不入库）的质量、安全和许可证门禁已通过。
> 当前提交已具备创建正式标签的条件；标签创建前，本次发布仍不是已发布版本。

| 分发包 | 版本 | 发布定位 |
| --- | --- | --- |
| `openjiuwen-finance-builder-base` | `0.1.0` | Intent 与 Scheduling 共用的稳定公共契约、工作区、数据工厂与评测基础能力 |
| `openjiuwen-finance-intent-agent-builder` | `0.1.1` | 单标签、闭集 Intent 分类的构建、评测与 WebUI 闭环 |
| `openjiuwen-finance-scheduling-agent-builder` | `0.1.0` | 最小可组合的 Scheduling Builder Python 包 |

### Intent Agent Builder 0.1.1

- 提供 Intent Ingestion、Data Factory、Intent Agent Developer、Orchestrator、Evaluation
  和 WebUI 的协同构建流程；
- 只承诺单标签、闭集 Intent 分类；OOD / `NO_MATCH`、多机 Workspace Service、跨机器
  会话数据面与知识准备管理不在本次范围；
- Evaluation 在 A2A RPC 不支持时可降级调用已预留的 AgentApp 通道；
- 本地已完成制品构建、关键 E2E、最小范围、差异格式及高置信凭据特征检查。目标仓库
  CI/CD 负责最终全量回归和供应链检查。

### Scheduling Agent Builder 0.1.0

- 仅发布 `src/scheduling_agent_builder`、必要的 `openjiuwen-finance-builder-base`、脱敏请求示例和
  发布/使用文档；
- 不发布内置 Scheduling Agent Solution、JiuwenSwarm、外部系统适配、数据集、测试夹具、
  运行日志、受控评测材料或组织专属配置。

### 已知临时风险

Maintainer 已接受本次联合发布依赖扫描发现的 13 项漏洞，涉及
`aiomysql==0.2.0`、`fastmcp==2.14.7`、`starlette==0.46.2` 与
`diskcache==5.6.3`。该接受只适用于本文件列出的三个版本，不代表漏洞已修复；任一后续
发布、依赖升级、公开部署或能力扩大前，必须重新完成漏洞评估和兼容性验证。

Intent Builder 不得在此例外下启用 MCP OAuth Proxy、OpenAPI Provider，或接收用户可控的
MCP/OpenAPI 端点及配置。详见其
[0.1.1 发布检查清单](./intent-agent-builder/docs/releases/0.1.1/checklist.md)。

### 剩余发布动作

1. 在最终发布提交上复核包版本、制品名、校验和与本文件一致；
2. 创建并推送 `finance-intent-agent-builder-v0.1.1` 与
   `finance-scheduling-agent-builder-v0.1.0` 注释标签。
3. 将标签目标提交、制品校验和和发布时间回填到对应 Release Manifest。
