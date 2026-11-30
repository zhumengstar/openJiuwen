---
name: collateral-check
description: 核查指定案件的抵押/质押物：评估价值、权证状态、抵押率与重复抵押情况。用于初始调查担保覆盖评估与担保人下调事件的增量核实。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "押品核查技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 押品核查技能

| 中文名称 | 押品核查技能     |
| ---- | ------------- |
| 英文名称 | collateral-check |

核查本案押品清单、评估价值、抵押率与权证状态，识别重复抵押，用于担保覆盖评估。

## 基本功能

- 押品清单与评估价值核对
- 抵押率测算
- 权证与登记状态检查
- 重复抵押提示

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查担保覆盖基线；担保人下调（guarantor_downgrade）事件后的担保覆盖重估 |
| 不适用 | 非本案押品；押品现场勘查或外部估值（本技能只读已入链资料） |
| 目标用户 | 对公信贷调查岗、风险经理（collateral-related-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 押品清单、评估值与抵押率 等结构化结果 |

## 何时使用

用户提到：押品、抵押、质押、担保覆盖、抵押率、权证、重复抵押

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 押品清单 | 押品名称、类型与权属 |
| 评估值与抵押率 | 评估价值、抵押率测算结果 |
| 权证/登记状态 | 权证有效性与登记情况 |
| 重复抵押提示 | 是否与其他债权重复设押 |
| 证据入链 | 返回 evidenceId，source_tool=collateral_check |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `collateral_check(caseId)` 获取押品与权证信息
3. 核对抵押率与权证有效性，识别重复抵押；引用 evidenceId 支撑结论

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `collateral_check` | 押品核查（collateral-related-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/collateral_check.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/collateral_check.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/collateral_check.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引，键 `collateral`）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无（与 related-party 共同支撑担保与关联维度）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
collateral-check/
├── SKILL.md
├── scripts/
│   └── collateral-check.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
