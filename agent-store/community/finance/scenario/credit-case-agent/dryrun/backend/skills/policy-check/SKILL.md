---
name: policy-check
description: 检查指定案件的政策合规性：行业投向分类、监管处罚记录与绿色信贷要求。用于初始调查合规维度评估与环保处罚事件的增量核实。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "政策合规检查技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 政策合规检查技能

| 中文名称 | 政策合规检查技能     |
| ---- | ------------- |
| 英文名称 | policy-check |

检查本案行业投向分类、未结监管处罚与绿色信贷合规状态。

## 基本功能

- 行业投向分类（鼓励/中性/两高一剩）
- 未结监管处罚核查
- 环保与绿色信贷合规状态

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 初始调查合规维度评估；环保处罚（environmental_penalty）事件的增量核实 |
| 不适用 | 非本案主体；政策条款解释与合规意见出具 |
| 目标用户 | 对公信贷调查岗、风险经理（legal-policy-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 行业投向分类、未结监管处罚 等结构化结果 |

## 何时使用

用户提到：政策、合规、行业投向、两高一剩、环保处罚、绿色信贷

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 行业投向分类 | 鼓励 / 中性 / 两高一剩 |
| 未结监管处罚 | 处罚事项与状态 |
| 环保/绿色信贷状态 | 合规状态与合同违约条款关联 |
| 证据入链 | 返回 evidenceId，source_tool=policy_check |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `policy_check(caseId)` 获取政策与处罚信息
3. 核对投向与处罚状态，识别合同违约条款触发条件；引用 evidenceId

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `policy_check` | 政策合规检查（legal-policy-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/policy_check.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/policy_check.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/policy_check.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引；含 `policy` 与 `news` 两个切片）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
policy-check/
├── SKILL.md
├── scripts/
│   └── policy-check.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
