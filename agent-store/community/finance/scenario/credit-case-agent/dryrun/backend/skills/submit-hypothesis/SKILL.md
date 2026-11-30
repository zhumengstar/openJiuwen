---
name: submit-hypothesis
description: 将待验证判断提交为结构化假设（可证伪命题 + 验证计划，状态 pending）。提出假设时调用，供后续定向核实引用。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "提交假设技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 提交假设技能

| 中文名称 | 提交假设技能     |
| ---- | ------------- |
| 英文名称 | submit-hypothesis |

把待验证判断提交为可证伪的结构化假设（状态 pending），供后续定向核实引用。

## 基本功能

- 可证伪命题结构化
- 验证计划登记
- 同周期同陈述幂等

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 调查中形成待验证判断，需要后续定向核实引用时 |
| 不适用 | 把已验证结论伪装成假设；笼统问题式陈述 |
| 目标用户 | 对公信贷调查岗、风险经理（主 Case Agent 持有） |
| 输入 | caseId、statement、verificationPlan、evidenceIds |
| 输出 | hypothesisId、状态 等结构化结果 |

## 何时使用

用户提到：提交假设、待验证、提出假设、验证计划

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |
| `statement` | 是 | 可证伪的假设命题（具体待验证事实） |
| `verificationPlan` | 否 | 验证计划（用什么工具/材料核实） |
| `evidenceIds` | 否 | 形成该假设的线索证据 ID |

## 输出契约

| 输出 | 说明 |
|------|------|
| hypothesisId | accepted=true 时返回 |
| 状态 | pending |
| 幂等结果 | 同周期同陈述重复提交返回既有 ID |

## 步骤（Agent 执行指引）

1. 把判断写成具体、可证伪的陈述（statement 为后续关联键）
2. 调用 `submit_hypothesis(caseId, statement, verificationPlan, evidenceIds)`
3. 记录返回 hypothesisId；后续核验按 statement 原文关联

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `submit_hypothesis` | 提交假设（主 Case Agent 持有，LocalFunction 确定性实现） |
| `scripts/submit_hypothesis.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/submit_hypothesis.py`、`references/tool-contract.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/submit_hypothesis.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 依赖

- MCP：无
- 其他 Skill：无（与 record_finding 的 hypothesisStatement 关联）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
submit-hypothesis/
├── SKILL.md
├── scripts/
│   └── submit-hypothesis.py
└── references/
    └── tool-contract.json
```
