---
name: memory-save
description: 将本案调查经验、已验证事实或结论沉淀到 openJiuwen agent-memory 语义记忆，tags 建议包含 cycleId、kind 与 playbookId。每个调查周期结束前调用。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "记忆沉淀技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 记忆沉淀技能

| 中文名称 | 记忆沉淀技能     |
| ---- | ------------- |
| 英文名称 | memory-save |

把本案调查经验、已验证事实或结论沉淀到 openJiuwen 语义记忆，供后续周期召回。

## 基本功能

- 调查结论与经验沉淀
- 按周期/类型/剧本打标签
- 跨周期可召回

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 调查周期收口；需要把关键数字、验证结果或处置建议留作后续召回时 |
| 不适用 | 替代权威库写入（业务对象仍须经 submit_*/record_finding 落库） |
| 目标用户 | 对公信贷调查岗、风险经理（主 Case Agent 持有） |
| 输入 | caseId、content、tags |
| 输出 | 沉淀确认、条目 id 等结构化结果 |

## 何时使用

用户提到：记忆沉淀、保存经验、记录结论、周期收口

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |
| `content` | 是 | 要沉淀的事实/结论/经验 |
| `tags` | 否 | 标签数组，如 ["cycle:cy-xxx", "kind:initial", "playbook:demo-initial"] |

## 输出契约

| 输出 | 说明 |
|------|------|
| 沉淀确认 | 写入成功确认 |
| 条目 id | JiuwenMemory 0.2.0 语义记忆条目标识 |

## 步骤（Agent 执行指引）

1. 整理本周期结论（已验证事实、关键数字、处置建议）
2. 调用 `memory_save(caseId, content, tags)`，tags 建议含 cycleId/kind/playbookId
3. 确认返回条目 id；记忆不替代权威库业务对象写入

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `memory_save` | 记忆沉淀（主 Case Agent 持有，LocalFunction 确定性实现） |
| `scripts/memory_save.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/memory_save.py`、`references/tool-contract.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/memory_save.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 依赖

- MCP：无
- 其他 Skill：无（与 memory-recall 成对使用）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
memory-save/
├── SKILL.md
├── scripts/
│   └── memory-save.py
└── references/
    └── tool-contract.json
```
