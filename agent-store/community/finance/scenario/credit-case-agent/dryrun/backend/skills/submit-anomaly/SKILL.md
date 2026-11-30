---
name: submit-anomaly
description: 将调查中发现的异常提交为结构化对象（经证据引用校验后进入权威库）。发现值得登记的异常信号时调用，与口头叙述区分。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "提交异常技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 提交异常技能

| 中文名称 | 提交异常技能     |
| ---- | ------------- |
| 英文名称 | submit-anomaly |

把调查中发现的异常提交为结构化对象，经证据引用校验后进入权威库。

## 基本功能

- 异常结构化落库
- 证据引用校验（异案/失效证据剔除）
- 严重程度分级（high/medium/low）

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 发现财务恶化、涉诉、流水异动、合同违诺等值得登记的异常信号时 |
| 不适用 | 口头叙述替代落库；无证据支撑的猜测性异常 |
| 目标用户 | 对公信贷调查岗、风险经理（主 Case Agent 持有） |
| 输入 | caseId、description、evidenceIds、severity |
| 输出 | anomalyId、reason 等结构化结果 |

## 何时使用

用户提到：提交异常、登记异常、异常信号、风险信号

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |
| `description` | 是 | 异常描述（具体事实与信号） |
| `evidenceIds` | 是 | 支撑证据 ID 列表（用调查工具返回的 evidenceId） |
| `severity` | 否 | high / medium / low，默认 medium |

## 输出契约

| 输出 | 说明 |
|------|------|
| anomalyId | accepted=true 时返回，已入权威库 |
| reason | accepted=false 时的引用校验失败原因 |

## 步骤（Agent 执行指引）

1. 确认异常描述基于具体事实，并收集支撑 evidenceId
2. 调用 `submit_anomaly(caseId, description, evidenceIds, severity)`
3. 若 accepted=false，按 reason 修正引用后重试，不绕过校验

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `submit_anomaly` | 提交异常（主 Case Agent 持有，LocalFunction 确定性实现） |
| `scripts/submit_anomaly.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/submit_anomaly.py`、`references/tool-contract.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/submit_anomaly.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 依赖

- MCP：无
- 其他 Skill：无（证据由调查技能采集）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
submit-anomaly/
├── SKILL.md
├── scripts/
│   └── submit-anomaly.py
└── references/
    └── tool-contract.json
```
