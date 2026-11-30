---
name: memory-recall
description: 召回本案语义记忆（已验证事实、已证伪假设）与跨案参考线索；跨案条目带 caseId 标记，仅作参考不作本案事实。每次调查开始前调用。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "记忆召回技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 记忆召回技能

| 中文名称 | 记忆召回技能     |
| ---- | ------------- |
| 英文名称 | memory-recall |

召回本案语义记忆与跨案参考线索；跨案条目带 caseId 标记，仅作参考。

## 基本功能

- 本案已验证事实与已证伪假设召回
- 跨案参考线索召回（带 caseId 标记）
- 按查询语义与条数控制返回

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 每次调查开始前；增量调查衔接上一周期结论 |
| 不适用 | 把跨案线索当作本案事实；替代证据采集 |
| 目标用户 | 对公信贷调查岗、风险经理（主 Case Agent 持有） |
| 输入 | caseId、query、topK |
| 输出 | 记忆条目列表、跨案标记 等结构化结果 |

## 何时使用

用户提到：记忆、历史结论、上次调查、经验、召回

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |
| `query` | 是 | 召回查询（自然语言） |
| `topK` | 否 | 返回条数，默认 5 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 记忆条目列表 | 本案条目 + 跨案参考线索 |
| 跨案标记 | 跨案条目带 caseId，仅作参考 |

## 步骤（Agent 执行指引）

1. 确认 caseId 与查询语句
2. 调用 `memory_recall(caseId, query, topK)`
3. 区分本案事实与跨案参考线索，跨案信息不得直接作为本案结论依据

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `memory_recall` | 记忆召回（主 Case Agent 持有，LocalFunction 确定性实现） |
| `scripts/memory_recall.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/memory_recall.py`、`references/tool-contract.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/memory_recall.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 依赖

- MCP：无
- 其他 Skill：无（与 memory-save 成对使用）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
memory-recall/
├── SKILL.md
├── scripts/
│   └── memory-recall.py
└── references/
    └── tool-contract.json
```
