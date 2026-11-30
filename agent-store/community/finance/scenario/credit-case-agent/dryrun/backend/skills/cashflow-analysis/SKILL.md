---
name: cashflow-analysis
description: 调取指定案件对公账户流水，识别资金异动、回款账期变化与期末现金对短债的覆盖情况。用于现金流交叉验证、账户异动事件的增量核实与平台回款归集核查。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "现金流分析技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 现金流分析技能

| 中文名称 | 现金流分析技能     |
| ---- | ------------- |
| 英文名称 | cashflow-analysis |

调取本案对公账户流水，输出经营现金流趋势、大额异动明细、回款账期与归集率，并给出期末现金对短期债务的覆盖判断。

## 基本功能

- 经营现金流趋势与期末现金测算
- 大额资金异动明细识别（金额、对手方、时间）
- 回款账期与平台回款归集率核查
- 期末现金对短期债务的覆盖判断

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查现金流交叉验证；账户异动（transaction_anomaly）事件核实；回款账期或归集率变化的定向核实 |
| 不适用 | 非本案账户数据；外部账户抓取；跨案资金横向对比（跨案参考由 memory-recall 提供） |
| 目标用户 | 对公信贷调查岗、风险经理（transaction-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 经营现金流趋势、大额异动明细 等结构化结果 |

## 何时使用

用户提到：现金流、对公流水、资金异动、回款账期、归集率、账户异动

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号，如 CS-2026-001 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 经营现金流趋势 | 分周期现金流走势与期末现金余额 |
| 大额异动明细 | 金额、对手方、发生时间与摘要 |
| 回款账期与归集率 | 账期变化与平台回款归集率 |
| 证据入链 | 返回 evidenceId，source_tool=cashflow_analysis |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号，不接受跨案或猜测值
2. 调用 `cashflow_analysis(caseId)` 获取结构化结果
3. 将现金流与营收增长交叉比对，异动明细逐条核对；引用返回的 evidenceId 作为结论依据

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `cashflow_analysis` | 现金流分析（transaction-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/cashflow_analysis.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/cashflow_analysis.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/cashflow_analysis.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引；含 `accountFlow` 与 `fieldVisits` 两个切片）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无（常与 financial-analysis 交叉验证营收与现金流匹配）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
cashflow-analysis/
├── SKILL.md
├── scripts/
│   └── cashflow-analysis.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
