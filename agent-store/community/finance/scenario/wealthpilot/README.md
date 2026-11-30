# wealthpilot — 财富客户经理助手

| 中文名称 | 财富客户经理助手 |
| ---- | ------------ |
| 英文名称 | wealthpilot |

> ⚠️ **合规声明**：本资产仅用于教学/演示，**不携带任何模拟/样例业务数据**（不含客户 PII、人名、机构名称、真实网关地址）。运行前请按 [`workshop/mcp/wealth-mcp/README.md`](../../workshop/mcp/wealth-mcp/README.md)「数据模板」生成空白 Excel 并自行填入**已脱敏**数据。

面向银行零售财富管理场景的客户经理智能助手：以 Java 17 / Spring Boot 3.2 + openJiuwen `agent-core-java`（ReActAgent）为核心，编排财富数据 MCP（客户/产品共 9 个工具，真源 `community/finance/workshop/mcp/wealth-mcp/`，运行时由 start-mcp.sh 直接启动）与 workshop 技能（`community/finance/workshop/skills/wealthpilot/`，运行时直接加载），提供客户 360 画像、产品检索与推荐、到期提醒、资产配置诊断、营销文案初稿与客户初印象生成。

## 基本功能

- 客户 360：客户搜索、客户摘要、资产/持仓/到期洞察（MCP 工具透传，契约与 node v2.1.0 逐字段对齐）
- 产品检索：按关键词 / 类型 / 风险等级搜索产品与基金（含基金详情、净值历史）
- 智能对话：DeepAgent task-loop SSE 流式对话，`CustomerConsistencyRail` 保证客户编号一致性、`ToolTrackingRail` 记录工具调用
- 客户初印象：首屏 SSE 流式生成 200 字内初印象总结
- 管理页：MCP 服务 / 模型 / 技能热配置管理（连通性测试、技能导入导出 zip）
- 数据面：Python `wealth-mcp`（:3101/:3102），`rest` / `excel` / `modules` / `bank-api` 四种数据源一个环境变量切换

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 银行客户经理、财富顾问 |
| 典型触发 | 客户到访、产品到期提醒、资产异动，需快速了解客户并准备营销话题 |
| 金融子域 | 零售银行 / 财富管理 |
| 输入 | 客户经理自然语言提问；Excel 数据（空白模板经 `scripts/make_templates.py` 生成后自行填写） |
| 输出 | 客户 360 摘要、产品推荐清单、营销文案初稿、流式对话回复 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | WealthPilot Java 工程完整实现（后端 + 前端 `frontend/` 源码；技能/数据面经 `skills/`、`mcp/` 引用声明指向 workshop 真源）；含 `agent/README.md`、`agent/metadata.json` |
| `dryrun/` | 空 | 完整可运行实现已并入 `agent/`（`start-mcp.sh` + `start-backend.sh` 即端到端） |
| `skills/` | 有内容 | 6 个 `*.ref.yaml` 引用声明，指向 workshop 技能组合包（本目录不维护副本） |
| `mcp/` | 有内容 | `wealth-mcp.ref.yaml` 引用声明，指向 workshop MCP 资产（Python 数据面，本目录不维护副本） |
| `tools/` | 空 | — |
| `dataset/` | 空 | 不携带业务数据；空白 Excel 模板经 `workshop/mcp/wealth-mcp/scripts/make_templates.py` 生成 |
| `model/` | 空 | 模型经管理页 / 环境变量热配置，无内置模型资产 |
| `doc/` | 空 | — |
| `testcase/` | 有内容 | UT（JUnit，随 Maven 模块）+ E2E（启动脚本 + curl 探针 + 前端冒烟） |

## workshop 引用

- skill: `community/finance/workshop/skills/wealthpilot/`（组合包，6 个子 Skill；引用声明见 `skills/*.ref.yaml`）
- mcp: `community/finance/workshop/mcp/wealth-mcp/`（财富数据协议服务；引用声明见 `mcp/wealth-mcp.ref.yaml`）
- tool: 无

## 如何运行

优先查看 [`agent/README.md`](agent/README.md)（快速启动三步：`make_templates.py` 生成数据模板 → `start-mcp.sh` → `start-backend.sh`）。
