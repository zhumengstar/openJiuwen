---
name: list-cases
description: 列出智能体持有的信贷案件清单，含当前阶段、风险版本与等级。每次调查的起点动作，用于了解案件全局状态。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "案件清单技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 案件清单技能

| 中文名称 | 案件清单技能     |
| ---- | ------------- |
| 英文名称 | list-cases |

列出智能体持有的信贷案件清单，含阶段、风险版本与等级，作为每次调查的起点。

## 基本功能

- 案件清单枚举
- 当前阶段、风险版本与等级展示
- 按编号或借款人关键词检索

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 每次调查开始时了解案件全貌；按关键词定位特定案件 |
| 不适用 | 案件状态明细（应读取案件状态视图）；跨机构案件查询 |
| 目标用户 | 对公信贷调查岗、风险经理（主 Case Agent 持有） |
| 输入 | keyword |
| 输出 | 案件列表 |

## 何时使用

用户提到：案件清单、有哪些案件、案件列表、案件状态

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `keyword` | 否 | 案件编号或借款人关键词，留空表示全部 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 案件列表 | caseId、借款人、阶段、当前版本与风险等级 |

## 步骤（Agent 执行指引）

1. 按需传入 keyword（留空返回全部）
2. 调用 `list_cases(keyword)` 获取清单
3. 据清单确定后续调查的 caseId，不臆造案件编号

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `list_cases` | 案件清单（主 Case Agent 持有，LocalFunction 确定性实现） |
| `scripts/list_cases.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/list_cases.py`、`references/tool-contract.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/list_cases.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
list-cases/
├── SKILL.md
├── scripts/
│   └── list-cases.py
└── references/
    └── tool-contract.json
```
