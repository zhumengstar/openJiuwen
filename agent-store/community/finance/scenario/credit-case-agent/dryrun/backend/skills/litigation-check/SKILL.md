---
name: litigation-check
description: 查询指定案件的司法涉诉记录：案号、诉讼角色、标的金额与案件状态。用于初始调查涉诉基线、新增诉讼事件的增量核实与交叉违约预警。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "涉诉核查技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 涉诉核查技能

| 中文名称 | 涉诉核查技能     |
| ---- | ------------- |
| 英文名称 | litigation-check |

查询本案司法涉诉记录，输出未结诉讼清单、标的占授信比例与账户冻结核实结果。

## 基本功能

- 未结诉讼清单（案号、角色、标的、状态）
- 标的金额占授信比例测算
- 新增诉讼与账户冻结核实
- 交叉违约预警依据

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查涉诉基线；新增诉讼（lawsuit）事件的增量核实 |
| 不适用 | 非本案主体；裁判文书法律意见；执行进展代办 |
| 目标用户 | 对公信贷调查岗、风险经理（legal-policy-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 未结诉讼清单、标的占比 等结构化结果 |

## 何时使用

用户提到：涉诉、诉讼、案号、被执行人、冻结、交叉违约

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 未结诉讼清单 | 案号、诉讼角色、标的金额、案件状态 |
| 标的占比 | 标的金额占授信比例 |
| 证据入链 | 返回 evidenceId，source_tool=litigation_check |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `litigation_check(caseId)` 获取涉诉清单
3. 计算标的占授信比例，判断交叉违约风险；引用 evidenceId

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `litigation_check` | 涉诉核查（legal-policy-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/litigation_check.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/litigation_check.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/litigation_check.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引，键 `court`）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支；无命中时落"核查已执行无命中"证据）。

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
litigation-check/
├── SKILL.md
├── scripts/
│   └── litigation-check.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
