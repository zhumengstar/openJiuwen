---
name: financial-analysis
description: 解析指定信贷案件近三年财务数据，评估收入质量、现金流匹配与周转效率；支持增长质量分析（growth_quality）与增值税申报口径交叉核对（tax_cross_check）。用于初始调查、收入真实性定向核实及财报更新类事件的增量核实。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "财务分析技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 财务分析技能

| 中文名称 | 财务分析技能     |
| ---- | ------------- |
| 英文名称 | financial-analysis |

解析本案近三年财务数据，评估收入质量、现金流匹配与周转效率，支持增长质量分析与增值税申报口径交叉核对。

## 基本功能

- 收入质量与利润含金量分析
- 现金流匹配度评估
- 应收/存货周转效率测算
- 增长质量分析（focus=growth_quality）
- 增值税申报口径交叉核对（focus=tax_cross_check）

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查收入增长质量核查；收入真实性定向核实；财报更新类事件的增量核实 |
| 不适用 | 非本案财务数据；审计底稿编制；税务申报代理 |
| 目标用户 | 对公信贷调查岗、风险经理（financial-analyst 子代理 持有） |
| 输入 | caseId、focus |
| 输出 | 结构化财务指标、置信度标注 等结构化结果 |

## 何时使用

用户提到：财务分析、收入质量、利润含金量、周转率、增值税、财报

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号，如 CS-2026-001 |
| `focus` | 否 | 分析焦点：growth_quality / tax_cross_check / debt_structure |

## 输出契约

| 输出 | 说明 |
|------|------|
| 结构化财务指标 | 营收、经营现金流、应收/存货周转、口径差异率等 |
| 置信度标注 | 按数据源标注结果置信度 |
| 证据入链 | 返回 evidenceId，source_tool=financial_analysis |
| 申报口径可计算性（tax_cross_check） | `fieldGlossary`（字段定义/单位/期间/用途）、`metrics`（本期差额与差异率可算；申报收入增速需上期同口径数，缺失时 `computable=false` 并给 reason；`vatNamedFieldChange` 明确 `notRevenueGrowth=true`）、`computability` |

> 申报口径约束：`vat_declared_*` 是增值税命名口径字段，其变动率不是
> 申报销售收入增速；未返回上期同口径申报销售收入时，只能引用本期
> 差额/差异率，并注明“申报收入自身增速无法计算、待补上期收入”。

## 步骤（Agent 执行指引）

1. 确认 caseId 与 focus（缺省按常规财务分析）
2. 调用 `financial_analysis(caseId, focus)` 获取指标
3. 结合 focus 形成判断（增长质量/口径差异/债务结构）；引用 evidenceId

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `financial_analysis` | 财务分析（financial-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/financial_analysis.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/financial_analysis.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/financial_analysis.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引；含 `financials` 与 `tax` 两个切片）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无（与 repayment_capacity、cashflow_analysis 共用同一财务口径）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
financial-analysis/
├── SKILL.md
├── scripts/
│   └── financial-analysis.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
