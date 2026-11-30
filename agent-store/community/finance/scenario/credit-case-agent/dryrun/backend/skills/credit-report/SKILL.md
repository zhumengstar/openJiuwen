---
name: credit-report
description: 调取指定案件的人行征信报告：主体评级、逾期记录、对外担保与账户冻结信息。用于初始调查征信维度基线、涉诉与担保人下调事件的增量核实。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "征信报告技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 征信报告技能

| 中文名称 | 征信报告技能     |
| ---- | ------------- |
| 英文名称 | credit-report |

调取本案人行征信报告，输出主体评级、24 个月逾期记录、对外担保与账户冻结状态。

## 基本功能

- 主体评级与信用记录
- 24 个月逾期记录
- 对外担保余额
- 账户冻结状态

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查征信维度基线；涉诉（lawsuit）与担保人下调事件后的增量核实 |
| 不适用 | 非本案主体；未经授权的外部征信查询 |
| 目标用户 | 对公信贷调查岗、风险经理（transaction-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 主体评级、逾期记录 等结构化结果 |

## 何时使用

用户提到：征信、评级、逾期、对外担保、账户冻结

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 主体评级 | 评级结果与变动 |
| 逾期记录 | 24 个月逾期明细 |
| 对外担保 | 对外担保余额与对象 |
| 账户冻结 | 冻结状态与范围 |
| 证据入链 | 返回 evidenceId，source_tool=credit_report |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `credit_report(caseId)` 获取征信结果
3. 核对逾期、担保与冻结变化，判断对偿债与担保维度的影响；引用 evidenceId

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `credit_report` | 征信报告（transaction-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/credit_report.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/credit_report.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/credit_report.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引，键 `creditReport`）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
credit-report/
├── SKILL.md
├── scripts/
│   └── credit-report.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
