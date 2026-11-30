---
name: related-party
description: 核查指定案件的关联交易：关联往来余额、对外担保、互保圈与上下游图谱，识别资金体外占用与关联传染风险。用于初始调查关联维度评估与账户异动事件的增量核实。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "关联交易核查技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 关联交易核查技能

| 中文名称 | 关联交易核查技能     |
| ---- | ------------- |
| 英文名称 | related-party |

核查本案关联往来余额、对外担保、互保圈与上下游结构，识别资金体外占用与关联传染风险。

## 基本功能

- 关联往来余额核查
- 关联销售/采购占比测算
- 对外担保与互保圈结构
- 上下游图谱与资金体外占用识别

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查关联维度评估；账户异动事件下的资金流向与关联占用核查 |
| 不适用 | 非本案关联方；工商股权穿透查询（本技能只读已入链资料） |
| 目标用户 | 对公信贷调查岗、风险经理（collateral-related-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 关联往来余额、关联销售/采购占比 等结构化结果 |

## 何时使用

用户提到：关联交易、关联方、互保、对外担保、资金占用、传染风险

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 关联往来余额 | 关联方往来明细 |
| 关联销售/采购占比 | 占营收或采购比例 |
| 担保与互保圈 | 对外担保余额与互保结构 |
| 证据入链 | 返回 evidenceId，source_tool=related_party |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `related_party(caseId)` 获取关联交易数据
3. 识别异常资金体外占用与互保传染路径；引用 evidenceId

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `related_party` | 关联交易核查（collateral-related-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/related_party.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/related_party.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/related_party.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引，键 `relatedParty`）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无（与 collateral-check 共同支撑担保维度）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
related-party/
├── SKILL.md
├── scripts/
│   └── related-party.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
