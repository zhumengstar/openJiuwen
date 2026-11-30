---
name: record-finding
description: 记录结构化 Finding（调查结论 + 引用假设/证据）。调查收口时调用，可表达当前评估与待核事项，不要求所有假设已证实。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "记录 Finding 技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 记录 Finding 技能

| 中文名称 | 记录 Finding 技能     |
| ---- | ------------- |
| 英文名称 | record-finding |

把调查结论固化为结构化 Finding，关联假设与证据，允许保留待核事项。

## 基本功能

- 调查结论结构化落库
- 关联假设（原 hypothesisId 优先，无 ID 按陈述原文匹配）
- 引用支撑证据
- 允许保留待核事项

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 调查周期收口，需要把结论固化供案件页/报告/因子引用时 |
| 不适用 | 替代假设核验（假设状态由定向核实更新）；口头叙述替代落库 |
| 目标用户 | 对公信贷调查岗、风险经理（主 Case Agent 持有） |
| 输入 | caseId、conclusion、hypothesisId、hypothesisStatement、evidenceIds |
| 输出 | findingId、hypothesisId 等结构化结果 |

## 何时使用

用户提到：记录结论、Finding、收口、调查结论

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |
| `conclusion` | 是 | 调查结论（含待核事项） |
| `hypothesisId` | 否 | 关联假设的原 hypothesisId（优先，同案校验；不存在时回退陈述原文匹配） |
| `hypothesisStatement` | 否 | 关联假设的陈述原文（无 hypothesisId 时按此精确匹配；无关联留空） |
| `evidenceIds` | 是 | 支撑结论的证据 ID 列表 |

## 输出契约

| 输出 | 说明 |
|------|------|
| findingId | accepted=true 时返回 |
| hypothesisId | 成功关联假设时返回 |
| hypothesisGap | 陈述未匹配到本案假设时的说明，关联留空不伪造 |

## 步骤（Agent 执行指引）

1. 汇总本周期结论与待核事项
2. 调用 `record_finding(caseId, conclusion, hypothesisId, hypothesisStatement, evidenceIds)`（`hypothesisId` 填原假设ID；无ID时用 `hypothesisStatement` 原文）
3. 检查返回：hypothesisGap 非空表示未关联到假设，保持留空，不臆造关联

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `record_finding` | 记录 Finding（主 Case Agent 持有，LocalFunction 确定性实现） |
| `scripts/record_finding.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/record_finding.py`、`references/tool-contract.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/record_finding.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 依赖

- MCP：无
- 其他 Skill：无（假设由 submit_hypothesis 提出，证据由调查技能采集）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
record-finding/
├── SKILL.md
├── scripts/
│   └── record-finding.py
└── references/
    └── tool-contract.json
```
