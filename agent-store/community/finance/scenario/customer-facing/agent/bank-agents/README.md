# bank-agents

面向银行面客场景的openjiuwen Agent 集合，覆盖工作流智能体、DeepAgent、MOA 基座、AgentScope 接入，以及配套公共模块与前端调试界面。各子项目相互独立，均可单独构建运行。

## 项目一览

| 目录 | 简介 | 文档 |
| --- | --- | --- |
| `workflow-agent-finance-v1` | 基于 openjiuwen agent-runtime 的多工作流金融智能体：转账 / 理财 / 余额查询三个确定性工作流，按意图路由，缺失字段多轮追问，A2A + SSE 输出 | [README](./workflow-agent-finance-v1/README.md) |
| `deepagent-agent-risk-review` | 基于 DeepAgent 的银行对公客户经营流水复核助手：Skill 触发 + Java 工具 `cashflow_review` 读取本地样例流水，仅陈述事实、不做下滑判定 | [README](./deepagent-agent-risk-review/README.md) |
| `agentscope-hotel` | 用 AgentScope 编写的差旅酒店规划 Agent，经 openjiuwen runtime 的 AgentScope Adapter 纳管，对外暴露 A2A；演示查询工具与「预订需用户确认」的中断透传 | [README](./agentscope-hotel/README.md) |
| `bank-common` | 公共模块 `bank-demo-common`：统一模型配置（`BankDemoProperties`）、公共工具与 Rail 等，供各 Agent 模块复用（暂无独立 README） | — |

## 说明

- 父 POM（`pom.xml`）当前聚合 `bank-common` 与 `workflow-agent-finance-v1`；其余子项目按各自 README 单独构建运行。
- 示例中的客户号、卡号、姓名、地址等均为虚构演示数据，不含真实业务信息。
