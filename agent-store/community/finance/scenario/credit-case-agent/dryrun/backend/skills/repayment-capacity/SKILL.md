---
name: repayment-capacity
description: 测算指定案件的偿债能力：EBITDA、利息保障倍数、现金短债比与下一期还款覆盖缺口。用于初始调查的偿债维度评估、环保/停产类事件后的缺口重估。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "偿债能力测算技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 偿债能力测算技能

| 中文名称 | 偿债能力测算技能     |
| ---- | ------------- |
| 英文名称 | repayment-capacity |

测算本案 EBITDA、利息保障倍数、现金短债比与下一期还款覆盖缺口。

## 基本功能

- EBITDA 与利息保障倍数
- 现金短债比
- 下一期还款覆盖缺口测算
- 事件冲击后的缺口重估

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查偿债维度评估；停产、处罚、担保人下调等事件后的还款缺口重估 |
| 不适用 | 非本案财务数据；偿债方案设计或展期决策 |
| 目标用户 | 对公信贷调查岗、风险经理（financial-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 偿债指标、还款覆盖 等结构化结果 |

## 何时使用

用户提到：偿债能力、EBITDA、利息保障倍数、现金短债比、还款缺口

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 偿债指标 | EBITDA、利息保障倍数、现金短债比 |
| 还款覆盖 | 下一期还款覆盖测算与缺口 |
| 证据入链 | 返回 evidenceId，source_tool=repayment_capacity |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `repayment_capacity(caseId)` 获取测算结果
3. 结合事件冲击重估缺口，判断偿债风险等级影响；引用 evidenceId

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `repayment_capacity` | 偿债能力测算（financial-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/repayment_capacity.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/repayment_capacity.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/repayment_capacity.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引，键 `repayment`）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无（与 financial-analysis 共用财务口径）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
repayment-capacity/
├── SKILL.md
├── scripts/
│   └── repayment-capacity.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
